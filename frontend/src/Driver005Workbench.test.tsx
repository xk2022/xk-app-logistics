import { Blob as NodeBlob } from 'node:buffer'
import { webcrypto } from 'node:crypto'
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import type { Account } from './api'
import Driver005Workbench from './Driver005Workbench'
import { Driver005ApiError, getDriver005Photo, getDriver005Task, listDriver005Tasks, sendDriver005Intent } from './driver005Api'
import { driver005Case, driver005Detail, driver005Id, driver005Photo, driver005Result, driver005Task, driver005Time } from './driver005TestData'
vi.mock('./driver005Api', async (original) => ({ ...await original<typeof import('./driver005Api')>(), getDriver005Task: vi.fn(), listDriver005Tasks: vi.fn(), sendDriver005Intent: vi.fn(), getDriver005Photo: vi.fn() }))
const account: Account = { id: driver005Id(100), username: 'synthetic-005-driver', displayName: '合成司機005', role: 'DRIVER', enabled: true, mustChangePassword: false, version: 0 }
function props() { return { account, authorityEpoch: 1, suspended: false, onExpired: vi.fn(), onAuthorityUnknown: vi.fn(), onDirtyChange: vi.fn(), onBusyChange: vi.fn() } }
async function openTask() { await screen.findByRole('button', { name: /005-UNIT-SYNTHETIC/ }); fireEvent.click(screen.getByRole('button', { name: /005-UNIT-SYNTHETIC/ })); await screen.findByTestId('driver005-task-detail') }
beforeEach(() => {
  vi.stubGlobal('crypto', webcrypto); vi.stubGlobal('Blob', NodeBlob)
  vi.mocked(listDriver005Tasks).mockReset().mockResolvedValue([driver005Task()]); vi.mocked(getDriver005Task).mockReset().mockResolvedValue(driver005Detail())
  vi.mocked(sendDriver005Intent).mockReset(); vi.mocked(getDriver005Photo).mockReset()
})

describe('005 own-driver workbench controls', () => {
  const refused: { name: string; account: Account }[] = [
    { name: 'ADMIN', account: { ...account, role: 'ADMIN' } }, { name: 'DISPATCHER', account: { ...account, role: 'DISPATCHER' } },
    { name: 'disabled DRIVER', account: { ...account, enabled: false } }, { name: 'password-reset DRIVER', account: { ...account, mustChangePassword: true } },
  ]
  it.each(refused)('does not query private driver data for$name', async ({ account: current }) => {
    render(<Driver005Workbench {...props()} account={current} />)
    await screen.findByRole('heading', { name: '此工作台僅限有效司機本人' })
    expect(vi.mocked(listDriver005Tasks).mock.calls.length).toBe(0)
    expect(vi.mocked(getDriver005Task).mock.calls.length).toBe(0)
  })
  it('requires explicit acceptance preparation and confirmation, then reads current state separately', async () => {
    vi.mocked(getDriver005Task).mockResolvedValueOnce(driver005Detail()).mockResolvedValueOnce(driver005Detail('WAITING', true))
    vi.mocked(sendDriver005Intent).mockResolvedValueOnce({ data: driver005Result('ACK'), timestamp: driver005Time, replayed: false })
    render(<Driver005Workbench {...props()} />); await openTask()
    expect(vi.mocked(sendDriver005Intent).mock.calls.length).toBe(0)
    fireEvent.click(screen.getByRole('button', { name: '接受這次派工' }))
    await screen.findByRole('group', { name: '司機操作確認' })
    expect(vi.mocked(sendDriver005Intent).mock.calls.length).toBe(0)
    fireEvent.click(screen.getByRole('button', { name: '確認送出' }))
    await screen.findByTestId('driver005-receipt')
    await screen.findByLabelText('選擇出發照片')
    expect(vi.mocked(sendDriver005Intent).mock.calls.length).toBe(1)
    expect(vi.mocked(getDriver005Task).mock.calls.length).toBe(2)
    expect(screen.queryByRole('button', { name: '接受這次派工' })).not.toBeInTheDocument()
  })
  it('does not allow departure without an explicitly selected verified DEPARTURE photo', async () => {
    vi.mocked(getDriver005Task).mockResolvedValue(driver005Detail('WAITING', true))
    render(<Driver005Workbench {...props()} />); await openTask()
    expect(screen.getByRole('button', { name: '準備出發' })).toBeDisabled()
    expect(screen.queryByRole('checkbox', { name: '出發照片 1' })).not.toBeInTheDocument()
    expect(vi.mocked(sendDriver005Intent).mock.calls.length).toBe(0)
  })
  it('does not reuse a departure photo for arrival selection', async () => {
    const detail = driver005Detail('IN_PROGRESS'); detail.photos = [driver005Photo()]
    vi.mocked(getDriver005Task).mockResolvedValue(detail)
    render(<Driver005Workbench {...props()} />); await openTask()
    expect(screen.getByRole('button', { name: '準備回報抵達' })).toBeDisabled()
    expect(screen.queryByRole('checkbox', { name: '抵達照片 1' })).not.toBeInTheDocument()
    expect(screen.getByText('本人歷史照片')).toBeInTheDocument()
  })
  it('blocks completion submission for every currently approved unresolved case state', async () => {
    const detail = driver005Detail('AWAITING_COMPLETION'); detail.exceptions = [driver005Case('OPEN'), { ...driver005Case('NEEDS_SUPPLEMENT'), id: driver005Id(9) }]
    vi.mocked(getDriver005Task).mockResolvedValue(detail)
    render(<Driver005Workbench {...props()} />); await openTask()
    expect(screen.getByRole('button', { name: '準備提交完成' })).toBeDisabled()
    expect(screen.getByText(/仍有 2 件未解除異常/)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /解除|放行|結案|釋放/ })).not.toBeInTheDocument()
  })
  it('renders submission as pending management and never offers driver release or closure', async () => {
    const detail = driver005Detail('AWAITING_COMPLETION'); detail.task.execution.submittedAt = driver005Time; detail.task.execution.submissionStatus = 'PENDING_ADMIN_CONFIRMATION'
    vi.mocked(getDriver005Task).mockResolvedValue(detail)
    render(<Driver005Workbench {...props()} />); await openTask()
    await screen.findByTestId('driver005-submission')
    expect(screen.getByText('司機、主車與拖板仍由原派工占用，尚未釋放或結案。')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '準備提交完成' })).not.toBeInTheDocument()
    expect(screen.queryByRole('checkbox', { name: /安全釋放/ })).not.toBeInTheDocument()
  })
  it('retains one unknown original capability and retries only after a second explicit click', async () => {
    vi.mocked(getDriver005Task).mockResolvedValueOnce(driver005Detail()).mockResolvedValueOnce(driver005Detail('WAITING', true))
    vi.mocked(sendDriver005Intent).mockRejectedValueOnce(new Driver005ApiError(0, 'NETWORK_ERROR', '合成網路中斷', null, null, true))
      .mockResolvedValueOnce({ data: driver005Result('ACK'), timestamp: driver005Time, replayed: true })
    render(<Driver005Workbench {...props()} />); await openTask()
    fireEvent.click(screen.getByRole('button', { name: '接受這次派工' })); fireEvent.click(screen.getByRole('button', { name: '確認送出' }))
    await screen.findByTestId('driver005-unknown')
    expect(vi.mocked(sendDriver005Intent).mock.calls.length).toBe(1)
    fireEvent.click(screen.getByRole('button', { name: '以原次內容重試' }))
    await screen.findByText('重送取得原次成功收據')
    expect(vi.mocked(sendDriver005Intent).mock.calls.length).toBe(2)
    expect(vi.mocked(sendDriver005Intent).mock.calls[0][0] === vi.mocked(sendDriver005Intent).mock.calls[1][0]).toBe(true)
  })
  it('retains text during a version conflict and requires explicit adoption without automatic POST', async () => {
    vi.mocked(getDriver005Task).mockResolvedValueOnce(driver005Detail('DEPARTED')).mockResolvedValueOnce(driver005Detail('IN_PROGRESS'))
    vi.mocked(sendDriver005Intent).mockRejectedValueOnce(new Driver005ApiError(409, 'HARNESS_005_VERSION_CONFLICT', '合成版本衝突', 'VERSION_CONFLICT', 2))
    render(<Driver005Workbench {...props()} />); await openTask()
    fireEvent.change(screen.getByLabelText('異常原因'), { target: { value: '需保留的合成原始文字' } })
    fireEvent.click(screen.getByRole('button', { name: '準備回報異常' })); fireEvent.click(screen.getByRole('button', { name: '確認送出' }))
    await screen.findByText('合成版本衝突')
    fireEvent.click(screen.getByRole('button', { name: '讀取最新任務' })); await screen.findByTestId('driver005-incoming')
    expect(screen.getByLabelText('異常原因')).toHaveValue('需保留的合成原始文字')
    expect(vi.mocked(sendDriver005Intent).mock.calls.length).toBe(1)
    fireEvent.click(screen.getByRole('button', { name: '採用目前狀態並清除原次操作' })); fireEvent.click(screen.getByRole('button', { name: '確認清除本機操作' }))
    expect(screen.queryByTestId('driver005-operation-review')).not.toBeInTheDocument()
    expect(screen.getByLabelText('異常原因')).toHaveValue('需保留的合成原始文字')
    expect(screen.getByTestId('driver005-current-phase')).toHaveAttribute('data-version', '2')
    expect(vi.mocked(sendDriver005Intent).mock.calls.length).toBe(1)
  })
  it('releases object URLs and removes private image DOM while suspended', async () => {
    const detail = driver005Detail('WAITING', true); detail.photos = [driver005Photo()]
    vi.mocked(getDriver005Task).mockResolvedValue(detail); vi.mocked(getDriver005Photo).mockResolvedValue(new Blob(['synthetic-private-image'], { type: 'image/png' }))
    const create = vi.fn(() => 'blob:synthetic-005-private'), revoke = vi.fn(); vi.stubGlobal('URL', class extends URL { static createObjectURL = create; static revokeObjectURL = revoke })
    const settings = props(), view = render(<Driver005Workbench {...settings} />); await openTask()
    const choices = screen.getByRole('group', { name: '明確選取出發照片' })
    fireEvent.click(within(choices).getByRole('button', { name: '查看私有照片' }))
    await screen.findByAltText('本人私有出發照片')
    view.rerender(<Driver005Workbench {...settings} suspended />)
    await waitFor(() => expect(revoke.mock.calls.length).toBe(1))
    expect(screen.queryByAltText('本人私有出發照片')).not.toBeInTheDocument()
    expect(screen.queryByText('隔離合成提貨地址')).not.toBeInTheDocument()
  })
})
