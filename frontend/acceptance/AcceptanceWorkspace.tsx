import { useCallback, useEffect, useRef, useState } from 'react'
import { ApiError, getMe, logout, roleLabels } from '../src/api'
import type { Account } from '../src/api'
import { ErrorNotice, LoginForm, PasswordForm } from '../src/AuthForms'
import ProductionDispatchWorkbench from '../src/ProductionDispatchWorkbench'

/** Independent acceptance entry. Never imported by the ordinary App or Showcase. */
export default function AcceptanceWorkspace() {
  const [account, setAccount] = useState<Account | null>(null)
  const [initial, setInitial] = useState(true)
  const [notice, setNotice] = useState('')
  const [error, setError] = useState<unknown>(null)
  const [dirty, setDirty] = useState(false)
  const [busy, setBusy] = useState(false)
  const [checking, setChecking] = useState(false)
  const [loggingOut, setLoggingOut] = useState(false)
  const [hidden, setHidden] = useState(document.visibilityState === 'hidden')
  const [authorityUnknown, setAuthorityUnknown] = useState(false)
  const [authorityEpoch, setAuthorityEpoch] = useState(0)
  const [leaving, setLeaving] = useState<'logout' | 'product' | null>(null)
  const accountRef = useRef<Account | null>(null)
  const alive = useRef(true)
  const verification = useRef<AbortController | null>(null)
  const logoutBusy = useRef(false)
  useEffect(() => { accountRef.current = account }, [account])
  useEffect(() => { alive.current = true; return () => { alive.current = false; verification.current?.abort() } }, [])
  const expired = useCallback(() => {
    verification.current?.abort(); setAccount(null); accountRef.current = null; setInitial(false); setDirty(false); setBusy(false); setChecking(false); setAuthorityUnknown(false); setLeaving(null)
    setNotice('登入狀態已失效，原頁私有資料已清除；這不表示先前交易已回滾。')
  }, [])
  const verify = useCallback(async () => {
    if (logoutBusy.current) return
    verification.current?.abort()
    const controller = new AbortController(); verification.current = controller
    setChecking(true); setError(null)
    try {
      const fresh = await getMe(controller.signal)
      if (!alive.current || controller.signal.aborted) return
      if (accountRef.current && fresh.id !== accountRef.current.id) { expired(); return }
      setAccount(fresh); accountRef.current = fresh; setAuthorityEpoch((value) => value + 1); setAuthorityUnknown(false); setHidden(document.visibilityState === 'hidden')
    } catch (failure) {
      if (!alive.current || controller.signal.aborted) return
      if (failure instanceof ApiError && failure.status === 401) expired()
      else { setError(failure); setAuthorityUnknown(true) }
    } finally { if (alive.current && !controller.signal.aborted) { setInitial(false); setChecking(false) } }
  }, [expired])
  useEffect(() => {
    // Initial loading is already represented by state. Only async completion
    // changes it; the user/focus verification path owns its separate busy state.
    const controller = new AbortController(); verification.current = controller
    void getMe(controller.signal).then((fresh) => {
      if (!alive.current || controller.signal.aborted) return
      setAccount(fresh); accountRef.current = fresh; setAuthorityEpoch((value) => value + 1); setAuthorityUnknown(false); setHidden(document.visibilityState === 'hidden')
    }).catch((failure: unknown) => {
      if (!alive.current || controller.signal.aborted) return
      if (failure instanceof ApiError && failure.status === 401) expired()
      else { setError(failure); setAuthorityUnknown(true) }
    }).finally(() => { if (alive.current && !controller.signal.aborted) setInitial(false) })
    return () => controller.abort()
  }, [expired])
  useEffect(() => {
    const visible = () => { if (document.visibilityState === 'hidden') setHidden(true); else if (accountRef.current) void verify() }
    const focus = () => { if (accountRef.current && document.visibilityState === 'visible') void verify() }
    document.addEventListener('visibilitychange', visible); window.addEventListener('focus', focus)
    return () => { document.removeEventListener('visibilitychange', visible); window.removeEventListener('focus', focus) }
  }, [verify])
  const authenticated = (fresh: Account) => { verification.current?.abort(); setAccount(fresh); accountRef.current = fresh; setInitial(false); setChecking(false); setNotice(''); setError(null); setDirty(false); setBusy(false); setAuthorityUnknown(false); setLeaving(null) }
  const doLogout = async () => {
    if (logoutBusy.current || busy) return
    verification.current?.abort(); logoutBusy.current = true; setLoggingOut(true); setChecking(false); setError(null); setLeaving(null)
    try { await logout(); if (alive.current) { setAccount(null); accountRef.current = null; setDirty(false); setAuthorityUnknown(false); setNotice('已安全登出。') } }
    catch (failure) { if (alive.current) { if (failure instanceof ApiError && failure.status === 401) expired(); else { setError(failure); setAuthorityUnknown(true) } } }
    finally { logoutBusy.current = false; if (alive.current) setLoggingOut(false) }
  }
  const leave = (target: 'logout' | 'product') => {
    if (busy || loggingOut || checking) return
    if (dirty) { setLeaving(target); return }
    if (target === 'logout') void doLogout(); else window.location.assign('/')
  }
  const confirmLeave = () => {
    if (!leaving || busy || loggingOut) return
    if (leaving === 'logout') void doLogout(); else window.location.assign('/')
  }
  return <div className="d06-entry" data-d06-acceptance-entry>
    <a className="skip-link" href="#d06-main">跳至主要內容</a>
    <header className="d06-entry-header"><div><strong>XK Logistics</strong><p>隔離合成驗證 · 正式交易未啟用</p></div><nav className="d06-session-tools" aria-label="驗收工作空間導覽">
      {account && <><span>{account.displayName} · {roleLabels[account.role]}</span><button type="button" disabled={busy || checking || loggingOut} onClick={() => { void verify() }}>重新確認登入狀態</button><button type="button" disabled={busy || checking || loggingOut} onClick={() => leave('logout')}>登出</button></>}
      <button type="button" disabled={busy || checking || loggingOut} onClick={() => leave('product')}>返回一般產品</button></nav></header>
    <main id="d06-main" className="d06-entry-main">
      {leaving && <section className="d06-warning" role="group" aria-label="離開工作台確認"><h2>本機操作尚未處理</h2><p>原次操作可能已有伺服器結果。離開會清除本頁重試資訊，不會撤回任何已提交交易。</p><button type="button" disabled={busy || loggingOut} onClick={confirmLeave}>{leaving === 'logout' ? '確認離開並登出' : '確認離開工作台'}</button><button type="button" onClick={() => setLeaving(null)}>保留操作並留在此頁</button></section>}
      <ErrorNotice error={error} />
      {(initial || checking || loggingOut) && <p role="status">{loggingOut ? '正在確認登出結果…' : '正在確認目前登入狀態…'}</p>}
      {authorityUnknown && account && <section className="d06-warning" role="status"><h2>登入或登出結果尚未確認</h2><p>資料暫時隱藏，原次操作保留；請重新確認登入狀態，不會自動重送交易。</p></section>}
      {!initial && !account && <LoginForm onLogin={authenticated} notice={notice} />}
      {account?.mustChangePassword && <PasswordForm forced onChanged={expired} onExpired={expired} />}
      {account && !account.mustChangePassword && (account.role === 'DRIVER' ? <section className="d06-card"><h1>此帳號無法存取整單派工資料</h1><p>本人角色不得讀取其他派工、資源及核准資料。</p></section>
        : <ProductionDispatchWorkbench key={account.id} account={account} onExpired={expired} onDirtyChange={setDirty} onBusyChange={setBusy} authorityEpoch={authorityEpoch} onAuthorityUnknown={() => setAuthorityUnknown(true)} suspended={loggingOut || checking || hidden || authorityUnknown} />)}
    </main>
  </div>
}
