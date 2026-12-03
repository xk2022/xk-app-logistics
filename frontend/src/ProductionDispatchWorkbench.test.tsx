import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import type { Account } from './api'
import { ApiError, getMe } from './api'
import { getTaskDispatch, getTmsResources } from './tmsApi'
import type { Assignment, DispatchDetail, ResourceCandidate, TmsPage } from './tmsApi'
import ProductionDispatchWorkbench from './ProductionDispatchWorkbench'
import { getProductionRecommendations, ProductionDispatchApiError, submitProductionIntent } from './productionDispatchApi'
import type { ProductionApproval, ProductionDispatchResult, ProductionReceipt } from './productionDispatchApi'

vi.mock('./api', async (original) => ({ ...await original<typeof import('./api')>(), getMe: vi.fn() }))
vi.mock('./tmsApi', async (original) => ({ ...await original<typeof import('./tmsApi')>(), getTaskDispatch: vi.fn(), getTmsResources: vi.fn() }))
vi.mock('./productionDispatchApi', async (original) => ({ ...await original<typeof import('./productionDispatchApi')>(), getProductionRecommendations: vi.fn(), submitProductionIntent: vi.fn() }))
const id = (n: number) => `00000000-0000-4000-8000-${String(n).padStart(12, '0')}`
const time = '2026-12-03T16:00:00+08:00', policy = 'SYNTHETIC_D06_V1'
const account: Account = { id: id(9), username: 'd06-designated-unit', displayName: '合成管理員', role: 'ADMIN', enabled: true, mustChangePassword: false, version: 0 }
function page<T>(content: T[], index = 0): TmsPage<T> { return { content, page: index, size: 10, totalElements: content.length, totalPages: content.length ? 1 : 0 } }
function current(): Assignment {
  return { id: id(10), taskId: id(1), orderId: id(2), status: 'ASSIGNED', version: 0, assignedGeneration: 1, endedGeneration: null,
    driver: { id: id(3), driverCode: 'D06-EX-A', name: '合成司機', version: 0 },
    mainVehicle: { id: id(4), plateNo: 'D06-MAIN-A', vehicleType: id(8), vehicleTypeCode: 'SYNTHETIC_MAIN', vehicleTypeLabel: '合成主車', version: 0 }, trailer: null,
    source: { taskId: id(1), taskNo: 'D06-TASK', orderId: id(2), orderNo: 'D06-ORDER', orderType: 'LOCAL', orderVersion: 1, item: { itemKind: 'CARGO', containerType: null, containerNo: null, packageQty: 1, grossWeight: '1.0', cbm: null }, taskKind: 'SYNTHETIC', pickupName: 'D06合成起點', pickupAddress: null, deliveryName: '合成終點', deliveryAddress: null, siteContact: null, plannedStartAt: null, plannedEndAt: null, requiredTask: null },
    policyMode: 'SYNTHETIC_TEST_ONLY', assignedBy: account.id, assignedAt: time, assignmentReason: null, endedBy: null, endedAt: null, endReason: null, previousAssignmentId: null,
    reservations: [], events: [{ id: id(11), action: 'ASSIGNED', assignmentId: id(10), previousAssignmentId: null, fromGeneration: 0, toGeneration: 1, actorId: account.id, occurredAt: time, reason: null }] }
}
function detail(generation = 0, assignment: Assignment | null = null): DispatchDetail {
  return { task: { taskId: id(1), taskNo: 'D06-TASK', orderId: id(2), orderNo: 'D06-ORDER', orderType: 'LOCAL', orderVersion: 1, generation, taskKind: 'SYNTHETIC', pickupName: 'D06合成起點', deliveryName: '合成終點', prerequisiteReady: true, currentAssignmentId: assignment?.id ?? null, policyMode: 'UNCONFIRMED', blockingReasons: ['POLICY_NOT_CONFIRMED'] }, current: assignment, history: page(assignment ? [assignment] : []) }
}
const receipt = (replayed = false): ProductionReceipt<ProductionDispatchResult> => ({ replayed, data: { assignmentId: id(10), taskId: id(1), generation: 1, status: 'ASSIGNED', policyVersion: policy } })
const approved = (): ProductionReceipt<ProductionApproval> => ({ replayed: false, data: { approvalId: id(6), taskId: id(1), generation: 0, policyVersion: policy, expiresAt: time } })
function props() { return { account, onExpired: vi.fn(), onDirtyChange: vi.fn(), onBusyChange: vi.fn() } }
async function load() { fireEvent.change(screen.getByLabelText('任務識別'), { target: { value: id(1) } }); fireEvent.click(screen.getByRole('button', { name: '載入任務' })); await screen.findByText('目前任務版本 0') }
async function choose() { await load(); fireEvent.click(screen.getByRole('button', { name: '查詢推薦' })); fireEvent.click(await screen.findByRole('button', { name: '選取推薦 1' })) }
async function confirmAssign() { await choose(); fireEvent.click(screen.getByRole('button', { name: '檢視指派確認' })); fireEvent.click(screen.getByRole('button', { name: '確認指派' })) }
beforeEach(() => {
  vi.clearAllMocks()
  vi.mocked(getTaskDispatch).mockReset().mockResolvedValue(detail())
  vi.mocked(getTmsResources).mockReset().mockResolvedValue(page([]))
  vi.mocked(getMe).mockReset().mockResolvedValue(account)
  vi.mocked(getProductionRecommendations).mockReset().mockResolvedValue({ generation: 0, policyVersion: policy, evaluatedAt: time, truncated: false, candidates: [{ driverId: id(3), mainVehicleId: id(4), trailerId: id(5), driverVersion: 0, mainVersion: 0, trailerVersion: 0, rank: 1, reasons: ['合成診斷'] }] })
  vi.mocked(submitProductionIntent).mockReset().mockResolvedValue(receipt())
})

describe('unregistered production dispatch workbench', () => {
  it('never reads whole dispatch data for DRIVER', () => {
    render(<ProductionDispatchWorkbench {...props()} account={{ ...account, role: 'DRIVER' }} />)
    expect(screen.getByRole('heading', { name: '此帳號無法存取整單派工資料' })).toBeInTheDocument()
    expect(getTaskDispatch).not.toHaveBeenCalled(); expect(getProductionRecommendations).not.toHaveBeenCalled()
    expect(screen.queryByLabelText('任務識別')).not.toBeInTheDocument()
  })

  it('requires manual recommendation selection and a second explicit confirmation', async () => {
    render(<ProductionDispatchWorkbench {...props()} />)
    await choose()
    expect(submitProductionIntent).not.toHaveBeenCalled()
    expect(screen.getByLabelText('司機識別')).toHaveValue(id(3))
    fireEvent.click(screen.getByRole('button', { name: '檢視指派確認' }))
    expect(screen.getByRole('button', { name: '確認指派' })).toHaveFocus()
    expect(submitProductionIntent).not.toHaveBeenCalled()
    fireEvent.click(screen.getByRole('button', { name: '確認指派' }))
    await screen.findByRole('heading', { name: '交易原始收據' })
    expect(vi.mocked(submitProductionIntent).mock.calls[0][0].body).toEqual({ expectedGeneration: 0, driverId: id(3), mainVehicleId: id(4), trailerId: id(5), policyVersion: policy, approvalId: null })
    expect(screen.getByRole('button', { name: '檢視指派確認' })).toBeDisabled()
    expect(screen.getByText('目前任務版本 0')).toBeInTheDocument()
  })

  it('supports explicit nullable trailer without inferring a required pairing', async () => {
    render(<ProductionDispatchWorkbench {...props()} />); await choose()
    fireEvent.change(screen.getByLabelText('拖板識別（可空白）'), { target: { value: '' } })
    fireEvent.click(screen.getByRole('button', { name: '檢視指派確認' }))
    expect(screen.getByRole('dialog', { name: '指派確認' })).toHaveTextContent('未選用拖板')
    fireEvent.click(screen.getByRole('button', { name: '確認指派' })); await screen.findByRole('heading', { name: '交易原始收據' })
    expect(vi.mocked(submitProductionIntent).mock.calls[0][0].body).toHaveProperty('trailerId', null)
  })

  it('freezes one intent across unknown delivery, real CSRF refusal and explicit retry', async () => {
    vi.mocked(submitProductionIntent).mockRejectedValueOnce(new ProductionDispatchApiError(0, 'NETWORK_ERROR', '合成未知', null, null, {}, true))
      .mockRejectedValueOnce(new ProductionDispatchApiError(403, 'E0403', '合成CSRF失效'))
      .mockResolvedValueOnce(receipt(true))
    render(<ProductionDispatchWorkbench {...props()} />); await confirmAssign()
    fireEvent.click(await screen.findByRole('button', { name: '以原請求重試' }))
    await screen.findByText('合成CSRF失效')
    expect(submitProductionIntent).toHaveBeenCalledTimes(2)
    expect(screen.getByLabelText('司機識別')).toBeDisabled()
    fireEvent.click(await screen.findByRole('button', { name: '以原請求重試' }))
    await screen.findByText('已取得原次交易收據。')
    const calls = vi.mocked(submitProductionIntent).mock.calls
    expect(calls[1][0]).toBe(calls[0][0]); expect(calls[2][0]).toBe(calls[0][0])
    expect(Object.isFrozen(calls[0][0])).toBe(true)
    expect(document.body).not.toHaveTextContent(calls[0][0].key)
    expect(document.body).not.toHaveTextContent(calls[0][0].json)
  })

  it('preserves local input on a version conflict until an explicit read/adopt', async () => {
    vi.mocked(submitProductionIntent).mockRejectedValueOnce(new ProductionDispatchApiError(409, 'E1601', '合成版本衝突', 'VERSION_CONFLICT', 7))
    render(<ProductionDispatchWorkbench {...props()} />); await confirmAssign()
    await screen.findByText('合成版本衝突')
    expect(screen.getByLabelText('司機識別')).toHaveValue(id(3)); expect(screen.getByText('目前任務版本 0')).toBeInTheDocument()
    vi.mocked(getTaskDispatch).mockResolvedValueOnce(detail(7))
    fireEvent.click(screen.getByRole('button', { name: '重新讀取目前派工' }))
    await screen.findByRole('region', { name: '重新讀取的版本比較' })
    expect(screen.getByText('目前任務版本 0')).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: '採用重新讀取的任務版本' }))
    expect(screen.getByText('目前任務版本 7')).toBeInTheDocument(); expect(screen.getByLabelText('司機識別')).toHaveValue(id(3))
    expect(submitProductionIntent).toHaveBeenCalledTimes(1)
  })

  it('issues a single-use approval separately and never dispatches automatically', async () => {
    vi.mocked(submitProductionIntent).mockResolvedValueOnce(approved())
    render(<ProductionDispatchWorkbench {...props()} />); await choose()
    fireEvent.change(screen.getByLabelText('操作原因'), { target: { value: '合成例外原因' } })
    fireEvent.click(screen.getByRole('button', { name: '檢視單次核准確認' }))
    expect(submitProductionIntent).not.toHaveBeenCalled()
    fireEvent.click(screen.getByRole('button', { name: '確認核准' }))
    await screen.findByRole('heading', { name: '核准原始收據' })
    expect(screen.getByLabelText('例外核准識別（可空白）')).toHaveValue(id(6))
    expect(submitProductionIntent).toHaveBeenCalledTimes(1)
    expect(vi.mocked(submitProductionIntent).mock.calls[0][0].action).toBe('issue')
    expect(screen.queryByRole('heading', { name: '交易原始收據' })).not.toBeInTheDocument()
  })

  it('hides issuance from DISPATCHER and treats non-designated ADMIN refusal as a real refusal', async () => {
    const p = props(), mounted = render(<ProductionDispatchWorkbench {...p} account={{ ...account, role: 'DISPATCHER' }} />)
    await choose(); expect(screen.queryByRole('button', { name: '檢視單次核准確認' })).not.toBeInTheDocument()
    mounted.rerender(<ProductionDispatchWorkbench {...p} />)
    vi.mocked(submitProductionIntent).mockRejectedValueOnce(new ProductionDispatchApiError(403, 'HARNESS_FORBIDDEN', '合成未指定', 'NOT_DESIGNATED'))
    fireEvent.change(screen.getByLabelText('操作原因'), { target: { value: '合成原因' } })
    fireEvent.click(screen.getByRole('button', { name: '檢視單次核准確認' })); fireEvent.click(screen.getByRole('button', { name: '確認核准' }))
    await screen.findByText('合成未指定')
    expect(p.onExpired).not.toHaveBeenCalled(); expect(screen.queryByRole('button', { name: '以原請求重試' })).not.toBeInTheDocument()
  })

  it('clears task, receipt and local resource data on fresh unauthorized response', async () => {
    const p = props()
    vi.mocked(submitProductionIntent).mockRejectedValueOnce(new ProductionDispatchApiError(401, 'E0401', '合成撤權'))
    render(<ProductionDispatchWorkbench {...p} />); await confirmAssign()
    await waitFor(() => expect(p.onExpired).toHaveBeenCalled())
    expect(screen.queryByText('D06-TASK')).not.toBeInTheDocument(); expect(screen.queryByLabelText('司機識別')).not.toBeInTheDocument()
  })

  it('keeps effective occupation separate from legacy policy flags and recorded assignment state', async () => {
    vi.mocked(getTaskDispatch).mockResolvedValue(detail(1, current()))
    vi.mocked(getTmsResources).mockImplementation(async ({ position }) => page([{ id: position === 'DRIVER' ? id(3) : id(4), kind: position === 'DRIVER' ? 'DRIVER' : 'VEHICLE', position, code: position === 'DRIVER' ? 'D06-EX-A' : 'D06-MAIN-A', label: '合成', version: 0, administrativelyAvailable: true, occupied: position === 'DRIVER', occupation: position === 'DRIVER' ? { assignmentId: id(10), taskId: id(1) } : null, policyMode: 'UNCONFIRMED', policyApproved: false, blockingReasons: ['POLICY_NOT_CONFIRMED'] } as ResourceCandidate]))
    render(<ProductionDispatchWorkbench {...props()} />)
    fireEvent.change(screen.getByLabelText('任務識別'), { target: { value: id(1) } }); fireEvent.click(screen.getByRole('button', { name: '載入任務' }))
    await screen.findByText('本次派工有效占用'); expect(screen.getByText('目前無有效占用')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '檢視改派確認' })).toBeEnabled()
    expect(submitProductionIntent).not.toHaveBeenCalled()
  })

  it('temporarily hides private DOM while retaining an unresolved original intent', async () => {
    vi.mocked(submitProductionIntent).mockRejectedValueOnce(new ProductionDispatchApiError(0, 'NETWORK_ERROR', '合成未知', null, null, {}, true))
    const p = props(), mounted = render(<ProductionDispatchWorkbench {...p} />); await confirmAssign()
    await screen.findByRole('button', { name: '以原請求重試' })
    mounted.rerender(<ProductionDispatchWorkbench {...p} suspended />)
    expect(screen.queryByText('D06-TASK')).not.toBeInTheDocument()
    mounted.rerender(<ProductionDispatchWorkbench {...p} />)
    expect(screen.getByRole('button', { name: '以原請求重試' })).toBeInTheDocument()
    expect(submitProductionIntent).toHaveBeenCalledTimes(1)
  })

  it('hides private facts after403 when current authority cannot be verified until a confirmed epoch', async () => {
    vi.mocked(submitProductionIntent).mockRejectedValueOnce(new ProductionDispatchApiError(403, 'E0403', '合成安全拒絕'))
    vi.mocked(getMe).mockRejectedValueOnce(new ApiError(0, '合成驗證連線失敗'))
    const p = { ...props(), onAuthorityUnknown: vi.fn() }, mounted = render(<ProductionDispatchWorkbench {...p} authorityEpoch={0} />)
    await confirmAssign()
    await waitFor(() => expect(p.onAuthorityUnknown).toHaveBeenCalledOnce())
    expect(screen.queryByText('D06-TASK')).not.toBeInTheDocument(); expect(screen.queryByLabelText('司機識別')).not.toBeInTheDocument()
    mounted.rerender(<ProductionDispatchWorkbench {...p} authorityEpoch={0} />)
    expect(screen.queryByRole('button', { name: '以原請求重試' })).not.toBeInTheDocument()
    // Only the parent's separately successful fresh /auth/me can advance this epoch.
    mounted.rerender(<ProductionDispatchWorkbench {...p} authorityEpoch={1} />)
    expect(screen.getByRole('button', { name: '以原請求重試' })).toBeInTheDocument()
    expect(submitProductionIntent).toHaveBeenCalledTimes(1)
  })

  it('does not replace a historical successful receipt with a later current-state read', async () => {
    render(<ProductionDispatchWorkbench {...props()} />); await confirmAssign()
    await screen.findByRole('heading', { name: '交易原始收據' })
    vi.mocked(getTaskDispatch).mockResolvedValueOnce(detail(2))
    fireEvent.click(screen.getByRole('button', { name: '重新讀取目前派工' })); await screen.findByRole('region', { name: '重新讀取的版本比較' })
    fireEvent.click(screen.getByRole('button', { name: '採用重新讀取的任務版本' }))
    expect(screen.getByText('目前任務版本 2')).toBeInTheDocument()
    expect(within(screen.getByRole('region', { name: '交易原始收據' })).getByText('收據狀態 ASSIGNED · 收據任務版本 1')).toBeInTheDocument()
    expect(submitProductionIntent).toHaveBeenCalledTimes(1)
  })
})
