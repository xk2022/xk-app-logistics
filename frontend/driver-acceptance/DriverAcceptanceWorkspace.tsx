import { useCallback, useEffect, useRef, useState } from 'react'
import { ApiError, getMe, logout, refreshCsrf, roleLabels } from '../src/api'
import type { Account } from '../src/api'
import { ErrorNotice, LoginForm, PasswordForm } from '../src/AuthForms'
import Driver005Workbench from '../src/Driver005Workbench'

/** Separate synthetic acceptance entry; never imported by normal App or Showcase. */
export default function DriverAcceptanceWorkspace() {
  const [account, setAccount] = useState<Account | null>(null)
  const [initial, setInitial] = useState(true)
  const [checking, setChecking] = useState(false)
  const [loggingOut, setLoggingOut] = useState(false)
  const [hidden, setHidden] = useState(document.visibilityState === 'hidden')
  const [authorityUnknown, setAuthorityUnknown] = useState(false)
  const [epoch, setEpoch] = useState(0)
  const [dirty, setDirty] = useState(false)
  const [busy, setBusy] = useState(false)
  const [leaving, setLeaving] = useState<'logout' | 'product' | null>(null)
  const [notice, setNotice] = useState('')
  const [error, setError] = useState<unknown>(null)
  const current = useRef<Account | null>(null)
  const verification = useRef<AbortController | null>(null)
  const alive = useRef(true)
  const logoutPending = useRef(false)

  const expired = useCallback(() => {
    verification.current?.abort()
    current.current = null
    setAccount(null); setInitial(false); setChecking(false); setAuthorityUnknown(false)
    setDirty(false); setBusy(false); setLeaving(null); setError(null)
    setNotice('登入狀態已失效，任務、照片與本機重試資料已清除；先前已送出的操作可能已有結果。')
  }, [])
  const uncertainAuthority = useCallback(() => {
    verification.current?.abort()
    setAuthorityUnknown(true); setChecking(false); setDirty(false); setBusy(false)
    setNotice('存取狀態無法確認，私有資料與本機操作已清除。請先重新確認登入，再讀取任務結果。')
  }, [])
  const authenticated = (fresh: Account) => {
    verification.current?.abort(); current.current = fresh
    setAccount(fresh); setInitial(false); setChecking(false); setAuthorityUnknown(false)
    setDirty(false); setBusy(false); setLeaving(null); setNotice(''); setError(null)
    setHidden(document.visibilityState === 'hidden'); setEpoch((value) => value + 1)
  }
  const verify = useCallback(async () => {
    if (logoutPending.current) return
    verification.current?.abort()
    const controller = new AbortController(); verification.current = controller
    setChecking(true); setError(null)
    try {
      const fresh = await getMe(controller.signal)
      if (!alive.current || controller.signal.aborted) return
      if (current.current && fresh.id !== current.current.id) { expired(); return }
      await refreshCsrf(controller.signal)
      if (!alive.current || controller.signal.aborted) return
      current.current = fresh; setAccount(fresh); setAuthorityUnknown(false)
      setHidden(document.visibilityState === 'hidden'); setEpoch((value) => value + 1)
    } catch (failure) {
      if (!alive.current || controller.signal.aborted) return
      if (failure instanceof ApiError && failure.status === 401) expired()
      else { setError(failure); uncertainAuthority() }
    } finally { if (alive.current && !controller.signal.aborted) { setInitial(false); setChecking(false) } }
  }, [expired, uncertainAuthority])

  useEffect(() => {
    alive.current = true
    const controller = new AbortController(); verification.current = controller
    void getMe(controller.signal).then((fresh) => {
      if (!alive.current || controller.signal.aborted) return
      current.current = fresh; setAccount(fresh); setEpoch((value) => value + 1)
      setHidden(document.visibilityState === 'hidden')
    }).catch((failure: unknown) => {
      if (!alive.current || controller.signal.aborted) return
      if (failure instanceof ApiError && failure.status === 401) expired()
      else { setError(failure); setAuthorityUnknown(true) }
    }).finally(() => { if (alive.current && !controller.signal.aborted) setInitial(false) })
    return () => { alive.current = false; controller.abort(); verification.current?.abort() }
  }, [expired])
  useEffect(() => {
    const visibility = () => {
      if (document.visibilityState === 'hidden') setHidden(true)
      else if (current.current) void verify()
    }
    document.addEventListener('visibilitychange', visibility)
    return () => document.removeEventListener('visibilitychange', visibility)
  }, [verify])

  const doLogout = async () => {
    if (logoutPending.current) return
    logoutPending.current = true; verification.current?.abort()
    setLoggingOut(true); setAuthorityUnknown(true); setLeaving(null); setError(null)
    // Unmounting the workbench retires all private capabilities before this request.
    try {
      await logout()
      if (alive.current) { current.current = null; setAccount(null); setAuthorityUnknown(false); setDirty(false); setBusy(false); setNotice('已安全登出。') }
    } catch (failure) {
      if (alive.current) {
        if (failure instanceof ApiError && failure.status === 401) expired()
        else { setError(failure); setNotice('登出結果尚未確認，私有資料已清除；請重新確認登入。') }
      }
    } finally { logoutPending.current = false; if (alive.current) setLoggingOut(false) }
  }
  const leave = (target: 'logout' | 'product') => {
    if (checking || loggingOut) return
    if (dirty || busy) { setLeaving(target); return }
    if (target === 'logout') void doLogout()
    else window.location.assign('/')
  }
  const confirmLeave = () => {
    if (!leaving || loggingOut) return
    if (leaving === 'logout') void doLogout()
    else { setAuthorityUnknown(true); window.location.assign('/') }
  }
  const driver = account?.role === 'DRIVER' && account.enabled && !account.mustChangePassword
  const identityVisible = !initial && !checking && !hidden && !authorityUnknown && !loggingOut

  return <div className="d005-entry" data-driver-005-acceptance-entry>
    <a className="skip-link" href="#d005-main">跳至主要內容</a>
    <header className="d005-entry-header">
      <div><strong>XK Logistics</strong><p>司機工作空間 · 隔離合成驗收</p></div>
      <nav aria-label="司機驗收工作空間導覽" className="d005-session-tools">
        {account && <>{identityVisible && <span>{account.displayName} · {roleLabels[account.role]}</span>}
          <button type="button" disabled={checking || loggingOut} onClick={() => { void verify() }}>重新確認登入</button>
          <button type="button" disabled={checking || loggingOut} onClick={() => leave('logout')}>登出</button></>}
        <button type="button" disabled={checking || loggingOut} onClick={() => leave('product')}>返回一般產品</button>
      </nav>
    </header>
    <main id="d005-main" className="d005-entry-main">
      <p className="d005-environment">本入口僅供隔離合成資料驗收；正式政策、照片讀取與交易尚未啟用。</p>
      {leaving && <section className="d005-warning" role="group" aria-label="離開司機工作台確認">
        <h2>離開會清除本機操作</h2><p>先前請求可能已被伺服器接受。離開或登出不會撤回交易，回來後須重新讀取任務結果。</p>
        <button type="button" disabled={loggingOut} onClick={confirmLeave}>{leaving === 'logout' ? '確認清除並登出' : '確認離開工作台'}</button>
        <button type="button" onClick={() => setLeaving(null)}>留在此頁</button>
      </section>}
      <ErrorNotice error={error} />
      {(initial || checking || loggingOut) && <p role="status">{loggingOut ? '正在確認登出結果…' : '正在確認登入狀態…'}</p>}
      {authorityUnknown && !loggingOut && <section className="d005-warning" role="status"><h1>請重新確認登入</h1><p>{notice || '暫時無法確認存取權限，私有資料已清除。'}</p><button type="button" disabled={checking} onClick={() => { void verify() }}>重新確認登入狀態</button></section>}
      {!initial && !account && !authorityUnknown && <LoginForm onLogin={authenticated} notice={notice} />}
      {account?.mustChangePassword && !authorityUnknown && <PasswordForm forced onChanged={expired} onExpired={expired} />}
      {account && !account.mustChangePassword && account.role !== 'DRIVER' && !authorityUnknown && <section className="d005-card"><h1>此入口僅限司機本人</h1><p>管理員與調度員不會在此載入司機任務或私有照片。</p></section>}
      {account?.role === 'DRIVER' && !account.enabled && !authorityUnknown && <section className="d005-card"><h1>帳號目前無法操作</h1><p>此頁不會載入停用帳號的任務或照片。</p></section>}
      {driver && !authorityUnknown && <Driver005Workbench key={account.id} account={account} authorityEpoch={epoch}
        suspended={initial || checking || hidden || loggingOut} onExpired={expired} onAuthorityUnknown={uncertainAuthority}
        onDirtyChange={setDirty} onBusyChange={setBusy} />}
    </main>
  </div>
}
