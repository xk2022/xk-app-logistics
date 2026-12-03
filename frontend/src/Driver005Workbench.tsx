import { useCallback, useEffect, useRef, useState } from 'react'
import { ApiError } from './api'
import type { Account } from './api'
import { ErrorNotice } from './AuthForms'
import { createDriver005Scope, Driver005ApiError, driver005Review, getDriver005Photo, getDriver005Task, listDriver005Tasks, pauseDriver005Scope, prepareDriver005Command, prepareDriver005Upload, resumeDriver005Scope, retireDriver005Intent, retireDriver005Scope, sendDriver005Intent } from './driver005Api'
import type { Driver005Action, Driver005Detail, Driver005Exception, Driver005Intent, Driver005Photo, Driver005Purpose, Driver005Receipt, Driver005Scope, Driver005SupplementContext, Driver005Task, Driver005UploadProgress } from './driver005Api'
import { driver005PhotoLimits, forgetDriver005Photo, prepareDriver005Photo } from './driver005Photo'
import type { PreparedDriver005Photo } from './driver005Photo'
import './driver005.css'

interface Props {
  account: Account; authorityEpoch: number; suspended: boolean; onExpired: () => void; onAuthorityUnknown: () => void
  onDirtyChange: (value: boolean) => void; onBusyChange: (value: boolean) => void
}
const phaseLabels = { WAITING: '待出發', DEPARTED: '已出發', IN_PROGRESS: '運輸途中', AWAITING_COMPLETION: '已抵達／待提交' }
const purposeLabels: Record<Driver005Purpose, string> = { DEPARTURE: '出發', ARRIVAL: '抵達', EXCEPTION: '異常' }
const actionLabels: Record<Driver005Action, string> = { ACK: '接受派工', DEPART: '出發', PROGRESS: '開始運輸', ARRIVE: '回報抵達', SUBMIT: '提交完成', UPLOAD_PHOTO: '上傳照片', REPORT_EXCEPTION: '回報異常', SUPPLEMENT: '提交補件' }
function present(value: string | null) { return value === null ? '未提供' : value === '' ? '（未填內容）' : value }
function at(value: string | null) { return value === null ? '尚未發生' : new Intl.DateTimeFormat('zh-TW', { dateStyle: 'medium', timeStyle: 'medium', timeZone: 'Asia/Taipei' }).format(new Date(value)) }
function size(bytes: number) { return `${(bytes / 1024 / 1024).toFixed(2)} MiB` }
function idEqual(a: string, b: string) { return a.toLowerCase() === b.toLowerCase() }

export default function Driver005Workbench(props: Props) {
  const { account, authorityEpoch, suspended, onExpired, onAuthorityUnknown, onDirtyChange, onBusyChange } = props
  const [tasks, setTasks] = useState<Driver005Task[]>([])
  const [seenEpoch, setSeenEpoch] = useState(-1)
  const [error, setError] = useState<unknown>(null)
  const [selected, setSelected] = useState<string | null>(null)
  const [next, setNext] = useState<string | null>(null)
  const [dirty, setDirty] = useState(false)
  const [busy, setBusy] = useState(false)
  const [notice, setNotice] = useState('')
  const [refresh, setRefresh] = useState(0)
  const failed = useCallback((failure: unknown) => {
    if (failure instanceof ApiError && failure.status === 401) onExpired()
    else if (failure instanceof ApiError && failure.status === 403) onAuthorityUnknown()
    else setError(failure)
  }, [onExpired, onAuthorityUnknown])
  useEffect(() => {
    if (account.role !== 'DRIVER' || !account.enabled || account.mustChangePassword || suspended) return
    const controller = new AbortController()
    void listDriver005Tasks(controller.signal).then((value) => {
      if (controller.signal.aborted) return
      setTasks(value); setError(null); setSeenEpoch(authorityEpoch)
    }).catch((failure: unknown) => { if (!controller.signal.aborted) { failed(failure); setSeenEpoch(authorityEpoch) } })
    return () => controller.abort()
  }, [account.id, account.role, account.enabled, account.mustChangePassword, authorityEpoch, suspended, refresh, failed])
  const taskDirty = useCallback((value: boolean) => { setDirty(value); onDirtyChange(value) }, [onDirtyChange])
  const taskBusy = useCallback((value: boolean) => { setBusy(value); onBusyChange(value) }, [onBusyChange])
  const observed = useCallback((task: Driver005Task) => { setTasks((previous) => previous.map((value) => idEqual(value.assignmentId, task.assignmentId) ? task : value)) }, [])
  const missing = useCallback(() => { setSelected(null); setNext(null); setDirty(false); setBusy(false); onDirtyChange(false); onBusyChange(false); setNotice('任務已無法以目前身分讀取，本頁任務、照片與原次操作已清除。'); setRefresh((value) => value + 1) }, [onDirtyChange, onBusyChange])
  const open = (id: string) => {
    if (selected === id) return
    if (dirty || busy) { setNext(id); return }
    setSelected(id); setNotice(''); setError(null)
  }
  if (account.role !== 'DRIVER' || !account.enabled || account.mustChangePassword) return <section className="d005-card"><h1>此工作台僅限有效司機本人</h1><p>目前身分不會載入司機任務。</p></section>
  const privateHidden = suspended || seenEpoch !== authorityEpoch
  return <section data-testid="driver005-workbench" aria-labelledby="driver005-title">
    <div className="d005-tools"><div><p className="eyebrow">DRIVER WORKSPACE</p><h1 id="driver005-title">我的司機任務</h1><p className="d005-muted">依序接受派工、上傳照片及回報進度；提交完成後仍待主管確認。</p></div>
      <button type="button" disabled={suspended || busy} onClick={() => { setRefresh((value) => value + 1) }}>重新讀取任務列表</button></div>
    {notice && <p role="status" className="d005-warning">{notice}</p>}
    {!privateHidden && <ErrorNotice error={error} />}
    {next && !privateHidden && <section className="d005-warning" role="group" aria-label="切換任務確認"><h2>切換會清除本機操作</h2><p>先前請求可能已有伺服器結果；切換不會撤回交易。</p><button type="button" onClick={() => { setSelected(next); setNext(null); setDirty(false); setBusy(false); onDirtyChange(false); onBusyChange(false) }}>確認清除並切換任務</button><button type="button" onClick={() => setNext(null)}>留在原任務</button></section>}
    {privateHidden && <p role="status">正在重新確認本人任務，私有內容暫時隱藏…</p>}
    <div className="d005-grid">
      {!privateHidden && <aside className="d005-card" aria-label="本人任務列表">
        {!error && tasks.length === 0 && <p>目前沒有可操作的本人任務。</p>}
        <ul className="d005-task-list">{tasks.map((task) => <li key={task.assignmentId}><button type="button" className="d005-task-button" aria-current={selected === task.assignmentId} disabled={busy} onClick={() => open(task.assignmentId)}>
          <strong>{task.taskNo}</strong><span>{present(task.pickupName)} → {present(task.deliveryName)}</span>
          <span className="d005-badge">{task.execution.submissionStatus === 'PENDING_ADMIN_CONFIRMATION' ? '待主管確認' : task.execution.acceptedAt === null ? '待接單' : phaseLabels[task.execution.phase]}</span>
        </button></li>)}</ul>
      </aside>}
      {selected ? <TaskPanel key={selected} assignmentId={selected} authorityEpoch={authorityEpoch} suspended={privateHidden} onExpired={onExpired} onAuthorityUnknown={onAuthorityUnknown} onMissing={missing} onObserved={observed} onDirtyChange={taskDirty} onBusyChange={taskBusy} />
        : !privateHidden && <section className="d005-card"><h2>選擇本人任務</h2><p>此工作空間不提供其他司機、整單或管理確認資料。</p></section>}
    </div>
  </section>
}

interface PanelProps {
  assignmentId: string; authorityEpoch: number; suspended: boolean; onExpired: () => void; onAuthorityUnknown: () => void
  onMissing: () => void; onObserved: (task: Driver005Task) => void; onDirtyChange: (value: boolean) => void; onBusyChange: (value: boolean) => void
}
function TaskPanel({ assignmentId, authorityEpoch, suspended, onExpired, onAuthorityUnknown, onMissing, onObserved, onDirtyChange, onBusyChange }: PanelProps) {
  const [detail, setDetail] = useState<Driver005Detail | null>(null)
  const [incoming, setIncoming] = useState<Driver005Detail | null>(null)
  const [seenEpoch, setSeenEpoch] = useState(-1)
  const [reading, setReading] = useState(false)
  const [readFailure, setReadFailure] = useState<unknown>(null)
  const [error, setError] = useState<unknown>(null)
  const [intent, setIntent] = useState<Driver005Intent | null>(null)
  const [attempted, setAttempted] = useState(false)
  const [outcomeUnknown, setOutcomeUnknown] = useState(false)
  const [busy, setBusy] = useState(false)
  const [progress, setProgress] = useState<Driver005UploadProgress | null>(null)
  const [receipt, setReceipt] = useState<Driver005Receipt | null>(null)
  const [selected, setSelected] = useState<string[]>([])
  const [exceptionSelected, setExceptionSelected] = useState<string[]>([])
  const [reason, setReason] = useState('')
  const [supplementId, setSupplementId] = useState('')
  const [supplementReason, setSupplementReason] = useState('')
  const [supplementSelected, setSupplementSelected] = useState<string[]>([])
  const [inputEpoch, setInputEpoch] = useState(0)
  const [photoDirty, setPhotoDirty] = useState(0)
  const [confirmDiscard, setConfirmDiscard] = useState<'discard' | 'adopt' | null>(null)
  const [notice, setNotice] = useState('')
  const scope = useRef<Driver005Scope | null>(null)
  const readController = useRef<AbortController | null>(null)
  const alive = useRef(true)
  const detailRef = useRef<Driver005Detail | null>(null)
  const intentRef = useRef<Driver005Intent | null>(null)
  const dirtyRef = useRef(false)
  const photoStates = useRef(new Set<string>())
  const reviewElement = useRef<HTMLElement | null>(null)
  const dirty = intent !== null || reason.length > 0 || supplementReason.length > 0 || selected.length > 0 || exceptionSelected.length > 0 || supplementSelected.length > 0 || photoDirty > 0
  useEffect(() => { dirtyRef.current = dirty; onDirtyChange(dirty) }, [dirty, onDirtyChange])
  useEffect(() => { onBusyChange(busy) }, [busy, onBusyChange])
  useEffect(() => { if (intent && !suspended) reviewElement.current?.focus() }, [intent, suspended])
  const fail = useCallback((failure: unknown) => {
    if (failure instanceof ApiError && failure.status === 401) onExpired()
    else if (failure instanceof ApiError && failure.status === 403) onAuthorityUnknown()
    else if (failure instanceof ApiError && failure.status === 404) onMissing()
    else setError(failure)
  }, [onExpired, onAuthorityUnknown, onMissing])
  const apply = useCallback((value: Driver005Detail, force: boolean) => {
    if (detailRef.current && dirtyRef.current && !force) setIncoming(value)
    else { detailRef.current = value; setDetail(value); setIncoming(null) }
    onObserved(value.task); setReadFailure(null); setSeenEpoch(authorityEpoch)
  }, [onObserved, authorityEpoch])
  useEffect(() => {
    alive.current = true
    const own = createDriver005Scope(); scope.current = own
    return () => { alive.current = false; readController.current?.abort(); retireDriver005Scope(own); if (scope.current === own) scope.current = null }
  }, [assignmentId])
  useEffect(() => {
    const own = scope.current
    if (!own) return
    if (suspended) { pauseDriver005Scope(own); readController.current?.abort(); return }
    resumeDriver005Scope(own)
    const controller = new AbortController(); readController.current = controller
    void getDriver005Task(assignmentId, controller.signal).then((value) => { if (alive.current && !controller.signal.aborted && scope.current === own) apply(value, false) })
      .catch((failure: unknown) => { if (alive.current && !controller.signal.aborted && scope.current === own) { setReadFailure(failure); setSeenEpoch(authorityEpoch); fail(failure) } })
    return () => controller.abort()
  }, [assignmentId, authorityEpoch, suspended, apply, fail])
  const load = async (force = false) => {
    const own = scope.current; if (!own || suspended) return
    readController.current?.abort(); const controller = new AbortController(); readController.current = controller
    setReading(true)
    try { const value = await getDriver005Task(assignmentId, controller.signal); if (alive.current && !controller.signal.aborted && scope.current === own) { apply(value, force); setError(null) } }
    catch (failure) { if (alive.current && !controller.signal.aborted && scope.current === own) { setReadFailure(failure); fail(failure) } }
    finally { if (alive.current && !controller.signal.aborted && scope.current === own) setReading(false) }
  }
  const photoChanged = useCallback((id: string, value: boolean) => {
    const states = photoStates.current, previous = states.has(id)
    if (previous === value) return
    if (value) states.add(id); else states.delete(id)
    if (alive.current) setPhotoDirty(states.size)
  }, [])
  const prepare = (action: Exclude<Driver005Action, 'UPLOAD_PHOTO'>, input: unknown = {}) => {
    if (!scope.current || !detail || busy || suspended || intent || incoming || readFailure) return
    try { const next = prepareDriver005Command(scope.current, action, detail.task, input); intentRef.current = next; setIntent(next); setAttempted(false); setOutcomeUnknown(false); setError(null); setConfirmDiscard(null); setProgress(null) }
    catch (failure) { fail(failure) }
  }
  const prepareUpload = (purpose: Driver005Purpose, photo: PreparedDriver005Photo, context?: Driver005SupplementContext) => {
    if (!scope.current || !detail || busy || suspended || intent || incoming || readFailure) return
    try { const next = prepareDriver005Upload(scope.current, detail.task, purpose, photo, context); intentRef.current = next; setIntent(next); setAttempted(false); setOutcomeUnknown(false); setError(null); setConfirmDiscard(null); setProgress(null) }
    catch (failure) { fail(failure) }
  }
  const send = async () => {
    const original = intentRef.current, own = scope.current
    if (!original || !own || busy || suspended || readFailure) return
    setBusy(true); setError(null); setAttempted(true)
    try {
      const result = await sendDriver005Intent(original, undefined, (value) => { if (alive.current && scope.current === own) setProgress(value) })
      if (!alive.current || scope.current !== own || intentRef.current !== original) return
      setReceipt(result); retireDriver005Intent(original); intentRef.current = null; setIntent(null); setAttempted(false); setOutcomeUnknown(false); setProgress(null); setConfirmDiscard(null)
      if (original.action === 'DEPART' || original.action === 'ARRIVE') setSelected([])
      if (original.action === 'REPORT_EXCEPTION') { setReason(''); setExceptionSelected([]) }
      if (original.action === 'SUPPLEMENT') { setSupplementReason(''); setSupplementSelected([]) }
      if (original.action === 'UPLOAD_PHOTO') setInputEpoch((value) => value + 1)
      await load(true)
    } catch (failure) { if (alive.current && scope.current === own && intentRef.current === original) { if (failure instanceof Driver005ApiError && failure.uncertain) setOutcomeUnknown(true); fail(failure) } }
    finally { if (alive.current && scope.current === own) { setBusy(false); setProgress(null) } }
  }
  const discard = (adopt: boolean) => {
    if (busy) return
    if (intentRef.current) retireDriver005Intent(intentRef.current)
    intentRef.current = null; setIntent(null); setAttempted(false); setOutcomeUnknown(false); setError(null); setProgress(null); setConfirmDiscard(null)
    setInputEpoch((value) => value + 1); setSelected([]); setExceptionSelected([]); setSupplementSelected([])
    if (adopt && incoming) { detailRef.current = incoming; setDetail(incoming); setIncoming(null) }
    setNotice('已清除本機原次操作；不代表伺服器交易被撤回。文字輸入保留，照片請依目前階段重新選取。')
  }
  const hidden = suspended || seenEpoch !== authorityEpoch || detail === null || readFailure !== null
  if (hidden) return <section className="d005-card" role="status"><h2>正在確認本人任務</h2><p>任務與照片內容暫時隱藏。</p>{!suspended && <><ErrorNotice error={readFailure} /><button type="button" disabled={reading} onClick={() => { void load(false) }}>讀取最新任務</button></>}</section>
  const task = detail.task, execution = task.execution, editable = !busy && !reading && !intent && !incoming && detail.policy.enabled && detail.policy.canReadPhotos
  const used = new Set(detail.history.filter((event) => ['DEPART', 'ARRIVE', 'REPORT_EXCEPTION', 'SUPPLEMENT'].includes(event.action)).flatMap((event) => event.photoIds).map((id) => id.toLowerCase()))
  const available = (photo: Driver005Photo, purpose: Driver005Purpose) => photo.purpose === purpose && photo.executionVersion === execution.version && !used.has(photo.id.toLowerCase()) && photo.exceptionId === null
  const stage = execution.phase === 'WAITING' ? 'DEPARTURE' : execution.phase === 'IN_PROGRESS' ? 'ARRIVAL' : null
  const stagePhotos = stage ? detail.photos.filter((photo) => available(photo, stage)) : []
  const stageCount = stage ? detail.photos.filter((photo) => photo.purpose === stage && photo.executionVersion === execution.version && photo.exceptionId === null).length : 0
  const exceptionPhotos = detail.photos.filter((photo) => available(photo, 'EXCEPTION'))
  const exceptionCount = detail.photos.filter((photo) => photo.purpose === 'EXCEPTION' && photo.executionVersion === execution.version && photo.exceptionId === null).length
  const activeCase = detail.exceptions.find((value) => value.id === supplementId && value.status === 'NEEDS_SUPPLEMENT' && value.activeRequest)
  const supplementPhotos = activeCase ? detail.photos.filter((photo) => photo.purpose === 'EXCEPTION' && photo.executionVersion === execution.version && photo.exceptionId === activeCase.id && photo.requestId === activeCase.activeRequest!.id && photo.caseVersion === activeCase.version && !used.has(photo.id.toLowerCase())) : []
  const supplementCount = activeCase ? detail.photos.filter((photo) => photo.purpose === 'EXCEPTION' && photo.executionVersion === execution.version && photo.exceptionId === activeCase.id && photo.requestId === activeCase.activeRequest!.id).length : 0
  // Every currently approved005 case state is unresolved. Resolution belongs to006.
  const blockers = detail.exceptions
  const review = intent ? driver005Review(intent) : null
  const reviewLabel = review ? review.action === 'UPLOAD_PHOTO' ? `上傳${review.caseVersion === undefined ? purposeLabels[review.purpose!] : '補件'}照片` : actionLabels[review.action] : ''
  const toggle = (id: string, current: string[], change: (value: string[]) => void) => change(current.includes(id) ? current.filter((value) => value !== id) : [...current, id])

  return <section className="d005-card" data-testid="driver005-task-detail" aria-label={`任務 ${task.taskNo}`}>
    <div className="d005-tools"><div><h2>{task.taskNo}</h2><span className="d005-badge" data-testid="driver005-current-phase" data-phase={execution.phase} data-version={execution.version}>{execution.submissionStatus === 'PENDING_ADMIN_CONFIRMATION' ? '待主管確認' : execution.acceptedAt === null ? '待接單' : phaseLabels[execution.phase]}</span></div>
      <button type="button" disabled={busy || reading} onClick={() => { void load(false) }}>讀取最新任務</button></div>
    {reading && <p role="status">正在讀取目前任務，不會自動重送操作…</p>}
    {notice && <p role="status" className="d005-warning">{notice}</p>}
    {incoming && <section className="d005-warning" data-testid="driver005-incoming" aria-label="目前狀態與原次來源比較"><h3>已取得新的任務觀察</h3><p>原次來源：派工批次 {task.generation}／執行版本 {execution.version}。目前：派工批次 {incoming.task.generation}／執行版本 {incoming.task.execution.version}，{phaseLabels[incoming.task.execution.phase]}。</p><p>原次操作仍保留原內容；採用目前狀態不會撤回已送出的交易，也不會自動提交新操作。</p><button type="button" disabled={busy} onClick={() => setConfirmDiscard('adopt')}>採用目前狀態並清除原次操作</button></section>}
    {confirmDiscard && <section className="d005-warning" role="group" aria-label="清除原次操作確認"><h3>確認清除本機操作</h3><p>原次請求可能已成功。清除後無法再由此頁以原次內容重試；請先確認最新任務。</p><button type="button" onClick={() => discard(confirmDiscard === 'adopt')}>確認清除本機操作</button><button type="button" onClick={() => setConfirmDiscard(null)}>保留原次操作</button></section>}
    <ErrorNotice error={error} />
    {receipt && <section className="d005-card d005-pending" data-testid="driver005-receipt" aria-label="原次操作收據"><h3>{receipt.replayed ? '重送取得原次成功收據' : '已收到原次成功收據'}</h3><p>{receipt.data.event ? actionLabels[receipt.data.event.action] : '原次操作'} · 伺服器時間 {at(receipt.timestamp)}</p><p className="d005-muted">此為原次結果；目前任務狀態以下方重新讀取資料為準。</p></section>}
    <dl className="d005-source"><dt>任務類型</dt><dd>{present(task.taskKind)}</dd><dt>提貨地點</dt><dd>{present(task.pickupName)}<br />{present(detail.pickupAddress)}</dd><dt>交付地點</dt><dd>{present(task.deliveryName)}<br />{present(detail.deliveryAddress)}</dd><dt>現場聯絡</dt><dd>{detail.siteContact ? <>{present(detail.siteContact.name)}<br />{present(detail.siteContact.phone)}</> : '未提供'}</dd><dt>計畫時間</dt><dd>{present(detail.plannedStartAt)} ～ {present(detail.plannedEndAt)}</dd><dt>主車／拖板</dt><dd>{detail.mainVehiclePlate}／{present(detail.trailerPlate)}</dd><dt>已確認版本</dt><dd>派工批次 {task.generation}／執行版本 {execution.version}</dd></dl>
    {!detail.policy.enabled || !detail.policy.canReadPhotos ? <section className="d005-warning"><h3>操作或照片政策尚未確認</h3><p>此頁不會使用未核准的正式政策，也不會繞過私有照片讀取限制。</p></section> : null}

    {intent && review && <section ref={reviewElement} tabIndex={-1} className="d005-card d005-review" data-testid="driver005-operation-review" role="group" aria-label="司機操作確認"><h3>確認{reviewLabel}</h3><p>{review.taskNo} · 派工批次 {review.generation}／執行版本 {review.executionVersion}</p>
      {review.photoBytes !== undefined && <p>原照片 {size(review.photoBytes)}；原始位元組與用途保持不變。</p>}{review.photoCount > 0 && <p>明確選取 {review.photoCount} 張照片。</p>}{review.reason !== undefined && <p className="d005-preserve">{review.reason}</p>}
      {intent.action === 'SUBMIT' && <p>只提交完成，仍待主管確認；不會釋放司機、主車、拖板或直接結案。</p>}
      {outcomeUnknown && <p className="d005-warning" data-testid="driver005-unknown" role="status">原次結果尚未確認。只可明確讀取狀態或以原內容重試，不會自動提交。</p>}
      {progress && <div data-testid="driver005-upload-progress" role="status">{progress.stage === 'VERIFYING' ? <p>傳送完成，等待伺服器驗證與提交結果…</p> : <><p>{progress.total === null ? '正在傳送照片，總進度尚不可計算…' : `已傳送 ${progress.loaded.toLocaleString()}／${progress.total.toLocaleString()} bytes`}</p>{progress.total !== null && <progress className="d005-progress" max={progress.total} value={Math.min(progress.loaded, progress.total)} aria-label="照片實際傳送進度" />}</>}</div>}
      <div className="d005-actions"><button type="button" className="d005-primary" disabled={busy || reading} onClick={() => { void send() }}>{busy ? '操作處理中…' : attempted ? '以原次內容重試' : '確認送出'}</button><button type="button" disabled={busy || reading} onClick={() => setConfirmDiscard('discard')}>清除本機原次操作</button></div>
    </section>}
    <section aria-label="司機進度操作" className="d005-card">
      <h3>本次進度</h3>
      {execution.acceptedAt === null && <><p>閱讀任務不代表接單，請明確接受目前派工。</p><button type="button" className="d005-primary" disabled={!editable} onClick={() => prepare('ACK')}>接受這次派工</button></>}
      {execution.acceptedAt !== null && execution.phase === 'WAITING' && <p>已接受派工。請先上傳並明確選擇出發照片。</p>}
      {stage && execution.acceptedAt !== null && <>
        <PhotoUploadComposer key={`stage:${stage}:${execution.version}:${inputEpoch}`} id="stage" label={purposeLabels[stage]} purpose={stage} disabled={!editable || stageCount >= 5} count={stageCount} onPrepare={prepareUpload} onDirtyChange={photoChanged} />
        <PhotoChoices title={`${purposeLabels[stage]}照片`} photos={stagePhotos} selected={selected} disabled={!editable} onToggle={(id) => toggle(id, selected, setSelected)} onFailure={fail} assignmentId={assignmentId} readable={detail.policy.canReadPhotos} />
      </>}
      <div className="d005-actions">
        {execution.acceptedAt !== null && execution.phase === 'WAITING' && <button type="button" className="d005-primary" disabled={!editable || selected.length < 1} onClick={() => prepare('DEPART', { photoIds: selected })}>準備出發</button>}
        {execution.phase === 'DEPARTED' && <button type="button" className="d005-primary" disabled={!editable} onClick={() => prepare('PROGRESS')}>開始運輸</button>}
        {execution.phase === 'IN_PROGRESS' && <button type="button" className="d005-primary" disabled={!editable || selected.length < 1} onClick={() => prepare('ARRIVE', { photoIds: selected })}>準備回報抵達</button>}
        {execution.phase === 'AWAITING_COMPLETION' && execution.submissionStatus === 'NOT_SUBMITTED' && <button type="button" className="d005-primary" disabled={!editable || blockers.length > 0} onClick={() => prepare('SUBMIT')}>準備提交完成</button>}
      </div>
      {execution.phase === 'AWAITING_COMPLETION' && blockers.length > 0 && <p className="d005-warning" role="status">仍有 {blockers.length} 件未解除異常，不能提交完成；司機無法自行解除。</p>}
      {execution.submissionStatus === 'PENDING_ADMIN_CONFIRMATION' && <section className="d005-pending d005-card" data-testid="driver005-submission"><h3>已提交，等待主管確認</h3><p>伺服器提交時間：{at(execution.submittedAt)}</p><p>司機、主車與拖板仍由原派工占用，尚未釋放或結案。</p></section>}
    </section>
    {execution.acceptedAt !== null && <section className="d005-card" aria-label="異常回報與補件"><h3>異常回報</h3><p className="d005-muted">異常回報不會自行解除異常；出發與抵達照片不可改作異常證據。</p>
      <div className="d005-stack"><label htmlFor="d005-report-reason">異常原因</label><textarea id="d005-report-reason" value={reason} disabled={!editable} onChange={(event) => setReason(event.target.value)} /><small>{[...reason].length}／2000 字元</small></div>
      <PhotoUploadComposer key={`report:${execution.version}:${inputEpoch}`} id="report" label="異常" purpose="EXCEPTION" disabled={!editable || exceptionCount >= 5} count={exceptionCount} onPrepare={prepareUpload} onDirtyChange={photoChanged} />
      <PhotoChoices title="異常照片" photos={exceptionPhotos} selected={exceptionSelected} disabled={!editable} onToggle={(id) => toggle(id, exceptionSelected, setExceptionSelected)} onFailure={fail} assignmentId={assignmentId} readable={detail.policy.canReadPhotos} />
      <button type="button" disabled={!editable || !reason.trim() || [...reason].length > 2000} onClick={() => prepare('REPORT_EXCEPTION', { reason, photoIds: exceptionSelected })}>準備回報異常</button>
      <ExceptionHistory cases={detail.exceptions} />
      {detail.exceptions.some((value) => value.status === 'NEEDS_SUPPLEMENT' && value.activeRequest) && <section className="d005-card"><h4>依目前要求提交補件</h4><div className="d005-stack"><label htmlFor="d005-supplement-case">補件案件</label><select id="d005-supplement-case" disabled={!editable} value={supplementId} onChange={(event) => { setSupplementId(event.target.value); setSupplementSelected([]) }}><option value="">請選擇本人補件要求</option>{detail.exceptions.filter((value) => value.status === 'NEEDS_SUPPLEMENT' && value.activeRequest).map((value, index) => <option key={value.id} value={value.id}>補件要求 {index + 1} · {at(value.activeRequest!.requestedAt)}</option>)}</select></div>
        {activeCase && <><p className="d005-preserve">要求原因：{activeCase.activeRequest!.reason}</p><div className="d005-stack"><label htmlFor="d005-supplement-reason">補件原因</label><textarea id="d005-supplement-reason" value={supplementReason} disabled={!editable} onChange={(event) => setSupplementReason(event.target.value)} /><small>{[...supplementReason].length}／2000 字元</small></div>
          <PhotoUploadComposer key={`supplement:${activeCase.id}:${activeCase.version}:${execution.version}:${inputEpoch}`} id="supplement" label="補件" purpose="EXCEPTION" context={{ exceptionId: activeCase.id, requestId: activeCase.activeRequest!.id, expectedCaseVersion: activeCase.version }} disabled={!editable || supplementCount >= 5} count={supplementCount} onPrepare={prepareUpload} onDirtyChange={photoChanged} />
          <PhotoChoices title="補件照片" photos={supplementPhotos} selected={supplementSelected} disabled={!editable} onToggle={(id) => toggle(id, supplementSelected, setSupplementSelected)} onFailure={fail} assignmentId={assignmentId} readable={detail.policy.canReadPhotos} />
          <button type="button" disabled={!editable || !supplementReason.trim() || [...supplementReason].length > 2000 || supplementSelected.length === 0} onClick={() => prepare('SUPPLEMENT', { reason: supplementReason, photoIds: supplementSelected, exceptionId: activeCase.id, requestId: activeCase.activeRequest!.id, expectedCaseVersion: activeCase.version })}>準備提交補件</button></>}
      </section>}
    </section>}
    <section className="d005-card" aria-label="司機操作歷史"><h3>不可變操作歷史</h3><ol className="d005-history">{detail.history.map((event) => <li key={event.id}><strong>{actionLabels[event.action]}</strong> · {at(event.occurredAt)}<br /><span className="d005-muted">{phaseLabels[event.fromPhase]} → {phaseLabels[event.toPhase]}；選照 {event.photoIds.length} 張</span></li>)}</ol>{detail.history.length === 0 && <p>尚未提交司機操作。</p>}
      {detail.photos.length > 0 && <><h4>本人歷史照片</h4><ul className="d005-photo-list">{detail.photos.map((photo, index) => <li key={photo.id} className="d005-photo"><div className="d005-photo-info">{purposeLabels[photo.purpose]}照片 {index + 1}<br /><span className="d005-muted">{at(photo.verifiedAt)} · {size(photo.byteSize)}</span></div>{detail.policy.canReadPhotos && <PrivatePhotoPreview assignmentId={assignmentId} photo={photo} onFailure={fail} />}</li>)}</ul></>}
    </section>
  </section>
}

interface ComposerProps { id: string; label: string; purpose: Driver005Purpose; context?: Driver005SupplementContext; count: number; disabled: boolean; onPrepare: (purpose: Driver005Purpose, photo: PreparedDriver005Photo, context?: Driver005SupplementContext) => void; onDirtyChange: (id: string, value: boolean) => void }
function PhotoUploadComposer({ id, label, purpose, context, count, disabled, onPrepare, onDirtyChange }: ComposerProps) {
  const [photo, setPhoto] = useState<PreparedDriver005Photo | null>(null)
  const [preparing, setPreparing] = useState(false)
  const [error, setError] = useState<unknown>(null)
  const controller = useRef<AbortController | null>(null), retained = useRef<PreparedDriver005Photo | null>(null), alive = useRef(true)
  useEffect(() => { alive.current = true; return () => { alive.current = false; controller.current?.abort(); if (retained.current) forgetDriver005Photo(retained.current); retained.current = null; onDirtyChange(id, false) } }, [id, onDirtyChange])
  useEffect(() => { onDirtyChange(id, photo !== null || preparing) }, [id, photo, preparing, onDirtyChange])
  const choose = async (file: File | undefined) => {
    controller.current?.abort(); if (retained.current) forgetDriver005Photo(retained.current); retained.current = null; setPhoto(null); setError(null)
    if (!file) return
    const own = new AbortController(); controller.current = own; setPreparing(true)
    try { const value = await prepareDriver005Photo(file, own.signal); if (!alive.current || own.signal.aborted) { forgetDriver005Photo(value); return }; retained.current = value; setPhoto(value) }
    catch (failure) { if (alive.current && !own.signal.aborted) setError(failure) }
    finally { if (alive.current && !own.signal.aborted) setPreparing(false) }
  }
  return <div className="d005-card" aria-label={`${label}照片上傳`}><div className="d005-stack"><label htmlFor={`d005-photo-${id}`}>選擇{label}照片</label><input id={`d005-photo-${id}`} type="file" accept="image/jpeg,image/png" disabled={disabled || preparing} onChange={(event) => { const file = event.target.files?.[0]; event.target.value = ''; void choose(file) }} /></div>
    <p className="d005-muted">JPEG／PNG；每張最多 5 MiB，寬、高各最多 4096 像素，每階段最多 5 張。原始照片不會由瀏覽器轉檔。</p>
    {count >= 5 && <p role="status">此階段已上傳五張照片，不能再新增；已保留的證據不會被覆寫。</p>}
    {preparing && <p role="status">正在讀取照片內容與計算雜湊…</p>}<ErrorNotice error={error} />
    {photo && <p role="status">已讀取 {photo.mediaType === 'image/jpeg' ? 'JPEG' : 'PNG'} · {photo.width} × {photo.height} · {size(photo.byteSize)}；仍須伺服器驗證。</p>}
    <button type="button" disabled={disabled || preparing || photo === null} onClick={() => { if (photo) onPrepare(purpose, photo, context) }}>準備上傳{label}照片</button>
  </div>
}

interface ChoicesProps { title: string; photos: Driver005Photo[]; selected: string[]; disabled: boolean; onToggle: (id: string) => void; assignmentId: string; readable: boolean; onFailure: (failure: unknown) => void }
function PhotoChoices({ title, photos, selected, disabled, onToggle, assignmentId, readable, onFailure }: ChoicesProps) {
  return <fieldset className="d005-card" disabled={disabled}><legend>明確選取{title}</legend>{photos.length === 0 && <p>尚無可供本次操作選擇的{title}。</p>}<ul className="d005-photo-list">{photos.map((photo, index) => <li className="d005-photo" key={photo.id}><label><input type="checkbox" checked={selected.includes(photo.id)} onChange={() => onToggle(photo.id)} /> {title} {index + 1}</label><div className="d005-photo-info"><span className="d005-muted">{photo.contentType === 'image/jpeg' ? 'JPEG' : 'PNG'} · {photo.width} × {photo.height} · {size(photo.byteSize)}<br />驗證時間 {at(photo.verifiedAt)}</span></div>{readable && <PrivatePhotoPreview assignmentId={assignmentId} photo={photo} onFailure={onFailure} />}</li>)}</ul><p className="d005-muted">已選 {selected.length}／{driver005PhotoLimits.maxPerStage} 張；上傳成功不代表已選入本次進度。</p></fieldset>
}
function PrivatePhotoPreview({ assignmentId, photo, onFailure }: { assignmentId: string; photo: Driver005Photo; onFailure: (failure: unknown) => void }) {
  const [url, setUrl] = useState<string | null>(null), [loading, setLoading] = useState(false)
  const controller = useRef<AbortController | null>(null), retained = useRef<string | null>(null), alive = useRef(true)
  const close = () => { controller.current?.abort(); if (retained.current) URL.revokeObjectURL(retained.current); retained.current = null; setUrl(null); setLoading(false) }
  useEffect(() => { alive.current = true; return () => { alive.current = false; controller.current?.abort(); if (retained.current) URL.revokeObjectURL(retained.current); retained.current = null } }, [])
  const open = async () => {
    controller.current?.abort(); const own = new AbortController(); controller.current = own; setLoading(true)
    try { const blob = await getDriver005Photo(assignmentId, photo, own.signal); if (!alive.current || own.signal.aborted) return; const value = URL.createObjectURL(blob); if (retained.current) URL.revokeObjectURL(retained.current); retained.current = value; setUrl(value) }
    catch (failure) { if (alive.current && !own.signal.aborted) onFailure(failure) }
    finally { if (alive.current && !own.signal.aborted) setLoading(false) }
  }
  return <div>{url ? <><img className="d005-private-photo" src={url} alt={`本人私有${purposeLabels[photo.purpose]}照片`} /><button type="button" onClick={close}>關閉私有照片</button></> : <button type="button" disabled={loading} onClick={() => { void open() }}>{loading ? '驗證照片中…' : '查看私有照片'}</button>}</div>
}
function ExceptionHistory({ cases }: { cases: Driver005Exception[] }) {
  if (cases.length === 0) return <p>目前沒有異常回報。</p>
  return <section aria-label="本人異常歷史"><h4>異常與補件歷史</h4>{cases.map((value, index) => <article className="d005-card" key={value.id}><h4>異常 {index + 1} · {value.status === 'NEEDS_SUPPLEMENT' ? '待補件' : '未解除'}</h4><p className="d005-preserve">{value.reason}</p><p className="d005-muted">回報時間 {at(value.reportedAt)} · 異常版本 {value.version}</p><ol className="d005-history">{value.history.map((event) => <li key={event.id}><strong>{event.action === 'SUPPLEMENT_REQUESTED' ? '收到補件要求' : event.action === 'SUPPLEMENT' ? '提交補件' : '回報異常'}</strong> · {at(event.occurredAt)}<p className="d005-preserve">{event.reason}</p><span className="d005-muted">照片 {event.photoIds.length} 張；補件不代表解除異常。</span></li>)}</ol></article>)}</section>
}
