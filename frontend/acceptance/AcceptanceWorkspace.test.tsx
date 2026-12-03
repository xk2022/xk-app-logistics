import '@testing-library/jest-dom/vitest'
import { render, screen, waitFor } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError, getMe } from '../src/api'
import type { Account } from '../src/api'
import AcceptanceWorkspace from './AcceptanceWorkspace'

vi.mock('../src/api', async (original) => ({ ...await original<typeof import('../src/api')>(), getMe: vi.fn() }))
beforeEach(() => { vi.mocked(getMe).mockReset() })

describe('isolated acceptance session initialization', () => {
  it('ends initial loading and renders normal login after the first authoritative401', async () => {
    vi.mocked(getMe).mockRejectedValueOnce(new ApiError(401, '合成未登入'))
    render(<AcceptanceWorkspace />)
    await screen.findByRole('heading', { name: '登入工作空間' })
    expect(screen.getByLabelText('帳號')).toBeInTheDocument()
    expect(screen.getByLabelText('密碼')).toBeInTheDocument()
    expect(screen.queryByText('正在確認目前登入狀態…')).not.toBeInTheDocument()
    expect(screen.queryByRole('heading', { name: '調度整合工作台' })).not.toBeInTheDocument()
    expect(getMe).toHaveBeenCalledOnce()
  })

  it('renders a DRIVER refusal without mounting the whole-dispatch workbench', async () => {
    const driver: Account = { id: '00000000-0000-4000-8000-000000000001', username: 'd06-driver-unit', displayName: '合成司機', role: 'DRIVER', enabled: true, mustChangePassword: false, version: 0 }
    vi.mocked(getMe).mockResolvedValueOnce(driver)
    render(<AcceptanceWorkspace />)
    await screen.findByRole('heading', { name: '此帳號無法存取整單派工資料' })
    await waitFor(() => expect(screen.getByRole('button', { name: '登出' })).toBeEnabled())
    expect(screen.queryByLabelText('任務識別')).not.toBeInTheDocument()
    expect(screen.queryByLabelText('司機識別')).not.toBeInTheDocument()
    expect(screen.queryByRole('heading', { name: '調度整合工作台' })).not.toBeInTheDocument()
    expect(getMe).toHaveBeenCalledOnce()
  })
})
