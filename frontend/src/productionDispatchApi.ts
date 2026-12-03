import { ApiError, getCsrfHeaders, refreshCsrf } from './api'

/** Draft-success transport only. No ordinary application route imports this module. */
export interface ProductionCandidate {
  driverId: string; mainVehicleId: string; trailerId: string | null
  driverVersion: number; mainVersion: number; trailerVersion: number | null
  rank: number; reasons: string[]
}
export interface ProductionRecommendations {
  generation: number; policyVersion: string; evaluatedAt: string; truncated: boolean
  candidates: ProductionCandidate[]
}
export interface ProductionApproval { approvalId: string; taskId: string; generation: number; policyVersion: string; expiresAt: string }
export interface ProductionDispatchResult { assignmentId: string; taskId: string; generation: number; status: 'ASSIGNED' | 'REVOKED'; policyVersion: string }
export interface ProductionSelection { expectedGeneration: number; driverId: string; mainVehicleId: string; trailerId: string | null; policyVersion: string }
export interface ProductionIssue extends ProductionSelection { ruleCodes: readonly string[]; reason: string }
export interface ProductionConfirm extends ProductionSelection { approvalId: string | null }
export interface ProductionReassign extends ProductionConfirm { reason: string }
export interface ProductionRevoke { expectedGeneration: number; reason: string }
export type ProductionAction = 'issue' | 'assign' | 'reassign' | 'revoke'
export type ProductionBody = ProductionIssue | ProductionConfirm | ProductionReassign | ProductionRevoke
export interface ProductionIntent {
  readonly action: ProductionAction; readonly taskId: string; readonly assignmentId: string | null
  readonly path: string; readonly key: string; readonly json: string; readonly body: Readonly<ProductionBody>
}
export interface ProductionReceipt<T> { data: T; replayed: boolean | null }
export class ProductionDispatchApiError extends ApiError {
  constructor(status: number, public code: string, message: string,
    public reason: string | null = null, public actualGeneration: number | null = null,
    fields: Record<string, string> = {}, public uncertain = false) { super(status, message, fields) }
}
const MAX = 9_007_199_254_740_991
function object(value: unknown): value is Record<string, unknown> { return value !== null && typeof value === 'object' && !Array.isArray(value) }
function exact(value: unknown, fields: string[]): value is Record<string, unknown> { return object(value) && Object.keys(value).length === fields.length && fields.every((field) => Object.hasOwn(value, field)) }
export function productionUuid(value: unknown): value is string { return typeof value === 'string' && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(value) }
function integer(value: unknown, minimum = 0, maximum = MAX): value is number { return typeof value === 'number' && Number.isSafeInteger(value) && value >= minimum && value <= maximum }
function policy(value: unknown): value is string { return typeof value === 'string' && /^[A-Za-z0-9._-]{1,64}$/.test(value) }
function time(value: unknown): value is string { return typeof value === 'string' && /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?(?:Z|[+-]\d{2}:\d{2})$/.test(value) && Number.isFinite(Date.parse(value)) }
function text(value: unknown): value is string { return typeof value === 'string' && value.trim().length > 0 && value.length <= 500 }
function invalid(field: string, message: string): never { throw new ProductionDispatchApiError(400, 'CLIENT_VALIDATION_ERROR', message, 'VALIDATION_ERROR', null, { [field]: message }) }
function malformed(uncertain = false): never { throw new ProductionDispatchApiError(0, 'INVALID_RESPONSE', '服務回應格式不符合派工契約，請保留原次操作並確認狀態。', null, null, {}, uncertain) }

export function parseProductionRecommendations(value: unknown): ProductionRecommendations {
  if (!exact(value, ['generation', 'policyVersion', 'evaluatedAt', 'truncated', 'candidates']) || !integer(value.generation) || !policy(value.policyVersion) || !time(value.evaluatedAt) || typeof value.truncated !== 'boolean' || !Array.isArray(value.candidates) || value.candidates.length > 100) malformed()
  const candidates = value.candidates.map((candidate: unknown) => {
    if (!exact(candidate, ['driverId', 'mainVehicleId', 'trailerId', 'driverVersion', 'mainVersion', 'trailerVersion', 'rank', 'reasons'])
      || !productionUuid(candidate.driverId) || !productionUuid(candidate.mainVehicleId)
      || candidate.trailerId !== null && !productionUuid(candidate.trailerId)
      || !integer(candidate.driverVersion) || !integer(candidate.mainVersion)
      || candidate.trailerVersion !== null && !integer(candidate.trailerVersion)
      || (candidate.trailerId === null) !== (candidate.trailerVersion === null)
      || candidate.trailerId !== null && candidate.mainVehicleId.toLowerCase() === candidate.trailerId.toLowerCase()
      || !integer(candidate.rank, 1, 100) || !Array.isArray(candidate.reasons) || candidate.reasons.length > 32 || !candidate.reasons.every((reason) => typeof reason === 'string')) malformed()
    return candidate as unknown as ProductionCandidate
  })
  return { ...value, candidates } as unknown as ProductionRecommendations
}
export function parseProductionApproval(value: unknown): ProductionApproval {
  if (!exact(value, ['approvalId', 'taskId', 'generation', 'policyVersion', 'expiresAt']) || !productionUuid(value.approvalId) || !productionUuid(value.taskId) || !integer(value.generation) || !policy(value.policyVersion) || !time(value.expiresAt)) malformed(true)
  return value as unknown as ProductionApproval
}
export function parseProductionDispatchResult(value: unknown): ProductionDispatchResult {
  if (!exact(value, ['assignmentId', 'taskId', 'generation', 'status', 'policyVersion']) || !productionUuid(value.assignmentId) || !productionUuid(value.taskId) || !integer(value.generation, 1) || !['ASSIGNED', 'REVOKED'].includes(String(value.status)) || !policy(value.policyVersion)) malformed(true)
  return value as unknown as ProductionDispatchResult
}

export function makeProductionIntent(action: ProductionAction, taskId: string, assignmentId: string | null, input: ProductionBody, key: string = crypto.randomUUID()): ProductionIntent {
  if (!productionUuid(taskId)) invalid('taskId', '請提供完整任務識別。')
  if (!/^[A-Za-z0-9._:-]{1,128}$/.test(key)) invalid('key', '重送識別格式不合法。')
  if ((action === 'reassign' || action === 'revoke') && !productionUuid(assignmentId)) invalid('assignmentId', '請先讀取目前派工識別。')
  const fields = action === 'revoke' ? ['expectedGeneration', 'reason'] : ['expectedGeneration', 'driverId', 'mainVehicleId', 'trailerId', 'policyVersion', ...(action === 'issue' ? ['ruleCodes', 'reason'] : ['approvalId', ...(action === 'reassign' ? ['reason'] : [])])]
  if (!exact(input, fields) || !integer(input.expectedGeneration)) invalid('expectedGeneration', '請提供完整且有效的任務派工版本。')
  if (action !== 'revoke') {
    if (!productionUuid(input.driverId)) invalid('driverId', '請提供完整司機識別。')
    if (!productionUuid(input.mainVehicleId)) invalid('mainVehicleId', '請提供完整主車識別。')
    if (input.trailerId !== null && !productionUuid(input.trailerId)) invalid('trailerId', '拖板識別須完整提供或保持空白。')
    if (typeof input.trailerId === 'string' && input.mainVehicleId.toLowerCase() === input.trailerId.toLowerCase()) invalid('trailerId', '主車與拖板不可相同。')
    if (!policy(input.policyVersion)) invalid('policyVersion', '請明確採用有效的伺服器政策版本。')
    if (action !== 'issue' && input.approvalId !== null && !productionUuid(input.approvalId)) invalid('approvalId', '核准識別須完整提供或保持空白。')
  }
  if (action !== 'assign' && !text(input.reason)) invalid('reason', '請提供 1–500 字元的本次操作原因。')
  if (action === 'issue') {
    const rules = input.ruleCodes
    if (!Array.isArray(rules) || rules.length < 1 || rules.length > 32 || new Set(rules).size !== rules.length || !rules.every((rule) => typeof rule === 'string' && /^[A-Z][A-Z0-9_]{0,63}$/.test(rule))) invalid('ruleCodes', '請提供不重複、格式有效的明確例外規則。')
  }
  const copied = JSON.parse(JSON.stringify(input)) as ProductionBody
  if ('ruleCodes' in copied) Object.freeze(copied.ruleCodes)
  Object.freeze(copied)
  const task = taskId.toLowerCase(), assignment = assignmentId?.toLowerCase() ?? null
  const path = action === 'issue' ? `/tasks/${task}/dispatch-exceptions` : action === 'assign' ? `/tasks/${task}/dispatch-confirmations` : `/dispatches/${assignment}/${action}`
  return Object.freeze({ action, taskId: task, assignmentId: assignment, path, key, json: JSON.stringify(copied), body: copied })
}

function errorPayload(value: Record<string, unknown>, status: number, write: boolean): ProductionDispatchApiError {
  const data = value.data
  if (data !== null && (!object(data) || Object.keys(data).some((key) => !['reason', 'actualGeneration', 'fields'].includes(key)))) malformed(write)
  const details = object(data) ? data : {}
  if (details.reason !== undefined && typeof details.reason !== 'string' || details.actualGeneration !== undefined && !integer(details.actualGeneration)
    || details.fields !== undefined && (!object(details.fields) || !Object.values(details.fields).every((field) => typeof field === 'string'))) malformed(write)
  return new ProductionDispatchApiError(status, String(value.code), String(value.message), typeof details.reason === 'string' ? details.reason : null,
    typeof details.actualGeneration === 'number' ? details.actualGeneration : null, (details.fields ?? {}) as Record<string, string>, status >= 500)
}
async function transport<T>(path: string, parse: (value: unknown) => T, intent?: ProductionIntent, signal?: AbortSignal): Promise<ProductionReceipt<T>> {
  const controller = new AbortController()
  const abort = () => controller.abort()
  signal?.addEventListener('abort', abort, { once: true })
  if (signal?.aborted) controller.abort()
  const timeout = window.setTimeout(abort, 15_000)
  let sent = false
  try {
    const security = intent ? await getCsrfHeaders(controller.signal) : {}
    if (controller.signal.aborted) throw new ApiError(0, '讀取已中斷。')
    sent = true
    const response = await fetch(`/api/v2/tms${path}`, { method: intent ? 'POST' : 'GET', credentials: 'same-origin', redirect: 'error', signal: controller.signal,
      headers: { Accept: 'application/json', ...(intent ? { 'Content-Type': 'application/json', ...security, 'Idempotency-Key': intent.key } : {}) }, ...(intent ? { body: intent.json } : {}) })
    let payload: unknown
    try { payload = await response.json() } catch { malformed(Boolean(intent)) }
    if (controller.signal.aborted) malformed(Boolean(intent))
    if (!exact(payload, ['code', 'message', 'data', 'timestamp']) || typeof payload.code !== 'string' || typeof payload.message !== 'string' || !time(payload.timestamp)) malformed(Boolean(intent))
    if (!response.ok || payload.code !== '0000') {
      const failure = errorPayload(payload, response.status, Boolean(intent))
      if (response.status === 403 && !controller.signal.aborted) { try { await refreshCsrf(controller.signal) } catch { /* Refreshing GET never resubmits the write. */ } }
      throw failure
    }
    if (response.status !== 200) malformed(Boolean(intent))
    const replay = response.headers.get('Idempotency-Replayed')
    if (replay !== null && replay !== 'true' && replay !== 'false') malformed(Boolean(intent))
    return { data: parse(payload.data), replayed: replay === null ? null : replay === 'true' }
  } catch (failure) {
    if (failure instanceof ProductionDispatchApiError) throw failure
    if (failure instanceof ApiError) throw new ProductionDispatchApiError(failure.status, 'AUTH_PREFLIGHT_FAILED', failure.message, null, null, failure.fields, Boolean(intent) && sent)
    throw new ProductionDispatchApiError(0, controller.signal.aborted ? 'REQUEST_ABORTED' : 'NETWORK_ERROR', '連線結果未確認，請保留原次操作並明確重試。', null, null, {}, Boolean(intent) && sent)
  } finally { window.clearTimeout(timeout); signal?.removeEventListener('abort', abort) }
}
export async function getProductionRecommendations(taskId: string, limit = 20, signal?: AbortSignal): Promise<ProductionRecommendations> {
  if (!productionUuid(taskId) || !integer(limit, 1, 100)) invalid('request', '請提供完整任務識別及 1–100 的推薦筆數。')
  return (await transport(`/tasks/${taskId.toLowerCase()}/recommendations?limit=${limit}`, parseProductionRecommendations, undefined, signal)).data
}
export async function submitProductionIntent(intent: ProductionIntent, signal?: AbortSignal): Promise<ProductionReceipt<ProductionApproval | ProductionDispatchResult>> {
  const parse = intent.action === 'issue' ? parseProductionApproval : parseProductionDispatchResult
  const receipt = await transport<ProductionApproval | ProductionDispatchResult>(intent.path, parse, intent, signal)
  if (receipt.data.taskId.toLowerCase() !== intent.taskId) malformed(true)
  if (intent.action === 'issue') {
    const data = receipt.data as ProductionApproval, body = intent.body as ProductionIssue
    if (data.generation !== body.expectedGeneration || data.policyVersion !== body.policyVersion) malformed(true)
  } else {
    const data = receipt.data as ProductionDispatchResult
    if (data.generation !== intent.body.expectedGeneration + 1 || data.status !== (intent.action === 'revoke' ? 'REVOKED' : 'ASSIGNED')) malformed(true)
    if (intent.action !== 'revoke' && data.policyVersion !== (intent.body as ProductionConfirm).policyVersion) malformed(true)
  }
  return receipt
}
export function productionResultUncertain(error: unknown, priorUnresolved = false): boolean {
  return priorUnresolved || !(error instanceof ProductionDispatchApiError) || error.uncertain || error.status >= 500 || error.status === 403 && error.code === 'E0403' || error.reason === 'IDEMPOTENCY_IN_PROGRESS'
}
