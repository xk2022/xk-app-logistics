import '@testing-library/jest-dom/vitest'
import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError, getMe, refreshCsrf } from '../src/api'
import type { Account } from '../src/api'
import DriverAcceptanceWorkspace from './DriverAcceptanceWorkspace'
vi.mock('../src/api', async (original) => ({ ...await original<typeof import('../src/api')>(), getMe: vi.fn(), refreshCsrf: vi.fn() }))
vi.mock('../src/Driver005Workbench', () => ({ default: ({ onAuthorityUnknown, onExpired }: { onAuthorityUnknown: () => void; onExpired: () => void }) => <section aria-label="合成本人工作台"><p>unit-owned-private-task</p><button type="button" onClick={onAuthorityUnknown}>合成權限拒絕</button><button type="button" onClick={onExpired}>合成登入失效</button></section> }))
const driver: Account = { id: '00000000-0000-4000-8000-000000000100', username: 'synthetic005-unit', displayName: '合成司機005', role: 'DRIVER', enabled: true, mustChangePassword: false, version: 0 }
beforeEach(() => { vi.mocked(getMe).mockReset(); vi.mocked(refreshCsrf).mockReset().mockResolvedValue() })
describe('independent005 entry authority boundary', () => {
  it('shows the established login after initial authoritative401', async () => {
    vi.mocked(getMe).mockRejectedValueOnce(new ApiError(401, '合成未登入'))
    render(<DriverAcceptanceWorkspace />)
    await screen.findByRole('heading', { name: '登入工作空間' })
    expect(screen.queryByLabelText('合成本人工作台')).not.toBeInTheDocument()
  })
  it.each(['ADMIN', 'DISPATCHER'] as const)('refuses %s without mounting driver data', async (role) => {
    vi.mocked(getMe).mockResolvedValueOnce({ ...driver, role })
    render(<DriverAcceptanceWorkspace />)
    await screen.findByRole('heading', { name: '此入口僅限司機本人' })
    expect(screen.queryByText('unit-owned-private-task')).not.toBeInTheDocument()
  })
  it('clears private child state on403 and only restores after explicit me+CSRF GET verification', async () => {
    vi.mocked(getMe).mockResolvedValue(driver)
    render(<DriverAcceptanceWorkspace />)
    await screen.findByText('unit-owned-private-task')
    fireEvent.click(screen.getByRole('button', { name: '合成權限拒絕' }))
    await screen.findByRole('heading', { name: '請重新確認登入' })
    expect(screen.queryByText('unit-owned-private-task')).not.toBeInTheDocument()
    expect(screen.queryByText(/合成司機005/)).not.toBeInTheDocument()
    expect(vi.mocked(refreshCsrf).mock.calls.length).toBe(0)
    fireEvent.click(screen.getByRole('button', { name: '重新確認登入狀態' }))
    await screen.findByText('unit-owned-private-task')
    await waitFor(() => expect(vi.mocked(refreshCsrf).mock.calls.length).toBe(1))
    expect(vi.mocked(getMe).mock.calls.length).toBe(2)
  })
  it('clears the private child immediately after observed session expiry', async () => {
    vi.mocked(getMe).mockResolvedValueOnce(driver)
    render(<DriverAcceptanceWorkspace />)
    await screen.findByText('unit-owned-private-task')
    fireEvent.click(screen.getByRole('button', { name: '合成登入失效' }))
    await screen.findByRole('heading', { name: '登入工作空間' })
    expect(screen.queryByText('unit-owned-private-task')).not.toBeInTheDocument()
  })
})
