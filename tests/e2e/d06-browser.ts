import { randomUUID } from 'node:crypto'
import { constants, closeSync, fchmodSync, fstatSync, fsyncSync, openSync, readFileSync, realpathSync, writeFileSync } from 'node:fs'
import { dirname, isAbsolute, relative, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { request as httpsRequest } from 'node:https'
import { expect, type Browser, type BrowserContext, type Page, type Request, type Response, type Route, type TestInfo } from '@playwright/test'
import { changeInitialPassword, dispatchUiFixtureFor, m4IntegrationFixture, signIn, syntheticPassword, type Credential } from './fixtures'

export type Body = Record<string, unknown>
export interface Reply<T = Body> { status: number; code: string; data: T; payload: Body; originalJson: string; replayed: string | null }
export interface Account extends Credential { id: string; role: 'ADMIN' | 'DISPATCHER' | 'DRIVER' }
export interface Resource { id: string; driverCode?: string; plateNo?: string; version: number }
export interface Result { assignmentId: string; taskId: string; generation: number; status: 'ASSIGNED' | 'REVOKED'; policyVersion: string }
export interface Approval { approvalId: string; taskId: string; generation: number; policyVersion: string; expiresAt: string }
export interface Recommendations { generation: number; policyVersion: string; evaluatedAt: string; truncated: boolean; candidates: Candidate[] }
export interface Candidate { driverId: string; mainVehicleId: string; trailerId: string | null; driverVersion: number; mainVersion: number; trailerVersion: number | null; rank: number; reasons: string[] }
export interface Assignment { id: string; status: string; driver: { id: string }; mainVehicle: { id: string }; trailer: { id: string } | null; reservations: { position: string; releasedAt: string | null }[] }
export interface Detail { task: { generation: number }; current: Assignment | null; history: { totalElements: number; content: Assignment[] } }
export interface Cohort {
  name: string; taskId: string; otherTaskId: string; orderId: string
  actors: { designated: Account; admin: Account; dispatcher: Account; driver: Account }
  drivers: { exception: Resource; ordinary: Resource; replacement: Resource }
  mains: Resource[]; trailers: Resource[]
}
export const POLICY = 'SYNTHETIC_D06_V1'
export const RULE = 'SYNTHETIC_D06_INTERNAL_RULE'
interface Captured { schema: string; value: unknown }

/** Original response bodies only: no auth routes, requests, headers, keys or passwords. */
export class D06Collector {
  readonly success: Captured[] = []
  readonly errors: Captured[] = []
  readonly old = new Map<string, Captured[]>()
  private readonly pages = new Set<Page>()
  private readonly pending = new Set<Promise<void>>()
  private readonly capture = (response: Response) => {
    const path = new URL(response.url()).pathname, method = response.request().method()
    let schema: string | undefined, bucket: Captured[] | undefined
    if (/^\/api\/v2\/tms\/tasks\/[0-9a-f-]{36}\/recommendations$/i.test(path) && method === 'GET') schema = 'RecommendationsEnvelope'
    else if (/^\/api\/v2\/tms\/tasks\/[0-9a-f-]{36}\/dispatch-exceptions$/i.test(path) && method === 'POST') schema = 'ApprovalEnvelope'
    else if (/^\/api\/v2\/tms\/(?:tasks\/[0-9a-f-]{36}\/dispatch-confirmations|dispatches\/[0-9a-f-]{36}\/(?:reassign|revoke))$/i.test(path) && method === 'POST') schema = 'DispatchResultEnvelope'
    if (schema) {
      bucket = response.status() >= 400 ? this.errors : this.success
      if (response.status() >= 400) schema = 'D06HarnessErrorEnvelope'
    } else {
      let name: string | undefined
      if (path === '/api/v1/orders' && method === 'POST') { name = 'order'; schema = 'OrderEnvelope' }
      else if (/^\/api\/v1\/orders\/[0-9a-f-]{36}\/accept$/i.test(path) && method === 'POST') { name = 'acceptance'; schema = 'AcceptedOrderEnvelope' }
      else if (/^\/api\/v1\/orders\/[0-9a-f-]{36}$/i.test(path) && method === 'GET') { name = 'order'; schema = 'OrderEnvelope' }
      else if (path === '/api/v1/fms/drivers' && method === 'POST') { name = 'driver'; schema = 'DriverEnvelope' }
      else if (path === '/api/v1/fms/vehicles' && method === 'POST') { name = 'vehicle'; schema = 'VehicleEnvelope' }
      else if (path === '/api/v1/tms/my-tasks' && method === 'GET') { name = 'tms'; schema = 'MyTaskPageEnvelope' }
      else if (/^\/api\/v1\/tms\/tasks\/[0-9a-f-]{36}\/dispatch$/i.test(path)) { name = 'tms'; schema = method === 'GET' ? 'DispatchDetailEnvelope' : method === 'POST' ? 'CommandResultEnvelope' : undefined }
      if (name && schema) {
        bucket = this.old.get(name) ?? []; this.old.set(name, bucket)
        if (response.status() >= 400) schema = 'ErrorEnvelope'
      }
    }
    if (!schema || !bucket) return
    const target = bucket, selected = schema
    const work = (async () => {
      try { target.push({ schema: selected, value: await response.json() }) }
      catch { /* An unreadable network body is not invented as response evidence. */ }
    })()
    this.pending.add(work)
    void work.then(() => this.pending.delete(work), () => this.pending.delete(work))
  }
  watch(page: Page) { if (!this.pages.has(page)) { this.pages.add(page); page.on('response', this.capture) } }
  record(schema: 'ApprovalEnvelope' | 'DispatchResultEnvelope', value: Body) { this.success.push({ schema, value }) }
  async save(info: TestInfo) {
    for (const page of this.pages) page.off('response', this.capture)
    await Promise.allSettled([...this.pending])
    writeFileSync(info.outputPath('d06-v2-success-responses.json'), JSON.stringify(this.success))
    writeFileSync(info.outputPath('d06-harness-error-responses.json'), JSON.stringify(this.errors))
    for (const [name, values] of this.old) writeFileSync(info.outputPath(`${name}-contract-responses.json`), JSON.stringify(values))
  }
}

export function ok<T>(reply: Reply<T>, status = 200, code = '0000'): T {
  expect(reply.status).toBe(status); expect(reply.code).toBe(code)
  if (code === '0000') expect(Object.keys(reply.payload).sort()).toEqual(['code', 'data', 'message', 'timestamp'])
  return reply.data
}
export function denied(reply: Reply<unknown>, status: number, code: string, reason?: string) {
  expect(reply.status).toBe(status); expect(reply.code).toBe(code)
  if (reason) expect((reply.data as Body | null)?.reason).toBe(reason)
}
export async function api<T = Body>(page: Page, path: string, method = 'GET', body?: unknown,
  options: { key?: string; csrf?: boolean; raw?: string } = {}): Promise<Reply<T>> {
  return page.evaluate(async ({ path, method, body, options }) => {
    const headers: Record<string, string> = { Accept: 'application/json' }
    if (method !== 'GET') {
      if (options.csrf !== false) {
        const token = (await (await fetch('/api/v1/auth/csrf', { credentials: 'same-origin' })).json()).data
        headers[token.headerName] = token.token
      }
      headers['Content-Type'] = 'application/json'
      if (options.key) headers['Idempotency-Key'] = options.key
      else if (path.startsWith('/api/v2/') || path.startsWith('/api/v1/orders') || path.includes('/tms/')) headers['Idempotency-Key'] = crypto.randomUUID()
    }
    const response = await fetch(path, { method, credentials: 'same-origin', headers,
      ...(options.raw !== undefined ? { body: options.raw } : body === undefined ? {} : { body: JSON.stringify(body) }) })
    const originalJson = await response.text(), payload = JSON.parse(originalJson)
    return { status: response.status, code: payload.code, data: payload.data, payload, originalJson, replayed: response.headers.get('Idempotency-Replayed') }
  }, { path, method, body, options })
}

export async function contextFor(browser: Browser, info: TestInfo, collector?: D06Collector): Promise<BrowserContext> {
  const use = info.project.use
  const context = await browser.newContext({ baseURL: use.baseURL, ignoreHTTPSErrors: use.ignoreHTTPSErrors,
    viewport: use.viewport, screen: use.screen, deviceScaleFactor: use.deviceScaleFactor,
    isMobile: use.isMobile, hasTouch: use.hasTouch, userAgent: use.userAgent })
  if (collector) context.on('page', page => collector.watch(page))
  return context
}
export async function enter(page: Page, credential: Credential, acceptance = false) {
  await page.goto(acceptance ? '/__d06__/' : '/')
  expect(new URL(page.url()).protocol).toBe('https:')
  await signIn(page, credential)
  await expect(page.getByRole('button', { name: '登出', exact: true })).toBeVisible()
}

export async function createActors(browser: Browser, info: TestInfo, collector: D06Collector): Promise<Cohort['actors']> {
  const context = await contextFor(browser, info, collector)
  const page = await context.newPage(), scope = info.project.name === 'chromium' ? 'desktop' : 'mobile'
  const values = {} as Cohort['actors']
  try {
    await enter(page, m4IntegrationFixture().controlAdmin)
    for (const [key, prefix, role] of [
      ['designated', 'designated', 'ADMIN'], ['admin', 'admin', 'ADMIN'],
      ['dispatcher', 'dispatcher', 'DISPATCHER'], ['driver', 'driver', 'DRIVER'],
    ] as const) {
      const username = `d06-${prefix}-${scope}-${randomUUID().slice(0, 8)}`
      const initial = syntheticPassword(), password = syntheticPassword()
      const created = ok(await api<{ id: string }>(page, '/api/v1/upms/accounts', 'POST', {
        username, displayName: `D06 合成 ${prefix} ${scope}`, role, password: initial,
      }), 201)
      const firstContext = await contextFor(browser, info), first = await firstContext.newPage()
      try {
        await first.goto('/'); await signIn(first, { username, password: initial })
        await changeInitialPassword(first, initial, password)
      } finally { await firstContext.close() }
      values[key] = { id: created.id, username, password, role }
    }
    ok(await api(page, '/api/v1/auth/logout', 'POST'))
    return values
  } finally { await context.close() }
}

export async function createBusiness(page: Page, info: TestInfo, actors: Cohort['actors']): Promise<Omit<Cohort, 'actors'>> {
  const side = info.project.name === 'chromium' ? 'D' : 'M', name = `D06-${side}-${randomUUID().slice(0, 4).toUpperCase()}`
  const definitions = dispatchUiFixtureFor(info.project.name).vehicleTypes
  const customer = ok(await api<{ id: string }>(page, '/api/v1/crm/customers', 'POST', {
    customerCode: name.replaceAll('-', '_'), name: `${name} 合成客戶（非真實資料）`,
  }), 201)
  const categories = ok(await api<{ content: { id: string; code: string; enabled: boolean }[] }>(page, '/api/v1/adm/categories?size=100'))
  const licenses = categories.content.filter(value => value.code === 'DRIVER_LICENSE_TYPE' && value.enabled)
  expect(licenses).toHaveLength(1)
  const license = ok(await api<{ id: string; categoryId: string; enabled: boolean }>(page,
    `/api/v1/adm/categories/${licenses[0].id}/items`, 'POST', {
      code: `${name.replaceAll('-', '_')}_LICENSE`, label: `${name} 合成駕照類別（僅工程驗證）`, enabled: true, sortOrder: 100,
    }), 201)
  expect(license.categoryId).toBe(licenses[0].id); expect(license.enabled).toBe(true)
  const makeDriver = async (suffix: string, accountId?: string) => {
    const driver = ok(await api<Resource & { licenseType: string; licenseTypeEnabled: boolean }>(page, '/api/v1/fms/drivers', 'POST', {
      driverCode: `${name}-${suffix}`, name: `${name} 合成司機 ${suffix}`, employmentStatus: 'ACTIVE', dutyStatus: 'ON_DUTY',
      licenseType: license.id, ...(accountId ? { accountId } : {}),
    }), 201)
    expect(driver.licenseType).toBe(license.id); expect(driver.licenseTypeEnabled).toBe(true)
    return driver
  }
  const drivers = { exception: await makeDriver('EX1', actors.driver.id), ordinary: await makeDriver('B'), replacement: await makeDriver('EX2') }
  const mains: Resource[] = [], trailers: Resource[] = []
  for (let i = 1; i <= 3; i++) {
    mains.push(ok(await api<Resource>(page, '/api/v1/fms/vehicles', 'POST', { plateNo: `${name}-M${i}`, vehicleType: definitions.main.id, administrativeStatus: 'AVAILABLE', capacityTon: '1.00' }), 201))
    trailers.push(ok(await api<Resource>(page, '/api/v1/fms/vehicles', 'POST', { plateNo: `${name}-T${i}`, vehicleType: definitions.trailer.id, administrativeStatus: 'AVAILABLE', capacityTon: '1.00' }), 201))
  }
  const draft = { type: 'LOCAL', customerId: customer.id, remark: 'D06 合成整單備註，不得出現在 v2 窄回應或 DRIVER。',
    items: [{ clientRef: 'item', sequence: 1, itemKind: 'CARGO', packageQty: 3, grossWeight: '0.0000000000000000001', cbm: '0' }],
    tasks: [1, 2].map(i => ({ clientRef: `task-${i}`, itemRef: 'item', taskKind: `${name}-TASK-${i}`,
      pickupName: `${name} 合成起點`, pickupAddress: '合成 e\u0301\u0000起點（非真實地址）',
      deliveryName: 'D06 合成終點', deliveryAddress: 'D06 合成終點（非真實地址）', requiredTask: true, predecessorRefs: [],
      siteContact: { name: 'D06 合成聯絡', phone: 'SYNTHETIC-CONTACT' },
      plannedStartAt: '2026-12-01T08:00:00.123456+23:59', plannedEndAt: '2026-12-01T10:00:00.123456+23:59' })) }
  const created = ok(await api<{ id: string; version: number }>(page, '/api/v1/orders', 'POST', draft), 201, 'OK')
  const accepted = ok(await api<{ id: string; tasks: { id: string; clientRef: string }[] }>(page, `/api/v1/orders/${created.id}/accept`, 'POST', { expectedVersion: created.version }), 200, 'OK')
  expect(accepted.tasks).toHaveLength(2)
  return { name, orderId: accepted.id, taskId: accepted.tasks.find(t => t.clientRef === 'task-1')!.id,
    otherTaskId: accepted.tasks.find(t => t.clientRef === 'task-2')!.id, drivers, mains, trailers }
}

export async function detail(page: Page, taskId: string): Promise<Detail> {
  return ok(await api<Detail>(page, `/api/v1/tms/tasks/${taskId}/dispatch?historySize=100`))
}
export async function choose(page: Page, driver: Resource, main: Resource, trailer: Resource | null, approvalId = '') {
  await page.getByLabel('司機識別', { exact: true }).fill(driver.id)
  await page.getByLabel('主車識別', { exact: true }).fill(main.id)
  await page.getByLabel('拖板識別（可空白）', { exact: true }).fill(trailer?.id ?? '')
  await page.getByLabel('政策版本', { exact: true }).fill(POLICY)
  await page.getByLabel('例外核准識別（可空白）', { exact: true }).fill(approvalId)
}
export async function adopt(page: Page, generation: number) {
  await page.getByRole('button', { name: '重新讀取目前派工', exact: true }).click()
  await page.getByRole('button', { name: '採用重新讀取的任務版本', exact: true }).click()
  await expect(page.getByText(`目前任務版本 ${generation}`, { exact: true })).toBeVisible()
}
export async function safeScreenshot(page: Page, info: TestInfo, name: string) {
  await expect(page.locator('[data-d06-acceptance-workbench]')).toBeVisible()
  await expect(page.locator('input[type=password]')).toHaveCount(0)
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true)
  await page.screenshot({ path: info.outputPath(name), fullPage: true })
}

const safeForwardFailure = 'The controlled D06 request could not be completed safely.'
export interface Forwarded { status: number; payload: Body; originalJson: string; replayed: string | undefined }
async function forward(request: Request, origin: string, signal: AbortSignal, invalidCsrf = false): Promise<Forwarded> {
  try {
    const url = new URL(request.url())
    if (url.origin !== origin || url.protocol !== 'https:' || request.method() !== 'POST'
      || !/^\/api\/v2\/tms\/(?:tasks\/[0-9a-f-]{36}\/dispatch-confirmations|dispatches\/[0-9a-f-]{36}\/(?:reassign|revoke))$/i.test(url.pathname)) throw new Error(safeForwardFailure)
    const headers = { ...await request.allHeaders() }
    const connectionTokens = (headers.connection ?? '').split(',').map(v => v.trim().toLowerCase())
    for (const name of [...connectionTokens, 'connection', 'proxy-connection', 'keep-alive', 'transfer-encoding', 'upgrade', 'te', 'trailer', 'proxy-authenticate', 'proxy-authorization']) delete headers[name]
    for (const name of Object.keys(headers)) if (name.startsWith(':')) delete headers[name]
    const body = request.postDataBuffer() ?? Buffer.alloc(0)
    headers['content-length'] = String(body.byteLength); headers['accept-encoding'] = 'identity'
    if (invalidCsrf) headers['x-csrf-token'] = 'synthetic-invalid-csrf'
    const ca = readFileSync('infrastructure/dev-tls/localhost.crt')
    return await new Promise<Forwarded>((resolve, reject) => {
      let settled = false; let deadline: ReturnType<typeof setTimeout> | undefined; let upstream: ReturnType<typeof httpsRequest> | undefined
      const finish = (complete: () => void) => { if (settled) return; settled = true; if (deadline) clearTimeout(deadline); signal.removeEventListener('abort', cancel); complete() }
      const fail = () => finish(() => reject(new Error(safeForwardFailure)))
      const cancel = () => { upstream?.destroy(); fail() }
      if (signal.aborted) { fail(); return }
      upstream = httpsRequest(url, { method: 'POST', headers, ca, rejectUnauthorized: true, agent: false }, response => {
        const chunks: Buffer[] = []; let bytes = 0
        response.on('error', fail); response.on('aborted', fail)
        response.on('data', (chunk: Buffer) => { bytes += chunk.byteLength; if (bytes > 1_048_576) { response.destroy(); fail() } else chunks.push(chunk) })
        response.on('end', () => {
          try {
            const originalJson = Buffer.concat(chunks).toString('utf8'), value: unknown = JSON.parse(originalJson)
            if (!value || typeof value !== 'object' || Array.isArray(value)) { fail(); return }
            const payload = value as Body
            if (typeof payload.code !== 'string' || typeof payload.timestamp !== 'string') { fail(); return }
            finish(() => resolve({ status: response.statusCode!, payload, originalJson, replayed: response.headers['idempotency-replayed'] as string | undefined }))
          } catch { fail() }
        })
      })
      upstream.on('error', fail); deadline = setTimeout(cancel, 15_000)
      signal.addEventListener('abort', cancel, { once: true }); if (signal.aborted) { cancel(); return }
      upstream.end(body)
    })
  } catch { throw new Error(safeForwardFailure) }
}

export async function loseCommittedConfirmation(page: Page, path: string, taskId: string, collector: D06Collector) {
  const origin = new URL(page.url()).origin
  let attempts = 0, matchesOriginal = false, firstKey: string | undefined, firstBody: Buffer | null = null
  let yes!: (reply: Forwarded) => void, no!: (failure: Error) => void
  const committed = new Promise<Forwarded>((resolve, reject) => { yes = resolve; no = reject }); void committed.catch(() => undefined)
  const cancellation = new AbortController(), active = new Set<Promise<void>>()
  const matcher = (url: URL) => url.origin === origin && url.pathname === path
  const deadline = setTimeout(() => { cancellation.abort(); no(new Error(safeForwardFailure)) }, 25_000)
  const handle = async (route: Route) => {
    try {
      const request = route.request()
      if (request.method() !== 'POST') { await route.continue(); return }
      attempts++
      const key = (await request.allHeaders())['idempotency-key'], body = request.postDataBuffer()
      if (attempts === 1) {
        firstKey = key; firstBody = body
        const reply = await forward(request, origin, cancellation.signal), result = reply.payload.data as Result | undefined
        if (reply.status !== 200 || reply.payload.code !== '0000' || reply.replayed !== 'false' || !result || result.taskId !== taskId || result.generation !== 1) throw new Error(safeForwardFailure)
        collector.record('DispatchResultEnvelope', reply.payload)
        await route.abort('failed'); clearTimeout(deadline); yes(reply)
      } else {
        const same = Boolean(firstKey && key === firstKey && firstBody && body && firstBody.equals(body))
        matchesOriginal = attempts === 2 ? same : matchesOriginal && same
        if (attempts === 2) {
          const refusal = await forward(request, origin, cancellation.signal, true)
          if (refusal.status !== 403 || refusal.payload.code !== 'E0403' || refusal.payload.data !== null) throw new Error(safeForwardFailure)
          // This is the actual upstream 403, not an invented successful reply.
          collector.errors.push({ schema: 'D06HarnessErrorEnvelope', value: refusal.payload })
          await route.fulfill({ status: refusal.status, contentType: 'application/json', body: refusal.originalJson })
        } else await route.continue()
      }
    } catch { clearTimeout(deadline); no(new Error(safeForwardFailure)); try { await route.abort('failed') } catch { /* An owned context may be closing. */ } }
  }
  const handler = (route: Route) => { const work = handle(route); active.add(work); void work.then(() => active.delete(work), () => active.delete(work)); return work }
  await page.route(matcher, handler)
  return { committed, attempts: () => attempts, matchesOriginal: () => matchesOriginal, dispose: async () => {
    clearTimeout(deadline); cancellation.abort(); no(new Error(safeForwardFailure)); await Promise.allSettled([...active]); await page.unroute(matcher, handler)
  } }
}

export interface ReplayHandoff {
  version: 1; project: string; credential: Account; path: string; body: string; key: string; originalJson: string
}
function handoffPath(project: string): string {
  if (!['chromium', 'mobile-chromium'].includes(project)) throw new Error('Unknown D06 browser project')
  const configured = process.env.D06_REPLAY_HANDOFF_DIR
  if (!configured || !isAbsolute(configured)) throw new Error('A private D06 restart handoff directory is required')
  const directory = realpathSync(configured), repo = resolve(dirname(fileURLToPath(import.meta.url)), '../..')
  const within = relative(repo, directory)
  if (!within.startsWith('..') || (openPrivateDirectoryMode(directory) & 0o777) !== 0o700) throw new Error('D06 restart handoff must be outside the repository in an owned 0700 directory')
  return resolve(directory, `issue-${project}.json`)
}
function openPrivateDirectoryMode(path: string): number {
  const descriptor = openSync(path, constants.O_RDONLY | constants.O_DIRECTORY | constants.O_NOFOLLOW)
  try { return fstatSync(descriptor).mode } finally { closeSync(descriptor) }
}
export function saveHandoff(value: ReplayHandoff): void {
  const path = handoffPath(value.project)
  const descriptor = openSync(path, constants.O_WRONLY | constants.O_CREAT | constants.O_EXCL | constants.O_NOFOLLOW, 0o600)
  try { fchmodSync(descriptor, 0o600); writeFileSync(descriptor, JSON.stringify(value) + '\n'); fsyncSync(descriptor) }
  finally { closeSync(descriptor) }
}
export function readHandoff(project: string): ReplayHandoff {
  const path = handoffPath(project), descriptor = openSync(path, constants.O_RDONLY | constants.O_NOFOLLOW)
  try {
    const stat = fstatSync(descriptor)
    if (!stat.isFile() || (stat.mode & 0o777) !== 0o600) throw new Error('D06 restart handoff permissions are unsafe')
    const value = JSON.parse(readFileSync(descriptor, 'utf8')) as ReplayHandoff
    if (value.version !== 1 || value.project !== project || !value.credential?.username.startsWith('d06-designated-')
      || typeof value.credential.password !== 'string' || !/^\/api\/v2\/tms\/tasks\/[0-9a-f-]{36}\/dispatch-exceptions$/i.test(value.path)
      || typeof value.body !== 'string' || typeof value.key !== 'string' || typeof value.originalJson !== 'string') throw new Error('D06 restart handoff is incomplete')
    return value
  } catch { throw new Error('D06 restart handoff is unavailable or incomplete')
  } finally { closeSync(descriptor) }
}
