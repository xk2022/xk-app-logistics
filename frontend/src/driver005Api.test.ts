import { Blob as NodeBlob } from 'node:buffer'
import { webcrypto } from 'node:crypto'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { driver005Case, driver005Detail, driver005Envelope, driver005Id, driver005Photo, driver005PngHeader, driver005Result, driver005Task, driver005Time } from './driver005TestData'
import type { Driver005Result } from './driver005Api'
type API = typeof import('./driver005Api')
const csrf = () => new Response(JSON.stringify({ code: '0000', message: '合成成功', data: { token: 'synthetic-driver005-csrf', headerName: 'X-CSRF-TOKEN' }, timestamp: '2026-12-03T18:00:00+08:00' }), { headers: { 'Content-Type': 'application/json' } })
function queued(...values: (Response | Error)[]) { const mock = vi.fn<typeof fetch>(); for (const value of values) { if (value instanceof Error) mock.mockRejectedValueOnce(value); else mock.mockResolvedValueOnce(value) }; vi.stubGlobal('fetch', mock); return mock }
class FakeXHR {
  static instances: FakeXHR[] = []
  method = ''; path = ''; headers: Record<string, string> = {}; body: Blob | null = null; withCredentials = false; responseType = ''; responseText = ''; status = 0
  responseHeaders = new Map<string, string>()
  onload: ((event: ProgressEvent) => void) | null = null
  onerror: ((event: ProgressEvent) => void) | null = null
  onabort: ((event: ProgressEvent) => void) | null = null
  ontimeout: ((event: ProgressEvent) => void) | null = null
  upload = { onprogress: null as ((event: ProgressEvent) => void) | null, onload: null as ((event: ProgressEvent) => void) | null }
  open(method: string, path: string) { this.method = method; this.path = path }
  setRequestHeader(key: string, value: string) { this.headers[key] = value }
  getResponseHeader(key: string) { return this.responseHeaders.get(key.toLowerCase()) ?? null }
  send(body: Blob) { this.body = body; FakeXHR.instances.push(this) }
  abort() { this.onabort?.(new ProgressEvent('abort')) }
  success(value: Driver005Result, replayed = false) { this.status = 200; this.responseText = JSON.stringify({ protocol: 'NON_FORMAL_005', code: '0000', message: '合成成功', timestamp: driver005Time, data: value }); this.responseHeaders.set('x-engineering-protocol', 'NON_FORMAL_005'); this.responseHeaders.set('idempotency-replayed', String(replayed)); this.onload?.(new ProgressEvent('load')) }
}
beforeEach(() => { vi.resetModules(); vi.stubGlobal('crypto', webcrypto); vi.stubGlobal('Blob', NodeBlob); vi.stubGlobal('createImageBitmap', vi.fn().mockResolvedValue({ width: 1, height: 1, close: vi.fn() })); FakeXHR.instances = []; vi.stubGlobal('XMLHttpRequest', FakeXHR) })
async function command(api: API) { const scope = api.createDriver005Scope(); return { scope, intent: api.prepareDriver005Command(scope, 'ACK', driver005Task()) } }
async function upload(api: API) {
  const photos = await import('./driver005Photo'), prepared = await photos.prepareDriver005Photo(new Blob([driver005PngHeader()], { type: 'image/png' }))
  const scope = api.createDriver005Scope(), baseline = driver005Task('WAITING', true), intent = api.prepareDriver005Upload(scope, baseline, 'DEPARTURE', prepared)
  const photo = { ...driver005Photo(), sha256: prepared.sha256 }
  return { scope, intent, baseline, photo }
}
async function sentXHR() { for (let count = 0; count < 30 && FakeXHR.instances.length === 0; count++) await new Promise((resolve) => setTimeout(resolve, 0)); expect(FakeXHR.instances.length).toBeGreaterThan(0); return FakeXHR.instances.at(-1)! }

describe('005 client contract and original-operation safety', () => {
  it('uses only independent own-task routes with strict protocol proofs', async () => {
    const task = driver005Task(), detail = driver005Detail(), fetch = queued(driver005Envelope([task]), driver005Envelope(detail))
    const api = await import('./driver005Api')
    expect(await api.listDriver005Tasks()).toEqual([task]); expect(await api.getDriver005Task(task.assignmentId)).toEqual(detail)
    expect(fetch.mock.calls.map(([path]) => String(path))).toEqual(['/api/v2/tms/driver/tasks', `/api/v2/tms/driver/tasks/${task.assignmentId}`])
    for (const [, options] of fetch.mock.calls) expect(options).toMatchObject({ method: 'GET', credentials: 'same-origin', cache: 'no-store', redirect: 'error' })
  })
  it('preserves nullable source text and original planned-time strings without inventing timezones', async () => {
    const detail = driver005Detail(); detail.task.taskKind = null; detail.task.pickupName = null; detail.task.deliveryName = null
    detail.plannedStartAt = '2026-12-04T09:00'; detail.plannedEndAt = '待客戶確認'
    queued(driver005Envelope(detail)); const api = await import('./driver005Api')
    expect(await api.getDriver005Task(detail.task.assignmentId)).toEqual(detail)
  })
  it.each(['extra', 'missingProtocol', 'completed', 'foreignPhoto'])('rejects incompatible or scope-mixed read response %s', async (kind) => {
    const detail = driver005Detail('WAITING', true) as unknown as Record<string, unknown>
    if (kind === 'extra') detail.releasedAt = driver005Time
    if (kind === 'completed') (detail.task as ReturnType<typeof driver005Task>).execution.phase = 'COMPLETED' as never
    if (kind === 'foreignPhoto') detail.photos = [{ ...driver005Photo(), assignmentId: driver005Id(99) }]
    const response = driver005Envelope(detail); if (kind === 'missingProtocol') response.headers.delete('X-Engineering-Protocol')
    queued(response); const api = await import('./driver005Api'); await expect(api.getDriver005Task(driver005Id(1))).rejects.toMatchObject({ code: 'INVALID_RESPONSE' })
  })
  it('keeps key and original JSON private and explicitly retries identical bytes after unknown network outcome', async () => {
    const fetch = queued(csrf(), new Error('synthetic network break'), driver005Envelope(driver005Result('ACK'), true)), api = await import('./driver005Api'), { intent } = await command(api)
    expect(Object.keys(intent)).toEqual(['action'])
    await expect(api.sendDriver005Intent(intent)).rejects.toMatchObject({ uncertain: true })
    expect(fetch.mock.calls.length).toBe(2)
    expect((await api.sendDriver005Intent(intent)).replayed).toBe(true)
    const posts = fetch.mock.calls.filter(([, options]) => options?.method === 'POST')
    expect(posts.length).toBe(2)
    expect(posts[0][1]?.body === posts[1][1]?.body).toBe(true)
    const one = posts[0][1]?.headers as Record<string, string>, two = posts[1][1]?.headers as Record<string, string>
    expect(one['Idempotency-Key'] === two['Idempotency-Key']).toBe(true)
    expect(JSON.parse(String(posts[0][1]?.body))).toEqual({ expectedGeneration: 7, expectedExecutionVersion: 0 })
  })
  it('never silently changes the original version after a409 and returns a safe friendly error', async () => {
    queued(csrf(), new Response(JSON.stringify({ protocol: 'NON_FORMAL_005', code: 'HARNESS_005_VERSION_CONFLICT', message: 'not rendered raw server payload', timestamp: driver005Time, data: { reason: 'VERSION_CONFLICT', currentVersion: 2 } }), { status: 409, headers: { 'X-Engineering-Protocol': 'NON_FORMAL_005' } }))
    const api = await import('./driver005Api'), { intent } = await command(api)
    await expect(api.sendDriver005Intent(intent)).rejects.toMatchObject({ reason: 'VERSION_CONFLICT', currentVersion: 2, uncertain: false })
    expect(api.driver005Review(intent).executionVersion).toBe(0)
  })
  it.each([401, 403])('observes HTTP%i as privacy invalidation even with nonJSON filter output', async (status) => {
    const fetch = queued(csrf(), new Response('synthetic filter refusal', { status })), api = await import('./driver005Api'), { intent } = await command(api)
    await expect(api.sendDriver005Intent(intent)).rejects.toMatchObject({ status, uncertain: false })
    expect(fetch.mock.calls.filter(([, options]) => options?.method === 'POST').length).toBe(1)
  })
  it('rejects an accidental completion/release receipt as an unknown result rather than a successful submission', async () => {
    const task = driver005Task('AWAITING_COMPLETION'), result = driver005Result('SUBMIT', task) as unknown as Record<string, unknown>; result.releasedAt = driver005Time
    queued(csrf(), driver005Envelope(result, false)); const api = await import('./driver005Api'), scope = api.createDriver005Scope(), intent = api.prepareDriver005Command(scope, 'SUBMIT', task)
    await expect(api.sendDriver005Intent(intent)).rejects.toMatchObject({ code: 'INVALID_RESPONSE', uncertain: true })
  })
  it('rejects forged/extra request fields and never invents a release approval flag', async () => {
    const api = await import('./driver005Api'), scope = api.createDriver005Scope()
    expect(() => api.prepareDriver005Command(scope, 'SUBMIT', driver005Task('AWAITING_COMPLETION'), { confirmSafeRelease: true })).toThrow()
    expect(() => api.prepareDriver005Command(scope, 'DEPART', driver005Task('WAITING', true), { photoIds: [] })).toThrow()
    expect(() => api.prepareDriver005Command(scope, 'REPORT_EXCEPTION', driver005Task('DEPARTED'), { reason: '合成原文', photoIds: [] })).not.toThrow()
    expect(() => api.prepareDriver005Command(scope, 'SUPPLEMENT', driver005Task('DEPARTED'), { reason: '合成補件', photoIds: [], exceptionId: driver005Id(5), requestId: driver005Id(6), expectedCaseVersion: 1 })).toThrow()
  })
  it('rejects a mutation response without its immutable event', async () => {
    const result = driver005Result('ACK') as unknown as Record<string, unknown>; result.event = null
    queued(csrf(), driver005Envelope(result, false)); const api = await import('./driver005Api'), { intent } = await command(api)
    await expect(api.sendDriver005Intent(intent)).rejects.toMatchObject({ code: 'INVALID_RESPONSE', uncertain: true })
  })
  it('disposes a scope permanently and rejects caller-created fake capabilities', async () => {
    const fetch = queued(), api = await import('./driver005Api'), { scope, intent } = await command(api)
    api.retireDriver005Scope(scope)
    await expect(api.sendDriver005Intent(intent)).rejects.toMatchObject({ code: 'INTENT_RETIRED' })
    await expect(api.sendDriver005Intent({ action: 'ACK' } as never)).rejects.toMatchObject({ code: 'INTENT_RETIRED' })
    expect(fetch.mock.calls.length).toBe(0)
  })
  it('keeps distinct case and execution units and binds requested supplement photos', async () => {
    const api = await import('./driver005Api'), scope = api.createDriver005Scope(), request = driver005Case('NEEDS_SUPPLEMENT')
    const intent = api.prepareDriver005Command(scope, 'SUPPLEMENT', driver005Task('AWAITING_COMPLETION'), { exceptionId: request.id, requestId: request.activeRequest!.id, expectedCaseVersion: request.version, reason: '合成補件', photoIds: [driver005Id(8)] })
    expect(api.driver005Review(intent)).toMatchObject({ generation: 7, executionVersion: 3, caseVersion: 1, photoCount: 1 })
  })
})

describe('005 authenticated binary upload progress and private reads', () => {
  it('uses actual XHR progress and stable original key/raw bytes on explicit retry', async () => {
    queued(csrf()); const api = await import('./driver005Api'), { intent, baseline, photo } = await upload(api), progress = vi.fn()
    const first = api.sendDriver005Intent(intent, undefined, progress), one = await sentXHR()
    one.upload.onprogress?.(new ProgressEvent('progress', { loaded: 8, total: 33, lengthComputable: true }))
    expect(progress.mock.calls.at(-1)?.[0]).toEqual({ stage: 'SENDING', loaded: 8, total: 33 })
    one.onerror?.(new ProgressEvent('error')); await expect(first).rejects.toMatchObject({ uncertain: true })
    FakeXHR.instances = []
    const retry = api.sendDriver005Intent(intent), two = await sentXHR()
    expect(one.headers['Idempotency-Key'] === two.headers['Idempotency-Key']).toBe(true)
    expect(one.path === two.path).toBe(true)
    expect(new Uint8Array(await one.body!.arrayBuffer())).toEqual(new Uint8Array(await two.body!.arrayBuffer()))
    expect(two.headers['Content-Type']).toBe('image/png')
    expect(two.path).toContain('expectedGeneration=7&expectedExecutionVersion=0&purpose=DEPARTURE')
    two.success(driver005Result('UPLOAD_PHOTO', baseline, photo), true)
    expect((await retry).replayed).toBe(true)
  })
  it('pauses an in-flight upload as unknown and does not send again until explicitly resumed', async () => {
    queued(csrf()); const api = await import('./driver005Api'), { scope, intent } = await upload(api)
    const pending = api.sendDriver005Intent(intent); await sentXHR(); api.pauseDriver005Scope(scope)
    await expect(pending).rejects.toMatchObject({ uncertain: true })
    await expect(api.sendDriver005Intent(intent)).rejects.toMatchObject({ code: 'INTENT_UNAVAILABLE' })
    expect(FakeXHR.instances.length).toBe(1)
    api.resumeDriver005Scope(scope)
    expect(FakeXHR.instances.length).toBe(1)
  })
  it('refuses simultaneous sends of one capability without adding another POST', async () => {
    queued(csrf()); const api = await import('./driver005Api'), { scope, intent } = await upload(api)
    const pending = api.sendDriver005Intent(intent); await sentXHR()
    await expect(api.sendDriver005Intent(intent)).rejects.toMatchObject({ code: 'ALREADY_SENDING' })
    expect(FakeXHR.instances.length).toBe(1); api.retireDriver005Scope(scope); await expect(pending).rejects.toMatchObject({ uncertain: true })
  })
  it('verifies private bytes/hash/size/decoded dimensions before producing a Blob', async () => {
    const bytes = driver005PngHeader(), sha256 = Buffer.from(await webcrypto.subtle.digest('SHA-256', bytes)).toString('hex'), photo = { ...driver005Photo(), sha256 }
    const fetch = queued(new Response(bytes, { headers: { 'Content-Type': 'image/png', 'Content-Length': String(bytes.length), 'Cache-Control': 'private, no-store, max-age=0', 'X-Content-Type-Options': 'nosniff' } })), api = await import('./driver005Api')
    expect(new Uint8Array(await (await api.getDriver005Photo(driver005Id(1), photo)).arrayBuffer())).toEqual(bytes)
    expect(fetch.mock.calls[0][1]).toMatchObject({ method: 'GET', cache: 'no-store', credentials: 'same-origin', redirect: 'error' })
  })
  it.each(['hash', 'length', 'publicCache', 'wrongMIME', 'missingNosniff', 'providerURL'])('refuses private response integrity/policy mismatch %s', async (kind) => {
    const bytes = driver005PngHeader(), photo = { ...driver005Photo(), sha256: Buffer.from(await webcrypto.subtle.digest('SHA-256', bytes)).toString('hex') }, headers: Record<string, string> = { 'Content-Type': 'image/png', 'Content-Length': '33', 'Cache-Control': 'private, no-store, max-age=0', 'X-Content-Type-Options': 'nosniff' }
    if (kind === 'hash') photo.sha256 = '0'.repeat(64)
    if (kind === 'length') headers['Content-Length'] = '32'
    if (kind === 'publicCache') headers['Cache-Control'] = 'public'
    if (kind === 'wrongMIME') headers['Content-Type'] = 'image/jpeg'
    if (kind === 'missingNosniff') delete headers['X-Content-Type-Options']
    if (kind === 'providerURL') headers['Content-Location'] = '/synthetic-private-provider'
    queued(new Response(bytes, { headers })); const api = await import('./driver005Api')
    await expect(api.getDriver005Photo(driver005Id(1), photo)).rejects.toMatchObject({ code: 'INVALID_RESPONSE' })
  })
})
