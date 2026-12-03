import { ApiError, getCsrfHeaders } from './api'
import { driver005PhotoBytes, driver005PhotoLimits, forgetDriver005Photo, hashDriver005Bytes, prepareDriver005Photo } from './driver005Photo'
import type { Driver005MediaType, PreparedDriver005Photo } from './driver005Photo'

/** Engineering-only candidate. Ordinary App and Showcase never import this client. */
export type Driver005Phase = 'WAITING' | 'DEPARTED' | 'IN_PROGRESS' | 'AWAITING_COMPLETION'
export type Driver005Purpose = 'DEPARTURE' | 'ARRIVAL' | 'EXCEPTION'
export type Driver005Action = 'ACK' | 'DEPART' | 'PROGRESS' | 'ARRIVE' | 'SUBMIT' | 'UPLOAD_PHOTO' | 'REPORT_EXCEPTION' | 'SUPPLEMENT'
export interface Driver005Execution { phase: Driver005Phase; version: number; acceptedAt: string | null; departedAt: string | null; submittedAt: string | null; submissionStatus: 'NOT_SUBMITTED' | 'PENDING_ADMIN_CONFIRMATION' }
export interface Driver005Task { assignmentId: string; taskId: string; taskNo: string; taskKind: string | null; pickupName: string | null; deliveryName: string | null; generation: number; execution: Driver005Execution }
export interface Driver005Policy { enabled: boolean; canReadPhotos: boolean; blocker: string | null; maxBytes: number; maxSide: number; maxPhotosPerMilestone: number; allowedContentTypes: Driver005MediaType[] }
export interface Driver005Photo { id: string; assignmentId: string; taskId: string; generation: number; executionVersion: number; purpose: Driver005Purpose; contentType: Driver005MediaType; byteSize: number; width: number; height: number; sha256: string; verifiedAt: string; exceptionId: string | null; requestId: string | null; caseVersion: number | null }
export interface Driver005Event { id: string; action: Driver005Action; fromPhase: Driver005Phase; toPhase: Driver005Phase; fromVersion: number; toVersion: number; occurredAt: string; photoIds: string[]; exceptionId: string | null }
export interface Driver005SupplementRequest { id: string; caseVersion: number; reason: string; requestedAt: string }
export interface Driver005ExceptionEvent { id: string; action: string; fromVersion: number; toVersion: number; reason: string; occurredAt: string; requestId: string | null; photoIds: string[] }
export interface Driver005Exception { id: string; assignmentId: string; generation: number; reportedExecutionVersion: number; reason: string; reportedAt: string; status: 'OPEN' | 'NEEDS_SUPPLEMENT'; version: number; activeRequest: Driver005SupplementRequest | null; history: Driver005ExceptionEvent[] }
export interface Driver005Submission { id: string; submittedAt: string; executionVersion: number; status: 'PENDING_ADMIN_CONFIRMATION' }
export interface Driver005Detail { task: Driver005Task; pickupAddress: string | null; deliveryAddress: string | null; siteContact: { name: string | null; phone: string | null } | null; plannedStartAt: string | null; plannedEndAt: string | null; mainVehiclePlate: string; trailerPlate: string | null; policy: Driver005Policy; photos: Driver005Photo[]; exceptions: Driver005Exception[]; history: Driver005Event[] }
export interface Driver005Result { assignmentId: string; taskId: string; generation: number; execution: Driver005Execution; event: Driver005Event; photo: Driver005Photo | null; exception: Driver005Exception | null; submission: Driver005Submission | null }
export interface Driver005Receipt { data: Driver005Result; timestamp: string; replayed: boolean }
export interface Driver005Scope { readonly __driver005Scope: unique symbol }
export interface Driver005Intent { readonly action: Driver005Action; readonly __driver005Intent: unique symbol }
export interface Driver005Review { action: Driver005Action; taskNo: string; generation: number; executionVersion: number; photoCount: number; reason?: string; purpose?: Driver005Purpose; photoBytes?: number; caseVersion?: number }
export interface Driver005SupplementContext { exceptionId: string; requestId: string; expectedCaseVersion: number }
export type Driver005UploadProgress = { stage: 'SENDING'; loaded: number; total: number | null } | { stage: 'VERIFYING' }

export class Driver005ApiError extends ApiError {
  constructor(status: number, public code: string, message: string, public reason: string | null = null,
    public currentVersion: number | null = null, public uncertain = false) { super(status, message) }
}
const BASE = '/api/v2/tms/driver/tasks'
const PROTOCOL = 'NON_FORMAL_005'
const MAX_JSON = 2 * 1024 * 1024
const phases: Driver005Phase[] = ['WAITING', 'DEPARTED', 'IN_PROGRESS', 'AWAITING_COMPLETION']
const purposes: Driver005Purpose[] = ['DEPARTURE', 'ARRIVAL', 'EXCEPTION']
const actions: Driver005Action[] = ['ACK', 'DEPART', 'PROGRESS', 'ARRIVE', 'SUBMIT', 'UPLOAD_PHOTO', 'REPORT_EXCEPTION', 'SUPPLEMENT']
const suffixes: Record<Driver005Action, string> = { ACK: '/accept', DEPART: '/depart', PROGRESS: '/progress', ARRIVE: '/arrive', SUBMIT: '/completion-submissions', UPLOAD_PHOTO: '/photos', REPORT_EXCEPTION: '/exceptions', SUPPLEMENT: '/exception-supplements' }
function object(v: unknown): v is Record<string, unknown> { return v !== null && typeof v === 'object' && !Array.isArray(v) }
function exact(v: unknown, fields: readonly string[]): v is Record<string, unknown> { return object(v) && Object.keys(v).length === fields.length && fields.every((f) => Object.hasOwn(v, f)) }
function uuid(v: unknown): v is string { return typeof v === 'string' && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(v) }
function number(v: unknown, min = 0, max = Number.MAX_SAFE_INTEGER): v is number { return typeof v === 'number' && Number.isSafeInteger(v) && v >= min && v <= max }
function text(v: unknown, max = 2000, min = 0): v is string { return typeof v === 'string' && [...v].length >= min && [...v].length <= max }
function time(v: unknown): v is string { return typeof v === 'string' && /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?(?:Z|[+-]\d{2}:\d{2})$/.test(v) && Number.isFinite(Date.parse(v)) }
function nullable(v: unknown, test: (value: unknown) => boolean): boolean { return v === null || test(v) }
function member<T extends string>(v: unknown, values: readonly T[]): v is T { return typeof v === 'string' && values.includes(v as T) }
function same(a: string, b: string) { return a.toLowerCase() === b.toLowerCase() }
function ids(v: unknown): v is string[] { return Array.isArray(v) && v.length <= 5 && v.every(uuid) && new Set(v.map((id) => id.toLowerCase())).size === v.length }
function invalid(message: string): never { throw new Driver005ApiError(400, 'CLIENT_VALIDATION_ERROR', message) }
function malformed(status = 0, uncertain = false): never { throw new Driver005ApiError(status, 'INVALID_RESPONSE', '無法確認服務回應；請保留原次操作並重新讀取任務。', null, null, uncertain) }

function parseExecution(v: unknown): Driver005Execution {
  if (!exact(v, ['phase', 'version', 'acceptedAt', 'departedAt', 'submittedAt', 'submissionStatus']) || !member(v.phase, phases) || !number(v.version) ||
    !['acceptedAt', 'departedAt', 'submittedAt'].every((f) => nullable(v[f], time)) || !member(v.submissionStatus, ['NOT_SUBMITTED', 'PENDING_ADMIN_CONFIRMATION'])) malformed()
  const expected = { WAITING: 0, DEPARTED: 1, IN_PROGRESS: 2, AWAITING_COMPLETION: 3 }
  if (v.version !== expected[v.phase] || (v.phase === 'WAITING' ? v.departedAt !== null : v.acceptedAt === null || v.departedAt === null) ||
    (v.submittedAt === null) !== (v.submissionStatus === 'NOT_SUBMITTED') || v.submittedAt !== null && v.phase !== 'AWAITING_COMPLETION') malformed()
  return v as unknown as Driver005Execution
}
export function parseDriver005Task(v: unknown): Driver005Task {
  if (!exact(v, ['assignmentId', 'taskId', 'taskNo', 'taskKind', 'pickupName', 'deliveryName', 'generation', 'execution']) ||
    !uuid(v.assignmentId) || !uuid(v.taskId) || !text(v.taskNo, 100, 1) || !number(v.generation, 1) ||
    !['taskKind', 'pickupName', 'deliveryName'].every((f) => nullable(v[f], (x) => text(x, 200)))) malformed()
  return { ...v, execution: parseExecution(v.execution) } as unknown as Driver005Task
}
export function parseDriver005Photo(v: unknown): Driver005Photo {
  if (!exact(v, ['id', 'assignmentId', 'taskId', 'generation', 'executionVersion', 'purpose', 'contentType', 'byteSize', 'width', 'height', 'sha256', 'verifiedAt', 'exceptionId', 'requestId', 'caseVersion']) ||
    !uuid(v.id) || !uuid(v.assignmentId) || !uuid(v.taskId) || !number(v.generation, 1) || !number(v.executionVersion, 0, 3) || !member(v.purpose, purposes) ||
    !member(v.contentType, ['image/jpeg', 'image/png']) || !number(v.byteSize, 1, driver005PhotoLimits.maxBytes) || !number(v.width, 1, 4096) || !number(v.height, 1, 4096) ||
    typeof v.sha256 !== 'string' || !/^[0-9a-f]{64}$/.test(v.sha256) || !time(v.verifiedAt) || !nullable(v.exceptionId, uuid) || !nullable(v.requestId, uuid) || !nullable(v.caseVersion, number)) malformed()
  if ((v.exceptionId === null) !== (v.requestId === null) || (v.exceptionId === null) !== (v.caseVersion === null) ||
    v.purpose !== 'EXCEPTION' && v.exceptionId !== null || v.purpose === 'DEPARTURE' && v.executionVersion !== 0 || v.purpose === 'ARRIVAL' && v.executionVersion !== 2) malformed()
  return v as unknown as Driver005Photo
}
function parseEvent(v: unknown): Driver005Event {
  if (!exact(v, ['id', 'action', 'fromPhase', 'toPhase', 'fromVersion', 'toVersion', 'occurredAt', 'photoIds', 'exceptionId']) || !uuid(v.id) ||
    !member(v.action, actions) || !member(v.fromPhase, phases) || !member(v.toPhase, phases) || !number(v.fromVersion, 0, 3) || !number(v.toVersion, 0, 3) || !time(v.occurredAt) || !ids(v.photoIds) || !nullable(v.exceptionId, uuid)) malformed()
  return v as unknown as Driver005Event
}
function parseExceptionEvent(v: unknown): Driver005ExceptionEvent {
  if (!exact(v, ['id', 'action', 'fromVersion', 'toVersion', 'reason', 'occurredAt', 'requestId', 'photoIds']) || !uuid(v.id) || !text(v.action, 64, 1) ||
    !number(v.fromVersion) || !number(v.toVersion) || !text(v.reason) || !time(v.occurredAt) || !nullable(v.requestId, uuid) || !ids(v.photoIds)) malformed()
  return v as unknown as Driver005ExceptionEvent
}
function parseException(v: unknown): Driver005Exception {
  if (!exact(v, ['id', 'assignmentId', 'generation', 'reportedExecutionVersion', 'reason', 'reportedAt', 'status', 'version', 'activeRequest', 'history']) || !uuid(v.id) ||
    !uuid(v.assignmentId) || !number(v.generation, 1) || !number(v.reportedExecutionVersion, 0, 3) || !text(v.reason, 2000, 1) || !time(v.reportedAt) ||
    !member(v.status, ['OPEN', 'NEEDS_SUPPLEMENT']) || !number(v.version) || !Array.isArray(v.history)) malformed()
  if (v.activeRequest !== null && (!exact(v.activeRequest, ['id', 'caseVersion', 'reason', 'requestedAt']) || !uuid(v.activeRequest.id) || !number(v.activeRequest.caseVersion) || !text(v.activeRequest.reason, 2000, 1) || !time(v.activeRequest.requestedAt))) malformed()
  if ((v.status === 'NEEDS_SUPPLEMENT') !== (v.activeRequest !== null) || v.activeRequest !== null && (v.activeRequest as Record<string, unknown>).caseVersion !== v.version) malformed()
  return { ...v, history: v.history.map(parseExceptionEvent) } as unknown as Driver005Exception
}
function parseSubmission(v: unknown): Driver005Submission {
  if (!exact(v, ['id', 'submittedAt', 'executionVersion', 'status']) || !uuid(v.id) || !time(v.submittedAt) || v.executionVersion !== 3 || v.status !== 'PENDING_ADMIN_CONFIRMATION') malformed()
  return v as unknown as Driver005Submission
}
function parsePolicy(v: unknown): Driver005Policy {
  if (!exact(v, ['enabled', 'canReadPhotos', 'blocker', 'maxBytes', 'maxSide', 'maxPhotosPerMilestone', 'allowedContentTypes']) || typeof v.enabled !== 'boolean' || typeof v.canReadPhotos !== 'boolean' ||
    !nullable(v.blocker, (x) => text(x, 100, 1)) || v.maxBytes !== driver005PhotoLimits.maxBytes || v.maxSide !== 4096 || v.maxPhotosPerMilestone !== 5 || !Array.isArray(v.allowedContentTypes) ||
    v.allowedContentTypes.length !== 2 || new Set(v.allowedContentTypes).size !== 2 || !v.allowedContentTypes.every((x) => member(x, ['image/jpeg', 'image/png']))) malformed()
  return v as unknown as Driver005Policy
}
export function parseDriver005Detail(v: unknown): Driver005Detail {
  if (!exact(v, ['task', 'pickupAddress', 'deliveryAddress', 'siteContact', 'plannedStartAt', 'plannedEndAt', 'mainVehiclePlate', 'trailerPlate', 'policy', 'photos', 'exceptions', 'history']) ||
    !['pickupAddress', 'deliveryAddress'].every((f) => nullable(v[f], (x) => text(x, 1000))) || !['plannedStartAt', 'plannedEndAt'].every((f) => nullable(v[f], (x) => typeof x === 'string')) ||
    !text(v.mainVehiclePlate, 100, 1) || !nullable(v.trailerPlate, (x) => text(x, 100)) || !Array.isArray(v.photos) || !Array.isArray(v.exceptions) || !Array.isArray(v.history)) malformed()
  if (v.siteContact !== null && (!exact(v.siteContact, ['name', 'phone']) || !['name', 'phone'].every((f) => nullable((v.siteContact as Record<string, unknown>)[f], (x) => text(x, 200))))) malformed()
  const task = parseDriver005Task(v.task), photos = v.photos.map(parseDriver005Photo), exceptions = v.exceptions.map(parseException), history = v.history.map(parseEvent)
  if (new Set(photos.map((p) => p.id.toLowerCase())).size !== photos.length || new Set(exceptions.map((p) => p.id.toLowerCase())).size !== exceptions.length || new Set(history.map((p) => p.id.toLowerCase())).size !== history.length ||
    photos.some((p) => !same(p.assignmentId, task.assignmentId) || !same(p.taskId, task.taskId) || p.generation !== task.generation || p.executionVersion > task.execution.version) ||
    exceptions.some((p) => !same(p.assignmentId, task.assignmentId) || p.generation !== task.generation || p.reportedExecutionVersion > task.execution.version)) malformed()
  return { ...v, task, photos, exceptions, history, policy: parsePolicy(v.policy) } as unknown as Driver005Detail
}
export function parseDriver005Result(v: unknown): Driver005Result {
  if (!exact(v, ['assignmentId', 'taskId', 'generation', 'execution', 'event', 'photo', 'exception', 'submission']) || !uuid(v.assignmentId) || !uuid(v.taskId) || !number(v.generation, 1)) malformed()
  const value = { ...v, execution: parseExecution(v.execution), event: parseEvent(v.event), photo: v.photo === null ? null : parseDriver005Photo(v.photo), exception: v.exception === null ? null : parseException(v.exception), submission: v.submission === null ? null : parseSubmission(v.submission) } as unknown as Driver005Result
  if (value.photo && (!same(value.photo.assignmentId, value.assignmentId) || !same(value.photo.taskId, value.taskId) || value.photo.generation !== value.generation) ||
    value.exception && (!same(value.exception.assignmentId, value.assignmentId) || value.exception.generation !== value.generation) ||
    value.submission && (value.execution.submissionStatus !== value.submission.status || value.execution.submittedAt !== value.submission.submittedAt || value.execution.phase !== 'AWAITING_COMPLETION')) malformed()
  return value
}

type ScopeState = { retired: boolean; paused: boolean; intents: Set<Driver005Intent>; controllers: Set<AbortController> }
type IntentState = { scope: Driver005Scope; task: Driver005Task; key: string; path: string; inflight: boolean; json?: string; body?: Record<string, unknown>; photo?: Uint8Array<ArrayBuffer>; photoType?: Driver005MediaType; photoHash?: string; review: Driver005Review }
const scopes = new WeakMap<Driver005Scope, ScopeState>()
const intents = new WeakMap<Driver005Intent, IntentState>()
export function createDriver005Scope(): Driver005Scope { const scope = Object.freeze({}) as Driver005Scope; scopes.set(scope, { retired: false, paused: false, intents: new Set(), controllers: new Set() }); return scope }
export function pauseDriver005Scope(scope: Driver005Scope) { const state = scopes.get(scope); if (!state) return; state.paused = true; for (const controller of state.controllers) controller.abort() }
export function resumeDriver005Scope(scope: Driver005Scope) { const state = scopes.get(scope); if (state && !state.retired) state.paused = false }
export function retireDriver005Intent(intent: Driver005Intent) { const state = intents.get(intent); if (state) { scopes.get(state.scope)?.intents.delete(intent); intents.delete(intent) } }
export function retireDriver005Scope(scope: Driver005Scope) { const state = scopes.get(scope); if (!state) return; state.retired = true; state.paused = true; for (const controller of state.controllers) controller.abort(); for (const intent of state.intents) intents.delete(intent); state.intents.clear() }
function ready(scope: Driver005Scope) { const state = scopes.get(scope); if (!state || state.retired || state.paused) throw new Driver005ApiError(0, 'INTENT_UNAVAILABLE', '原次操作目前不可傳送，請重新確認登入與任務。'); return state }
function intentState(intent: Driver005Intent) { const state = intents.get(intent); if (!state) throw new Driver005ApiError(0, 'INTENT_RETIRED', '原次操作已清除，請重新讀取任務。'); ready(state.scope); return state }
function freeze<T>(v: T): T { if (v && typeof v === 'object') { Object.values(v).forEach(freeze); Object.freeze(v) }; return v }
function register(scope: Driver005Scope, task: Driver005Task, action: Driver005Action, state: Omit<IntentState, 'scope' | 'task' | 'key' | 'inflight'>): Driver005Intent {
  const container = ready(scope), intent = Object.freeze({ action }) as Driver005Intent
  const baseline = freeze(structuredClone(parseDriver005Task(task)))
  intents.set(intent, { ...state, scope, task: baseline, key: crypto.randomUUID(), inflight: false }); container.intents.add(intent)
  return intent
}
function canonicalIds(value: unknown) { if (!ids(value)) invalid('請選擇不重複、最多五張的本人照片。'); return value.map((id) => id.toLowerCase()).sort() }
export function prepareDriver005Command(scope: Driver005Scope, action: Exclude<Driver005Action, 'UPLOAD_PHOTO'>, task: Driver005Task, input: unknown = {}): Driver005Intent {
  ready(scope); const base = parseDriver005Task(task), phase = base.execution.phase
  const fields: Record<Exclude<Driver005Action, 'UPLOAD_PHOTO'>, string[]> = { ACK: [], DEPART: ['photoIds'], PROGRESS: [], ARRIVE: ['photoIds'], SUBMIT: [], REPORT_EXCEPTION: ['photoIds', 'reason'], SUPPLEMENT: ['photoIds', 'reason', 'exceptionId', 'requestId', 'expectedCaseVersion'] }
  if (!exact(input, fields[action])) invalid('請完整確認這次操作的欄位。')
  if (action === 'ACK' && (phase !== 'WAITING' || base.execution.acceptedAt !== null) || action !== 'ACK' && base.execution.acceptedAt === null ||
    action === 'DEPART' && phase !== 'WAITING' || action === 'PROGRESS' && phase !== 'DEPARTED' || action === 'ARRIVE' && phase !== 'IN_PROGRESS' ||
    action === 'SUBMIT' && (phase !== 'AWAITING_COMPLETION' || base.execution.submissionStatus !== 'NOT_SUBMITTED')) invalid('目前任務階段不能準備這次操作。')
  const body: Record<string, unknown> = { expectedGeneration: base.generation, expectedExecutionVersion: base.execution.version }
  if (Object.hasOwn(input, 'photoIds')) body.photoIds = canonicalIds(input.photoIds)
  if ((action === 'DEPART' || action === 'ARRIVE') && (body.photoIds as string[]).length < 1) invalid('出發及抵達各須明確選擇至少一張已驗證照片。')
  if (action === 'SUPPLEMENT' && (body.photoIds as string[]).length < 1) invalid('補件須明確選擇至少一張符合目前要求的已驗證照片。')
  if (Object.hasOwn(input, 'reason')) { if (!text(input.reason, 2000, 1) || !input.reason.trim()) invalid('請填寫 1–2000 字元的異常或補件原因。'); body.reason = input.reason }
  if (action === 'SUPPLEMENT') { if (!uuid(input.exceptionId) || !uuid(input.requestId) || !number(input.expectedCaseVersion)) invalid('請先讀取目前的補件要求。'); Object.assign(body, { exceptionId: input.exceptionId.toLowerCase(), requestId: input.requestId.toLowerCase(), expectedCaseVersion: input.expectedCaseVersion }) }
  const review: Driver005Review = { action, taskNo: base.taskNo, generation: base.generation, executionVersion: base.execution.version, photoCount: Array.isArray(body.photoIds) ? body.photoIds.length : 0, ...(typeof body.reason === 'string' ? { reason: body.reason } : {}), ...(typeof body.expectedCaseVersion === 'number' ? { caseVersion: body.expectedCaseVersion } : {}) }
  freeze(body); freeze(review)
  return register(scope, base, action, { path: `${BASE}/${base.assignmentId.toLowerCase()}${suffixes[action]}`, json: JSON.stringify(body), body, review })
}
export function prepareDriver005Upload(scope: Driver005Scope, task: Driver005Task, purpose: Driver005Purpose, photo: PreparedDriver005Photo, supplement?: Driver005SupplementContext): Driver005Intent {
  ready(scope); const base = parseDriver005Task(task)
  if (!member(purpose, purposes) || base.execution.acceptedAt === null || purpose === 'DEPARTURE' && base.execution.phase !== 'WAITING' || purpose === 'ARRIVAL' && base.execution.phase !== 'IN_PROGRESS') invalid('目前階段不能上傳這個用途的照片。')
  if (supplement && (purpose !== 'EXCEPTION' || !uuid(supplement.exceptionId) || !uuid(supplement.requestId) || !number(supplement.expectedCaseVersion))) invalid('補件照片需綁定目前異常版本與要求。')
  const bytes = driver005PhotoBytes(photo), query = new URLSearchParams({ expectedGeneration: String(base.generation), expectedExecutionVersion: String(base.execution.version), purpose })
  if (supplement) { query.set('exceptionId', supplement.exceptionId.toLowerCase()); query.set('requestId', supplement.requestId.toLowerCase()); query.set('expectedCaseVersion', String(supplement.expectedCaseVersion)) }
  const review = freeze({ action: 'UPLOAD_PHOTO' as const, taskNo: base.taskNo, generation: base.generation, executionVersion: base.execution.version, photoCount: 1, purpose, photoBytes: photo.byteSize, ...(supplement ? { caseVersion: supplement.expectedCaseVersion } : {}) })
  return register(scope, base, 'UPLOAD_PHOTO', { path: `${BASE}/${base.assignmentId.toLowerCase()}/photos?${query}`, photo: bytes, photoType: photo.mediaType, photoHash: photo.sha256, review })
}
export function driver005Review(intent: Driver005Intent): Driver005Review { const value = intents.get(intent); if (!value) throw new Driver005ApiError(0, 'INTENT_RETIRED', '原次操作已清除。'); return value.review }

const friendly: Record<string, string> = { POLICY_NOT_CONFIRMED: '目前尚無已核准的適用政策。', FORBIDDEN: '無法確認目前存取權限。', CSRF_INVALID: '安全驗證已失效，請重新確認登入。', VERSION_CONFLICT: '任務版本已更新，請讀取並明確採用最新狀態。', GENERATION_CONFLICT: '派工版本已變更，請重新讀取本人任務。', INVALID_STATE: '目前階段不能執行這次操作。', EVIDENCE_REQUIRED: '請明確選擇這個階段所需的照片。', UNRESOLVED_EXCEPTIONS: '仍有未解除異常，暫時不能提交完成。', IDEMPOTENCY_IN_PROGRESS: '原次操作仍可能在處理，請稍後明確重試。', IDEMPOTENCY_KEY_REUSED: '原次重送內容不一致，請先確認伺服器結果。', PHOTO_LIMIT: '這個階段已達照片數量上限。', VALIDATION_ERROR: '請檢查本次欄位與照片限制。' }
function parseEnvelope(value: unknown, status: number, protocol: string | null, writing: boolean): { data: unknown; timestamp: string } {
  if ((status === 401 || status === 403) && exact(value, ['code', 'message', 'data', 'timestamp']) && value.code === (status === 401 ? 'E0401' : 'E0403') && value.data === null && text(value.message, 1000) && time(value.timestamp)) {
    throw new Driver005ApiError(status, String(value.code), status === 401 ? '登入狀態已失效，請重新登入。' : '權限或安全驗證已失效，私有資料將清除。')
  }
  if (protocol !== PROTOCOL || !exact(value, ['protocol', 'code', 'message', 'timestamp', 'data']) || value.protocol !== PROTOCOL || !text(value.code, 100, 1) || !text(value.message, 1000) || !time(value.timestamp)) malformed(status, writing)
  if (status === 200 && value.code === '0000') return { data: value.data, timestamp: value.timestamp }
  if (status < 400 || status > 599 || !object(value.data) || !['reason', 'currentVersion'].every((k) => k === 'reason' || !Object.hasOwn(value.data as object, k) || number((value.data as Record<string, unknown>)[k])) ||
    Object.keys(value.data).some((k) => !['reason', 'currentVersion'].includes(k)) || typeof value.data.reason !== 'string' || !/^[A-Z][A-Z0-9_]{0,63}$/.test(value.data.reason) || value.code !== `HARNESS_005_${value.data.reason}`) malformed(status, writing)
  const reason = value.data.reason
  throw new Driver005ApiError(status, String(value.code), status === 401 ? '登入狀態已失效，請重新登入。' : status === 403 ? '無法確認存取權限，私有資料將清除。' : status >= 500 ? '伺服器結果尚未確認，請保留原次操作。' : friendly[reason] ?? '操作未完成，請重新讀取任務並確認狀態。', reason,
    typeof value.data.currentVersion === 'number' ? value.data.currentVersion : null, writing && (status >= 500 || reason === 'IDEMPOTENCY_IN_PROGRESS'))
}
async function readJson(response: Response): Promise<unknown> {
  if (!response.body) { const text = await response.text(); if (new TextEncoder().encode(text).length > MAX_JSON) malformed(response.status); return JSON.parse(text) as unknown }
  const reader = response.body.getReader(), chunks: Uint8Array[] = []; let length = 0
  try { for (;;) { const part = await reader.read(); if (part.done) break; length += part.value.length; if (length > MAX_JSON) { await reader.cancel(); malformed(response.status) }; chunks.push(part.value) } }
  finally { reader.releaseLock() }
  const bytes = new Uint8Array(length); let offset = 0; for (const chunk of chunks) { bytes.set(chunk, offset); offset += chunk.length }
  return JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(bytes)) as unknown
}
async function get<T>(path: string, parse: (v: unknown) => T, signal?: AbortSignal): Promise<T> {
  const controller = new AbortController(), abort = () => controller.abort()
  signal?.addEventListener('abort', abort, { once: true }); if (signal?.aborted) controller.abort()
  const timer = window.setTimeout(abort, 15_000)
  try {
    const response = await fetch(path, { method: 'GET', credentials: 'same-origin', cache: 'no-store', redirect: 'error', headers: { Accept: 'application/json' }, signal: controller.signal })
    if (response.status === 401 || response.status === 403) throw new Driver005ApiError(response.status, response.status === 401 ? 'E0401' : 'E0403', '登入或存取狀態已失效，私有資料將清除。')
    const envelope = parseEnvelope(await readJson(response), response.status, response.headers.get('X-Engineering-Protocol'), false)
    if (controller.signal.aborted) throw new Driver005ApiError(0, 'REQUEST_ABORTED', '查詢已中止。')
    return parse(envelope.data)
  } catch (error) { if (error instanceof Driver005ApiError) throw error; throw new Driver005ApiError(0, 'READ_FAILED', '無法讀取目前任務，請重新整理。') }
  finally { window.clearTimeout(timer); signal?.removeEventListener('abort', abort) }
}
export function listDriver005Tasks(signal?: AbortSignal): Promise<Driver005Task[]> { return get(BASE, (v) => { if (!Array.isArray(v)) malformed(); const tasks = v.map(parseDriver005Task); if (new Set(tasks.map((t) => t.assignmentId.toLowerCase())).size !== tasks.length) malformed(); return tasks }, signal) }
export function getDriver005Task(assignmentId: string, signal?: AbortSignal): Promise<Driver005Detail> { if (!uuid(assignmentId)) invalid('請選擇有效任務。'); return get(`${BASE}/${assignmentId.toLowerCase()}`, (v) => { const detail = parseDriver005Detail(v); if (!same(detail.task.assignmentId, assignmentId)) malformed(); return detail }, signal) }

function checkReceipt(intent: Driver005Intent, state: IntentState, envelope: { data: unknown; timestamp: string }, replayHeader: string | null): Driver005Receipt {
  if (replayHeader !== 'true' && replayHeader !== 'false') malformed(200, true)
  let result: Driver005Result
  try { result = parseDriver005Result(envelope.data) } catch { malformed(200, true) }
  if (!same(result.assignmentId, state.task.assignmentId) || !same(result.taskId, state.task.taskId) || result.generation !== state.task.generation || !result.event || result.event.action !== intent.action) malformed(200, true)
  if ((intent.action === 'UPLOAD_PHOTO') !== (result.photo !== null) || (intent.action === 'REPORT_EXCEPTION' || intent.action === 'SUPPLEMENT') !== (result.exception !== null) || (intent.action === 'SUBMIT') !== (result.submission !== null)) malformed(200, true)
  const movement = intent.action === 'DEPART' || intent.action === 'PROGRESS' || intent.action === 'ARRIVE'
  const expectedPhase = intent.action === 'DEPART' ? 'DEPARTED' : intent.action === 'PROGRESS' ? 'IN_PROGRESS' : intent.action === 'ARRIVE' ? 'AWAITING_COMPLETION' : state.task.execution.phase
  if (result.execution.phase !== expectedPhase || result.execution.version !== state.task.execution.version + (movement ? 1 : 0) || result.event.fromPhase !== state.task.execution.phase || result.event.fromVersion !== state.task.execution.version ||
    result.event.toPhase !== result.execution.phase || result.event.toVersion !== result.execution.version || intent.action === 'ACK' && result.execution.acceptedAt === null) malformed(200, true)
  const selected = intent.action === 'UPLOAD_PHOTO' ? [result.photo!.id] : Array.isArray(state.body?.photoIds) ? state.body.photoIds as string[] : []
  if (result.event.photoIds.map((id) => id.toLowerCase()).join() !== selected.map((id) => id.toLowerCase()).join()) malformed(200, true)
  if (result.photo && (result.photo.sha256 !== state.photoHash || result.photo.byteSize !== state.photo?.length || result.photo.purpose !== state.review.purpose || result.photo.executionVersion !== state.task.execution.version)) malformed(200, true)
  if (result.photo) {
    const query = new URLSearchParams(state.path.split('?')[1])
    if (result.photo.exceptionId !== query.get('exceptionId') || result.photo.requestId !== query.get('requestId') || result.photo.caseVersion !== (query.has('expectedCaseVersion') ? Number(query.get('expectedCaseVersion')) : null)) malformed(200, true)
  }
  const exception = result.exception?.id ?? result.photo?.exceptionId ?? null
  if ((exception === null) !== (result.event.exceptionId === null) || exception !== null && !same(exception, result.event.exceptionId!)) malformed(200, true)
  if (intent.action === 'SUPPLEMENT' && (!same(result.exception!.id, String(state.body!.exceptionId)) || result.exception!.version !== Number(state.body!.expectedCaseVersion) + 1 || result.exception!.status !== 'OPEN')) malformed(200, true)
  if (result.event.occurredAt !== envelope.timestamp) malformed(200, true)
  return { data: result, timestamp: envelope.timestamp, replayed: replayHeader === 'true' }
}

export async function sendDriver005Intent(intent: Driver005Intent, signal?: AbortSignal, progress?: (value: Driver005UploadProgress) => void): Promise<Driver005Receipt> {
  const state = intentState(intent), scope = ready(state.scope), controller = new AbortController()
  if (state.inflight) throw new Driver005ApiError(0, 'ALREADY_SENDING', '原次操作仍在傳送，請等待結果。')
  state.inflight = true
  const abort = () => controller.abort(); signal?.addEventListener('abort', abort, { once: true }); if (signal?.aborted) controller.abort()
  scope.controllers.add(controller); let sent = false
  const timeout = window.setTimeout(abort, state.photo ? 45_000 : 15_000)
  try {
    if (controller.signal.aborted) throw new Driver005ApiError(0, 'REQUEST_ABORTED', '操作尚未傳送。')
    if (state.photo && await hashDriver005Bytes(state.photo) !== state.photoHash) invalid('原照片內容已無法確認，請重新選取。')
    intentState(intent)
    const csrf = await getCsrfHeaders(controller.signal)
    intentState(intent)
    if (controller.signal.aborted) throw new Driver005ApiError(0, 'REQUEST_ABORTED', '操作尚未傳送。')
    if (state.photo) {
      return await new Promise<Driver005Receipt>((resolve, reject) => {
        const xhr = new XMLHttpRequest()
        const stop = () => xhr.abort()
        const finish = () => { controller.signal.removeEventListener('abort', stop); xhr.onload = null; xhr.onerror = null; xhr.onabort = null; xhr.ontimeout = null; xhr.upload.onprogress = null; xhr.upload.onload = null }
        const unknown = () => { finish(); reject(new Driver005ApiError(0, 'NETWORK_ERROR', '上傳結果尚未確認，請保留原照片與原次操作。', null, null, sent)) }
        controller.signal.addEventListener('abort', stop, { once: true })
        xhr.open('POST', state.path); xhr.withCredentials = true; xhr.responseType = 'text'
        xhr.setRequestHeader('Accept', 'application/json'); xhr.setRequestHeader('Content-Type', state.photoType!); xhr.setRequestHeader('Idempotency-Key', state.key)
        for (const [key, value] of Object.entries(csrf)) xhr.setRequestHeader(key, value)
        xhr.upload.onprogress = (event) => { if (!controller.signal.aborted) progress?.({ stage: 'SENDING', loaded: event.loaded, total: event.lengthComputable && event.total > 0 ? event.total : null }) }
        xhr.upload.onload = () => { if (!controller.signal.aborted) progress?.({ stage: 'VERIFYING' }) }
        xhr.onerror = unknown; xhr.onabort = unknown; xhr.ontimeout = unknown
        xhr.onload = () => {
          try {
            intentState(intent); if (controller.signal.aborted) throw new Driver005ApiError(0, 'REQUEST_ABORTED', '上傳結果尚未確認。', null, null, sent)
            if (xhr.status === 401 || xhr.status === 403) throw new Driver005ApiError(xhr.status, xhr.status === 401 ? 'E0401' : 'E0403', '登入或存取狀態已失效，私有資料將清除。')
            if (new TextEncoder().encode(xhr.responseText).length > MAX_JSON) malformed(xhr.status, true)
            const value = parseEnvelope(JSON.parse(xhr.responseText) as unknown, xhr.status, xhr.getResponseHeader('X-Engineering-Protocol'), true)
            const receipt = checkReceipt(intent, state, value, xhr.getResponseHeader('Idempotency-Replayed')); finish(); resolve(receipt)
          } catch (error) { finish(); reject(error instanceof Driver005ApiError ? error : new Driver005ApiError(xhr.status, 'INVALID_RESPONSE', '上傳結果無法確認，請保留原次操作。', null, null, true)) }
        }
        if (controller.signal.aborted) { finish(); reject(new Driver005ApiError(0, 'REQUEST_ABORTED', '操作尚未傳送。')); return }
        sent = true; progress?.({ stage: 'SENDING', loaded: 0, total: null }); xhr.send(new Blob([state.photo!], { type: state.photoType }))
      })
    }
    sent = true
    const response = await fetch(state.path, { method: 'POST', credentials: 'same-origin', cache: 'no-store', redirect: 'error', signal: controller.signal,
      headers: { Accept: 'application/json', 'Content-Type': 'application/json', ...csrf, 'Idempotency-Key': state.key }, body: state.json })
    if (response.status === 401 || response.status === 403) throw new Driver005ApiError(response.status, response.status === 401 ? 'E0401' : 'E0403', '登入或存取狀態已失效，私有資料將清除。')
    const value = parseEnvelope(await readJson(response), response.status, response.headers.get('X-Engineering-Protocol'), true)
    intentState(intent); if (controller.signal.aborted) throw new Driver005ApiError(0, 'REQUEST_ABORTED', '操作結果尚未確認。', null, null, sent)
    return checkReceipt(intent, state, value, response.headers.get('Idempotency-Replayed'))
  } catch (error) {
    // A403 is returned immediately so the workspace can erase private data.
    // Its explicit session recheck refreshes CSRF by GET; this client never replays.
    if (error instanceof Driver005ApiError) {
      if (sent && ['INTENT_UNAVAILABLE', 'INTENT_RETIRED', 'REQUEST_ABORTED'].includes(error.code)) throw new Driver005ApiError(error.status, error.code, '原次操作結果尚未確認。', error.reason, error.currentVersion, true)
      throw error
    }
    if (error instanceof ApiError && (error.status === 401 || error.status === 403)) throw new Driver005ApiError(error.status, error.status === 401 ? 'E0401' : 'E0403', '登入或存取狀態已失效。')
    throw new Driver005ApiError(0, sent ? 'NETWORK_ERROR' : 'NOT_SENT', sent ? '伺服器結果尚未確認，請保留原次操作。' : '操作尚未傳送，請確認連線後重試。', null, null, sent)
  } finally { state.inflight = false; window.clearTimeout(timeout); signal?.removeEventListener('abort', abort); scope.controllers.delete(controller) }
}

export async function getDriver005Photo(assignmentId: string, metadata: Driver005Photo, signal?: AbortSignal): Promise<Blob> {
  if (!uuid(assignmentId) || !same(assignmentId, metadata.assignmentId)) invalid('照片不屬於目前任務。')
  const photo = parseDriver005Photo(metadata)
  const controller = new AbortController(), abort = () => controller.abort()
  signal?.addEventListener('abort', abort, { once: true }); if (signal?.aborted) controller.abort()
  const timer = window.setTimeout(abort, 20_000)
  try {
    const response = await fetch(`${BASE}/${assignmentId.toLowerCase()}/photos/${photo.id.toLowerCase()}/content`, { method: 'GET', credentials: 'same-origin', cache: 'no-store', redirect: 'error', headers: { Accept: photo.contentType }, signal: controller.signal })
    if (response.status === 401 || response.status === 403) throw new Driver005ApiError(response.status, response.status === 401 ? 'E0401' : 'E0403', '登入或存取狀態已失效，私有資料將清除。')
    if (response.status !== 200) { parseEnvelope(await readJson(response), response.status, response.headers.get('X-Engineering-Protocol'), false); malformed(response.status) }
    const cache = response.headers.get('Cache-Control')?.toLowerCase().split(',').map((v) => v.trim()) ?? []
    if (response.headers.get('Content-Type')?.toLowerCase() !== photo.contentType || !cache.includes('private') || !cache.includes('no-store') ||
      response.headers.get('X-Content-Type-Options')?.toLowerCase() !== 'nosniff' || response.headers.has('Location') || response.headers.has('Content-Location') ||
      response.headers.has('Content-Length') && response.headers.get('Content-Length') !== String(photo.byteSize)) malformed(response.status)
    const reader = response.body?.getReader(), chunks: Uint8Array[] = []; let length = 0
    if (reader) {
      try { for (;;) { const part = await reader.read(); if (part.done) break; length += part.value.length; if (length > photo.byteSize || length > driver005PhotoLimits.maxBytes) { await reader.cancel(); malformed(response.status) }; chunks.push(part.value) } }
      finally { reader.releaseLock() }
    } else { const bytes = new Uint8Array(await response.arrayBuffer()); length = bytes.length; chunks.push(bytes) }
    if (controller.signal.aborted) throw new Driver005ApiError(0, 'REQUEST_ABORTED', '照片讀取已中止。')
    if (length !== photo.byteSize) malformed(response.status)
    const bytes = new Uint8Array(length); let offset = 0; for (const chunk of chunks) { bytes.set(chunk, offset); offset += chunk.length }
    const blob = new Blob([bytes], { type: photo.contentType }), verified = await prepareDriver005Photo(blob, controller.signal)
    try { if (verified.sha256 !== photo.sha256 || verified.width !== photo.width || verified.height !== photo.height) malformed(response.status) }
    finally { forgetDriver005Photo(verified) }
    return blob
  } catch (error) { if (error instanceof Driver005ApiError) throw error; if (error instanceof ApiError) throw new Driver005ApiError(error.status, 'INVALID_PHOTO', '照片完整性無法確認，請重新讀取。'); throw new Driver005ApiError(0, 'READ_FAILED', '私有照片暫時無法讀取。') }
  finally { window.clearTimeout(timer); signal?.removeEventListener('abort', abort) }
}
