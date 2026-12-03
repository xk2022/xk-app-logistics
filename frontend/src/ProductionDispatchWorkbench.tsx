import { useEffect, useRef, useState } from 'react'
import type { Account } from './api'
import { ApiError, getMe } from './api'
import { getTaskDispatch, getTmsResources, TmsApiError } from './tmsApi'
import type { Assignment, DispatchDetail, ResourcePosition, TmsPage } from './tmsApi'
import {
  getProductionRecommendations, makeProductionIntent, productionResultUncertain, productionUuid,
  ProductionDispatchApiError, submitProductionIntent,
} from './productionDispatchApi'
import type {
  ProductionAction, ProductionApproval, ProductionBody, ProductionCandidate, ProductionConfirm,
  ProductionDispatchResult, ProductionIntent, ProductionIssue, ProductionReceipt, ProductionRecommendations,
} from './productionDispatchApi'
import './production-dispatch.css'

interface Props {
  account: Account; onExpired: () => void; suspended?: boolean
  authorityEpoch?: number; onAuthorityUnknown?: () => void
  onDirtyChange?: (dirty: boolean) => void; onBusyChange?: (busy: boolean) => void
}
interface Selection { driverId: string; mainVehicleId: string; trailerId: string; policyVersion: string; approvalId: string; reason: string; ruleCodes: string }
interface Occupation { position: ResourcePosition; code: string; id: string; occupied: boolean | null; assignmentId: string | null }
interface Facts { detail: DispatchDetail; occupation: Occupation[]; occupationError: boolean }
interface Pending { intent: ProductionIntent; unresolved: boolean }
const emptySelection = (): Selection => ({ driverId: '', mainVehicleId: '', trailerId: '', policyVersion: '', approvalId: '', reason: '', ruleCodes: 'SYNTHETIC_D06_INTERNAL_RULE' })
const names: Record<ProductionAction, string> = { issue: '核准', assign: '指派', reassign: '改派', revoke: '撤派' }
const positions: Record<ResourcePosition, string> = { DRIVER: '司機', MAIN: '主車', TRAILER: '拖板' }
const conflictReasons = new Set(['VERSION_CONFLICT', 'INVALID_STATE', 'CONTEXT_MISMATCH', 'SOURCE_CHANGED', 'RESOURCE_OCCUPIED', 'MASTER_UNAVAILABLE'])
const friendly: Record<string, string> = {
  VERSION_CONFLICT: '任務版本已改變，請比較並明確採用重新讀取的版本。',
  CONTEXT_MISMATCH: '任務、資源或政策版本與目前事實不符。', RESOURCE_OCCUPIED: '資源已有有效占用，請重新確認。',
  MASTER_UNAVAILABLE: '資源目前不具行政可用狀態。', NON_WAIVABLE: '法律、安全或必要資格尚未確認，不能以例外豁免。',
  APPROVAL_EXPIRED: '核准已逾期，原憑證不會自動換發。', ALREADY_CONSUMED: '核准已使用，不可重複消耗。',
  NOT_DESIGNATED_APPROVER: '目前帳號不是指定核准人。', NOT_DESIGNATED: '目前帳號不是指定核准人。',
  RULE_NOT_APPROVED: '本次規則尚未列入允許核准的範圍。', APPROVAL_REQUIRED: '本次操作需要有效的單次核准。',
  POLICY_NOT_CONFIRMED: '正式政策尚未核准，操作保持關閉。', IDEMPOTENCY_KEY_REUSED: '原次識別與伺服器記錄不符，停止重試。',
  IDEMPOTENCY_IN_PROGRESS: '相同原次操作仍在處理，請稍後明確重試。', WRITE_FAILED: '交易未能完成，請保留原次操作再確認結果。',
}
function ErrorView({ error }: { error: unknown }) {
  if (!error) return null
  return <div className="error-notice" role="alert"><p>{error instanceof Error ? error.message : '讀取失敗，請重新確認。'}</p>
    {error instanceof ProductionDispatchApiError && <><p>{error.reason && (friendly[error.reason] ?? '請依目前回應重新確認操作條件。')}</p><small>錯誤識別：{error.code}{error.actualGeneration !== null && ` · 伺服器任務版本 ${error.actualGeneration}`}</small></>}
    {error instanceof ApiError && Object.keys(error.fields).length > 0 && <ul>{Object.entries(error.fields).map(([key, value]) => <li key={key}>{value}</li>)}</ul>}
  </div>
}
function ResourceFacts({ facts }: { facts: Facts }) {
  return <section className="d06-card" aria-labelledby="d06-current-heading"><h2 id="d06-current-heading">目前已讀派工</h2>
    <p className="d06-generation">目前任務版本 {facts.detail.task.generation}</p><p>{facts.detail.task.taskNo} · {facts.detail.task.orderNo}</p>
    {facts.detail.current ? <><p>目前派工識別：<code>{facts.detail.current.id}</code></p><p>派工記錄狀態：{facts.detail.current.status}</p></> : <p>目前沒有有效的派工記錄。</p>}
    <h3>有效資源占用查詢</h3>
    {facts.occupationError && <p role="status">部分資源占用未能讀取，不能推定已釋放。</p>}
    {!facts.detail.current ? <p>沒有目前派工，請依實際候選重新確認資源。</p> : <ul className="d06-resource-facts">{facts.occupation.map((resource) => <li key={resource.position}><strong>{positions[resource.position]} · {resource.code}</strong><span>{resource.occupied === null ? '占用尚未確認' : resource.occupied ? resource.assignmentId === facts.detail.current?.id ? '本次派工有效占用' : '其他派工有效占用' : '目前無有效占用'}</span></li>)}</ul>}
    <p className="d06-muted">原派工記錄與有效占用分開查詢；歷史記錄不代表目前仍占用。</p>
  </section>
}
function History({ history, onPage, busy }: { history: TmsPage<Assignment>; onPage: (page: number) => void; busy: boolean }) {
  return <section className="d06-card" aria-labelledby="d06-history-heading"><h2 id="d06-history-heading">不可變派工歷史</h2>
    <p>共 {history.totalElements} 筆派工記錄；事件與收據保留當時事實。</p>
    {history.content.length === 0 ? <p>尚無派工歷史。</p> : <ol className="d06-history">{history.content.map((assignment) => <li key={assignment.id}><strong>{assignment.status} · 指派任務版本 {assignment.assignedGeneration}</strong><p>{assignment.driver.driverCode} · {assignment.mainVehicle.plateNo} · {assignment.trailer?.plateNo ?? '未使用拖板'}</p><code>{assignment.id}</code>
      <ul>{assignment.events.map((event) => <li key={event.id}>{event.action} · 任務版本 {event.fromGeneration} → {event.toGeneration}{event.reason && <span className="d06-raw"> · {event.reason}</span>}</li>)}</ul></li>)}</ol>}
    <nav className="d06-actions" aria-label="派工歷史分頁"><button type="button" disabled={busy || history.page === 0} onClick={() => onPage(history.page - 1)}>上一頁派工歷史</button><button type="button" disabled={busy || history.page + 1 >= history.totalPages} onClick={() => onPage(history.page + 1)}>下一頁派工歷史</button></nav>
  </section>
}

/** Reusable but unregistered: only the explicit isolated acceptance entry imports this view. */
export default function ProductionDispatchWorkbench({ account, onExpired, suspended = false, authorityEpoch = 0, onAuthorityUnknown, onDirtyChange, onBusyChange }: Props) {
  const [taskInput, setTaskInput] = useState('')
  const [facts, setFacts] = useState<Facts | null>(null)
  const [remote, setRemote] = useState<Facts | null>(null)
  const [history, setHistory] = useState<TmsPage<Assignment> | null>(null)
  const [selection, setSelection] = useState<Selection>(emptySelection)
  const [recommendations, setRecommendations] = useState<ProductionRecommendations | null>(null)
  const [confirmation, setConfirmation] = useState<ProductionIntent | null>(null)
  const [pending, setPending] = useState<Pending | null>(null)
  const [approvalReceipt, setApprovalReceipt] = useState<ProductionReceipt<ProductionApproval> | null>(null)
  const [commandReceipt, setCommandReceipt] = useState<ProductionReceipt<ProductionDispatchResult> | null>(null)
  const [error, setError] = useState<unknown>(null)
  const [busy, setBusy] = useState(false)
  const [dirty, setDirty] = useState(false)
  const [stale, setStale] = useState(false)
  const [needsRefresh, setNeedsRefresh] = useState(false)
  const [authorizationLost, setAuthorizationLost] = useState(false)
  const [unconfirmedEpoch, setUnconfirmedEpoch] = useState<number | null>(null)
  const active = useRef(true), busyRef = useRef(false)
  const authorizationLostRef = useRef(false)
  const controller = useRef<AbortController | null>(null)
  const confirmButton = useRef<HTMLButtonElement | null>(null)
  const callbacks = useRef({ onExpired, onAuthorityUnknown, onDirtyChange, onBusyChange })
  useEffect(() => { callbacks.current = { onExpired, onAuthorityUnknown, onDirtyChange, onBusyChange } }, [onExpired, onAuthorityUnknown, onDirtyChange, onBusyChange])
  useEffect(() => { active.current = true; return () => { active.current = false; controller.current?.abort(); callbacks.current.onDirtyChange?.(false); callbacks.current.onBusyChange?.(false) } }, [])
  useEffect(() => { callbacks.current.onDirtyChange?.(dirty || pending !== null || confirmation !== null) }, [dirty, pending, confirmation])
  useEffect(() => { callbacks.current.onBusyChange?.(busy) }, [busy])
  useEffect(() => { if (confirmation) confirmButton.current?.focus() }, [confirmation])
  useEffect(() => {
    const protect = (event: BeforeUnloadEvent) => { if (dirty || pending || busy) { event.preventDefault(); event.returnValue = '' } }
    window.addEventListener('beforeunload', protect)
    return () => window.removeEventListener('beforeunload', protect)
  }, [dirty, pending, busy])

  const begin = (): AbortSignal | null => {
    if (busyRef.current || authorizationLostRef.current) return null
    busyRef.current = true; setBusy(true); setError(null)
    controller.current = new AbortController()
    return controller.current.signal
  }
  const finish = () => { busyRef.current = false; if (active.current) setBusy(false) }
  const invalidate = () => {
    authorizationLostRef.current = true; setAuthorizationLost(true); controller.current?.abort()
    setFacts(null); setRemote(null); setHistory(null); setRecommendations(null); setSelection(emptySelection())
    setPending(null); setConfirmation(null); setApprovalReceipt(null); setCommandReceipt(null); setTaskInput(''); setDirty(false)
    callbacks.current.onExpired()
  }
  const reportError = async (failure: unknown) => {
    if (!active.current) return
    setError(failure)
    const status = failure instanceof ApiError ? failure.status : 0
    if (status === 401) { invalidate(); return }
    if (status === 403 && !(failure instanceof ProductionDispatchApiError && failure.code === 'HARNESS_FORBIDDEN')) {
      // A security403 may be CSRF or lost role. Verify the actor without retrying any write.
      try {
        const current = await getMe()
        if (active.current && (current.id !== account.id || !current.enabled || current.mustChangePassword || current.role === 'DRIVER')) invalidate()
      } catch (verification) {
        if (active.current) {
          if (verification instanceof ApiError && verification.status === 401) invalidate()
          else { setUnconfirmedEpoch(authorityEpoch); callbacks.current.onAuthorityUnknown?.() }
        }
      }
    }
    if (failure instanceof TmsApiError && status === 403 && failure.reason !== 'CSRF_INVALID') invalidate()
  }
  const readFacts = async (taskId: string, signal: AbortSignal): Promise<Facts> => {
    const detail = await getTaskDispatch(taskId, { historyPage: 0, historySize: 10 }, signal)
    const current = detail.current
    if (!current) return { detail, occupation: [], occupationError: false }
    const sources = [
      { position: 'DRIVER' as const, id: current.driver.id, code: current.driver.driverCode },
      { position: 'MAIN' as const, id: current.mainVehicle.id, code: current.mainVehicle.plateNo },
      ...(current.trailer ? [{ position: 'TRAILER' as const, id: current.trailer.id, code: current.trailer.plateNo }] : []),
    ]
    let occupationError = false
    const occupation = await Promise.all(sources.map(async (source): Promise<Occupation> => {
      try {
        const page = await getTmsResources({ taskId, assignmentId: current.id, position: source.position, page: 0, size: 100, q: source.code }, signal)
        const candidate = page.content.find((value) => value.id.toLowerCase() === source.id.toLowerCase())
        if (!candidate) { occupationError = true; return { ...source, occupied: null, assignmentId: null } }
        return { ...source, occupied: candidate.occupied, assignmentId: candidate.occupation?.assignmentId ?? null }
      } catch (failure) {
        if (failure instanceof ApiError && [401, 403].includes(failure.status)) throw failure
        occupationError = true; return { ...source, occupied: null, assignmentId: null }
      }
    }))
    return { detail, occupation, occupationError }
  }
  const loadTask = async () => {
    if (pending || dirty || confirmation) { setError(new ApiError(400, '本機內容尚未處理，請先明確保留或捨棄。')); return }
    if (!productionUuid(taskInput.trim())) { setError(new ApiError(400, '請提供完整任務識別。')); return }
    const signal = begin(); if (!signal) return
    try {
      const loaded = await readFacts(taskInput.trim().toLowerCase(), signal)
      if (!active.current) return
      setFacts(loaded); setHistory(loaded.detail.history); setRemote(null); setRecommendations(null); setApprovalReceipt(null); setCommandReceipt(null); setNeedsRefresh(false); setStale(false)
      const current = loaded.detail.current
      setSelection({ ...emptySelection(), driverId: current?.driver.id ?? '', mainVehicleId: current?.mainVehicle.id ?? '', trailerId: current?.trailer?.id ?? '' })
      setDirty(false)
    } catch (failure) { await reportError(failure) } finally { finish() }
  }
  const refresh = async () => {
    if (!facts) return
    const signal = begin(); if (!signal) return
    try { const fresh = await readFacts(facts.detail.task.taskId, signal); if (active.current) setRemote(fresh) }
    catch (failure) { await reportError(failure) } finally { finish() }
  }
  const adopt = () => {
    if (!remote || pending || busy) return
    setFacts(remote); setHistory(remote.detail.history); setRemote(null); setStale(false); setNeedsRefresh(false); setRecommendations(null); setConfirmation(null)
    setSelection((current) => ({ ...current, approvalId: '' })); setDirty(true)
  }
  const readHistory = async (page: number) => {
    if (!facts) return
    const signal = begin(); if (!signal) return
    try { const loaded = await getTaskDispatch(facts.detail.task.taskId, { historyPage: page, historySize: 10 }, signal); if (active.current) setHistory(loaded.history) }
    catch (failure) { await reportError(failure) } finally { finish() }
  }
  const readRecommendations = async () => {
    if (!facts || pending) return
    const signal = begin(); if (!signal) return
    try { const result = await getProductionRecommendations(facts.detail.task.taskId, 20, signal); if (active.current) setRecommendations(result) }
    catch (failure) { await reportError(failure) } finally { finish() }
  }
  const change = (patch: Partial<Selection>) => { if (busy || pending) return; setSelection((current) => ({ ...current, ...patch })); setDirty(true); setConfirmation(null) }
  const select = (candidate: ProductionCandidate) => {
    if (!facts || !recommendations || recommendations.generation !== facts.detail.task.generation || busy || pending || stale || needsRefresh) return
    change({ driverId: candidate.driverId, mainVehicleId: candidate.mainVehicleId, trailerId: candidate.trailerId ?? '', policyVersion: recommendations.policyVersion, approvalId: '' })
  }
  const review = (action: ProductionAction) => {
    if (!facts || busy || pending || stale || needsRefresh || action === 'issue' && account.role !== 'ADMIN') return
    const current = facts.detail.current
    if ((action === 'assign' && current !== null) || ((action === 'reassign' || action === 'revoke') && current === null)) return
    const resources = { expectedGeneration: facts.detail.task.generation, driverId: selection.driverId.trim(), mainVehicleId: selection.mainVehicleId.trim(), trailerId: selection.trailerId.trim() || null, policyVersion: selection.policyVersion.trim() }
    const body: ProductionBody = action === 'revoke' ? { expectedGeneration: facts.detail.task.generation, reason: selection.reason }
      : action === 'issue' ? { ...resources, ruleCodes: selection.ruleCodes.split(',').map((rule) => rule.trim()), reason: selection.reason }
        : { ...resources, approvalId: selection.approvalId.trim() || null, ...(action === 'reassign' ? { reason: selection.reason } : {}) }
    try { setConfirmation(makeProductionIntent(action, facts.detail.task.taskId, current?.id ?? null, body)); setError(null) }
    catch (failure) { setError(failure) }
  }
  const send = async (operation: Pending) => {
    const signal = begin(); if (!signal) return
    setPending(operation); setConfirmation(null)
    try {
      const receipt = await submitProductionIntent(operation.intent, signal)
      if (!active.current) return
      setPending(null); setStale(false)
      if (operation.intent.action === 'issue') {
        const approved = receipt as ProductionReceipt<ProductionApproval>
        setApprovalReceipt(approved); setSelection((current) => ({ ...current, approvalId: approved.data.approvalId })); setDirty(true)
      } else {
        setCommandReceipt(receipt as ProductionReceipt<ProductionDispatchResult>); setNeedsRefresh(true); setDirty(false)
        setSelection((current) => ({ ...current, approvalId: '' }))
      }
    } catch (failure) {
      if (!active.current) return
      const uncertain = productionResultUncertain(failure, operation.unresolved)
      setPending(uncertain ? { ...operation, unresolved: true } : null)
      if (failure instanceof ProductionDispatchApiError && failure.reason !== null && conflictReasons.has(failure.reason)) setStale(true)
      await reportError(failure)
    } finally { finish() }
  }
  const discard = () => {
    if (busy) return
    setPending(null); setConfirmation(null); setSelection(emptySelection()); setDirty(false); setError(null); setRemote(null); setRecommendations(null); setStale(false)
    if (facts) setNeedsRefresh(true)
  }
  const [discarding, setDiscarding] = useState(false)
  const locked = busy || pending !== null
  const newCommandBlocked = locked || stale || needsRefresh
  const keyReused = error instanceof ProductionDispatchApiError && error.reason === 'IDEMPOTENCY_KEY_REUSED'
  if (suspended || unconfirmedEpoch === authorityEpoch) return null
  if (authorizationLost || !account.enabled || account.mustChangePassword || account.role === 'DRIVER') return <section className="d06-card"><h1>此帳號無法存取整單派工資料</h1><p>請使用有權管理派工的目前帳號。</p></section>

  return <section className="d06-workbench" data-d06-acceptance-workbench>
    <header><p className="d06-eyebrow">隔離合成驗證 · 正式交易未啟用</p><h1>調度整合工作台</h1><p>推薦只供比較，資源仍須由人員明確選擇。每次操作由伺服器重新驗證資格、政策、版本及有效占用。</p></header>
    <section className="d06-card"><h2>讀取任務</h2><form className="d06-task-form" onSubmit={(event) => { event.preventDefault(); void loadTask() }}><label htmlFor="d06-task">任務識別</label><input id="d06-task" value={taskInput} onChange={(event) => setTaskInput(event.target.value)} disabled={busy || Boolean(pending) || dirty || Boolean(confirmation)} autoComplete="off" /><button type="submit" disabled={busy || Boolean(pending) || dirty || Boolean(confirmation)}>載入任務</button></form></section>
    <ErrorView error={error} />
    {busy && <p role="status">正在等待伺服器確認…</p>}
    {facts && <>
      <ResourceFacts facts={facts} />
      {(needsRefresh || stale) && <aside className="d06-warning" role="status"><strong>{stale ? '版本或條件已改變，本機內容保留' : '收據是當時結果，請重新讀取目前派工'}</strong><p>不會自動採用新版本、覆寫選擇或重送。</p></aside>}
      <div className="d06-actions"><button type="button" disabled={busy} onClick={() => { void refresh() }}>重新讀取目前派工</button></div>
      {remote && <section className="d06-card d06-comparison" aria-label="重新讀取的版本比較"><h2>重新讀取的版本比較</h2><p>原任務版本 {facts.detail.task.generation} · 重新讀取任務版本 {remote.detail.task.generation}</p><p>{remote.detail.current ? `重新讀取的目前派工：${remote.detail.current.id}` : '重新讀取時沒有目前派工。'}</p><p>採用會清除舊核准識別，保留其他本機選擇；這不會重送先前操作。</p><button type="button" disabled={busy || Boolean(pending)} onClick={adopt}>採用重新讀取的任務版本</button></section>}
      <section className="d06-card" aria-labelledby="d06-recommend-heading"><h2 id="d06-recommend-heading">推薦診斷</h2><p>查詢與選取都不會派工。未列入推薦的組合仍須由伺服器獨立判斷；選用空拖板不會被視為已核准。</p><button type="button" disabled={busy || Boolean(pending)} onClick={() => { void readRecommendations() }}>查詢推薦</button>
        {recommendations && <><p>診斷任務版本 {recommendations.generation} · 政策版本 <code>{recommendations.policyVersion}</code></p><p>診斷時間：<time dateTime={recommendations.evaluatedAt}>{recommendations.evaluatedAt}</time></p>{recommendations.truncated && <p>只顯示有界候選，結果已截斷。</p>}
          {recommendations.candidates.length === 0 ? <p>目前沒有可呈現的推薦，未取得任何派工授權。</p> : <ol className="d06-recommendations">{recommendations.candidates.map((candidate) => <li key={`${candidate.driverId}/${candidate.mainVehicleId}/${candidate.trailerId}`}><h3>推薦 {candidate.rank}</h3><dl><div><dt>司機識別</dt><dd><code>{candidate.driverId}</code></dd></div><div><dt>主車識別</dt><dd><code>{candidate.mainVehicleId}</code></dd></div><div><dt>拖板識別</dt><dd><code>{candidate.trailerId ?? '未選用拖板'}</code></dd></div></dl><p>診斷原因：{candidate.reasons.join('、') || '未提供額外說明'}</p><button type="button" disabled={newCommandBlocked || recommendations.generation !== facts.detail.task.generation} onClick={() => select(candidate)}>選取推薦 {candidate.rank}</button></li>)}</ol>}</>}
      </section>
      <section className="d06-card" aria-labelledby="d06-manual-heading"><h2 id="d06-manual-heading">人工確認派工</h2><p>使用已讀任務版本 {facts.detail.task.generation}。選取或填入識別不代表取得資格或例外豁免。</p>
        <div className="d06-fields">{([
          ['driverId', '司機識別'], ['mainVehicleId', '主車識別'], ['trailerId', '拖板識別（可空白）'], ['policyVersion', '政策版本'], ['approvalId', '例外核准識別（可空白）'],
        ] as const).map(([field, label]) => <div key={field}><label htmlFor={`d06-${field}`}>{label}</label><input id={`d06-${field}`} value={selection[field]} disabled={locked} autoComplete="off" onChange={(event) => change({ [field]: event.target.value })} /></div>)}
          <div className="d06-wide"><label htmlFor="d06-reason">操作原因</label><textarea id="d06-reason" rows={3} value={selection.reason} disabled={locked} onChange={(event) => change({ reason: event.target.value })} /></div>
          {account.role === 'ADMIN' && <div className="d06-wide"><label htmlFor="d06-rules">例外規則（以逗號分隔）</label><input id="d06-rules" value={selection.ruleCodes} disabled={locked} onChange={(event) => change({ ruleCodes: event.target.value })} /><p className="d06-muted">ADMIN 角色不代表指定核准人；適用規則、期限及指定身份由伺服器核對。</p></div>}
        </div>
        <div className="d06-actions">{account.role === 'ADMIN' && <button type="button" disabled={newCommandBlocked} onClick={() => review('issue')}>檢視單次核准確認</button>}{facts.detail.current === null ? <button type="button" className="primary-button" disabled={newCommandBlocked} onClick={() => review('assign')}>檢視指派確認</button> : <><button type="button" className="primary-button" disabled={newCommandBlocked} onClick={() => review('reassign')}>檢視改派確認</button><button type="button" disabled={newCommandBlocked} onClick={() => review('revoke')}>檢視撤派確認</button></>}
          <button type="button" disabled={busy} onClick={() => setDiscarding(true)}>捨棄本機內容</button></div>
        {discarding && <aside className="d06-warning" role="group" aria-label="確認捨棄本機內容"><p>這只清除本頁的選擇與重試資訊，不會撤回可能已提交的交易。</p><button type="button" disabled={busy} onClick={() => { discard(); setDiscarding(false) }}>確認捨棄本機內容</button><button type="button" onClick={() => setDiscarding(false)}>保留本機內容</button></aside>}
      </section>
      {confirmation && <section className="d06-card d06-confirmation" role="dialog" aria-modal="false" aria-label={`${names[confirmation.action]}確認`}><h2>{names[confirmation.action]}確認</h2><dl><div><dt>任務版本</dt><dd>{confirmation.body.expectedGeneration}</dd></div>{confirmation.action !== 'revoke' && <><div><dt>司機識別</dt><dd><code>{(confirmation.body as ProductionConfirm).driverId}</code></dd></div><div><dt>主車識別</dt><dd><code>{(confirmation.body as ProductionConfirm).mainVehicleId}</code></dd></div><div><dt>拖板識別</dt><dd><code>{(confirmation.body as ProductionConfirm).trailerId ?? '未選用拖板'}</code></dd></div><div><dt>政策版本</dt><dd><code>{(confirmation.body as ProductionConfirm).policyVersion}</code></dd></div></>}{'reason' in confirmation.body && <div><dt>本次原因</dt><dd className="d06-raw">{confirmation.body.reason}</dd></div>}{confirmation.action === 'issue' && <div><dt>本次例外規則</dt><dd>{(confirmation.body as ProductionIssue).ruleCodes.join('、')}</dd></div>}</dl><p>{confirmation.action === 'issue' ? '核准只產生單次憑證，不會自動派工。法律、安全、未知資格與外部占用不能豁免。' : '送出後由伺服器同交易重新檢查；失敗不會保留部分占用或核准消耗。'}</p><div className="d06-actions"><button ref={confirmButton} type="button" className="primary-button" disabled={busy || Boolean(pending) || stale || needsRefresh} onClick={() => { void send({ intent: confirmation, unresolved: false }) }}>確認{names[confirmation.action]}</button><button type="button" disabled={busy} onClick={() => setConfirmation(null)}>返回修改本機內容</button></div></section>}
      {pending && !busy && <section className="d06-warning" role="status"><h2>{keyReused ? '原次識別不一致，停止重試' : '操作結果尚未確認'}</h2><p>原次內容、任務版本與識別已凍結，不能換內容或新識別重送。讀取目前狀態不會判定原請求是否回滾。</p>{!keyReused && <button type="button" className="primary-button" onClick={() => { void send(pending) }}>以原請求重試</button>}</section>}
      {approvalReceipt && <section className="d06-card" aria-label="核准原始收據"><h2>核准原始收據</h2><p>{approvalReceipt.replayed ? '已取得原次核准收據。' : '已收到核准收據；尚未派工。'}</p><p>核准識別：<code>{approvalReceipt.data.approvalId}</code></p><p>核准任務版本 {approvalReceipt.data.generation}</p><p>政策版本 <code>{approvalReceipt.data.policyVersion}</code></p><p>有效期限 <time dateTime={approvalReceipt.data.expiresAt}>{approvalReceipt.data.expiresAt}</time></p><p>伺服器會在真正消耗時重新驗證，不因畫面顯示而保證仍有效。</p></section>}
      {commandReceipt && <section className="d06-card" aria-label="交易原始收據"><h2>交易原始收據</h2><p>{commandReceipt.replayed ? '已取得原次交易收據。' : '已收到交易收據。'}</p><p>收據狀態 {commandReceipt.data.status} · 收據任務版本 {commandReceipt.data.generation}</p><p>派工識別：<code>{commandReceipt.data.assignmentId}</code></p><p>政策版本 <code>{commandReceipt.data.policyVersion}</code></p><p>收據只代表該次結果，不替代重新讀取的目前派工。</p></section>}
      {history && <History history={history} onPage={(page) => { void readHistory(page) }} busy={busy} />}
    </>}
  </section>
}
