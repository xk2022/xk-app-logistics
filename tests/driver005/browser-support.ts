import { createHash } from 'node:crypto'
import { deflateSync } from 'node:zlib'
import { constants, closeSync, existsSync, fchmodSync, fstatSync, fsyncSync, lstatSync, openSync, readFileSync, writeFileSync } from 'node:fs'
import { dirname, isAbsolute, resolve, sep } from 'node:path'
import { fileURLToPath } from 'node:url'
import { execFileSync } from 'node:child_process'
import { expect, type APIResponse, type Browser, type BrowserContext, type Page, type Request, type Response, type Route, type TestInfo } from '@playwright/test'
import { signIn, type Credential } from '../e2e/fixtures'
import type { Driver005Detail, Driver005Result, Driver005Task } from '../../frontend/src/driver005Api'

export const BASE = '/api/v2/tms/driver/tasks'
export const PROTOCOL = 'NON_FORMAL_005'
export type Body = Record<string, unknown>
export interface Actor extends Credential { id: string }
export interface Cohort {
  admin: Actor; dispatcher: Actor; driver: Actor; otherDriver: Actor
  assignmentId: string; taskId: string; generation: number
  exceptionId?: string; requestId?: string; caseVersion?: number
}
interface Project { normal: Cohort; conflict: Cohort; exception: Cohort }
interface Fixture { protocol: typeof PROTOCOL; baseUrl: string; projects: Record<string, Project> }
export interface Envelope<T = unknown> { protocol: string; code: string; message: string; timestamp: string; data: T }
export interface Reply<T = unknown> { status: number; body: Envelope<T>; originalJson: string; replayed: string | null }
interface Captured { schema: string; status: number; method: string; path: string; value: unknown; headers?: Record<string, string>; deliveredToClient?: boolean }
const OWNED = '/tmp/xk-lg-prd-005-owned'
const MAX_JSON = 2 * 1024 * 1024
const UUID = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i
const privateFailure = 'The explicit private005 fixture or input inventory is unavailable.'
const CAPTURE_TIMEOUT = 5_000
async function bounded<T>(operation: Promise<T>, label: string, milliseconds = CAPTURE_TIMEOUT): Promise<T> {
  let timer: ReturnType<typeof setTimeout> | undefined
  try {
    return await Promise.race([operation, new Promise<never>((_accept, reject) => {
      timer = setTimeout(() => reject(new Error(label)), milliseconds)
    })])
  } finally { if (timer) clearTimeout(timer) }
}
export async function responseText(response: Response): Promise<string> {
  return bounded(response.text(), 'The actual005 response body was not readable within the evidence bound.')
}
export async function responseJson<T>(response: Response): Promise<T> { return JSON.parse(await responseText(response)) as T }

function privatePath(value: string, mustExist = true) {
  if (!isAbsolute(value)) throw new Error(privateFailure)
  const path = resolve(value)
  if (!path.startsWith(OWNED + sep)) throw new Error(privateFailure)
  for (let part = path; part !== '/'; part = dirname(part)) {
    if (existsSync(part) && lstatSync(part).isSymbolicLink()) throw new Error(privateFailure)
  }
  const parent = lstatSync(dirname(path))
  if (!parent.isDirectory() || (parent.mode & 0o077) !== 0) throw new Error(privateFailure)
  if (mustExist || existsSync(path)) {
    const file = lstatSync(path)
    if (!file.isFile() || (file.mode & 0o077) !== 0) throw new Error(privateFailure)
  }
  return path
}
export function projectFixture(info: TestInfo): Project {
  try {
    const path = privatePath(process.env.LG_005_BROWSER_FIXTURE_PATH ?? `${OWNED}/browser-fixture.json`)
    const value = JSON.parse(readFileSync(path, 'utf8')) as Fixture
    if (value.protocol !== PROTOCOL || new URL(value.baseUrl).origin !== new URL(String(info.project.use.baseURL)).origin) throw new Error(privateFailure)
    const project = value.projects[info.project.name]
    if (!project) throw new Error(privateFailure)
    for (const name of ['normal', 'conflict', 'exception'] as const) {
      const cohort = project[name]
      if (!cohort || !UUID.test(cohort.assignmentId) || !UUID.test(cohort.taskId) || cohort.generation !== 1) throw new Error(privateFailure)
      for (const role of ['admin', 'dispatcher', 'driver', 'otherDriver'] as const) {
        const account = cohort[role]
        if (!account || !UUID.test(account.id) || !account.username || !account.password) throw new Error(privateFailure)
      }
    }
    return project
  } catch { throw new Error(privateFailure) }
}
function secret(value: string | undefined) {
  if (typeof value !== 'string' || value.length < 8) return
  const path = privatePath(`${OWNED}/browser-secret-inventory.jsonl`, false)
  const fd = openSync(path, constants.O_WRONLY | constants.O_CREAT | constants.O_APPEND | constants.O_NOFOLLOW, 0o600)
  try {
    const state = fstatSync(fd)
    if (!state.isFile() || state.uid !== process.getuid?.() || (state.mode & 0o077) !== 0) throw new Error(privateFailure)
    writeFileSync(fd, JSON.stringify({ kind: 'temporary005-browser-value', password: value }) + '\n')
    fchmodSync(fd, 0o600); fsyncSync(fd)
  } finally { closeSync(fd) }
}
function registerHeaders(headers: Record<string, string>) {
  for (const [name, value] of Object.entries(headers)) {
    if (name.toLowerCase().includes('csrf') || ['authorization', 'idempotency-key'].includes(name.toLowerCase())) secret(value)
    if (name.toLowerCase() === 'cookie') {
      secret(value)
      for (const entry of value.split(';')) secret(entry.slice(entry.indexOf('=') + 1).trim())
    }
  }
}
function safeHeaders(response: Response | { headers(): Record<string, string> }) {
  const headers = response.headers()
  const values: Record<string, string> = {}
  for (const [key, name] of [['engineeringProtocol', 'x-engineering-protocol'], ['replayed', 'idempotency-replayed'],
    ['cacheControl', 'cache-control'], ['nosniff', 'x-content-type-options']] as const) {
    if (headers[name] !== undefined) values[key] = headers[name]
  }
  return values
}
function schema(method: string, path: string, status: number) {
  if (!path.startsWith(BASE)) return null
  if (status >= 400) return 'Driver005ErrorEnvelope'
  if (path.endsWith('/content')) return null
  if (method === 'POST') return 'Driver005ResultEnvelope'
  if (method === 'GET' && path === BASE) return 'Driver005TaskListEnvelope'
  if (method === 'GET' && new RegExp(`^${BASE}/[0-9a-f-]{36}$`, 'i').test(path)) return 'Driver005DetailEnvelope'
  return null
}

/** Only original permitted response bodies. Authentication data and request content are never retained. */
export class Collector {
  readonly json: Captured[] = []
  readonly binary: Body[] = []
  readonly notCaptured: Body[] = []
  private readonly pages = new Set<Page>()
  private readonly pending = new Set<Promise<void>>()
  private readonly upstream = new WeakMap<Request, { record: Captured; sha256: string }>()
  private inventoryFailure = false
  private evidenceFailure = false
  private readonly request = (request: Request) => {
    const work = (async () => {
      let headers: Record<string, string>
      try {
        if (new URL(request.url()).protocol !== 'https:') return
        headers = await bounded(request.allHeaders(), '005 request-header inventory timeout')
      } catch { this.inventoryFailure = true; return }
      try { registerHeaders(headers) }
      catch { this.inventoryFailure = true /* Never surface the private value in diagnostics. */ }
    })()
    this.keep(work)
  }
  private readonly response = (response: Response) => {
    const work = (async () => {
      const path = new URL(response.url()).pathname, method = response.request().method(), status = response.status()
      if (path === '/api/v1/auth/csrf') {
        try {
          const value = await bounded(response.json(), '005 private CSRF inventory timeout')
          if (status === 200 && (typeof value?.data?.token !== 'string' || value.data.token.length < 8)) this.inventoryFailure = true
          else secret(value?.data?.token)
        } catch { this.inventoryFailure = true /* Missing original token coverage refuses publication. */ }
        return
      }
      if (!path.startsWith(BASE)) return
      try {
        const upstream = this.upstream.get(response.request())
        if (upstream) {
          const bytes = await bounded(response.body(), '005 browser response body timeout')
          if (createHash('sha256').update(bytes).digest('hex') !== upstream.sha256) {
            this.evidenceFailure = true
            this.notCaptured.push({ method, path, status, reason: 'UPSTREAM_BROWSER_BYTES_MISMATCH' })
          } else upstream.record.deliveredToClient = true
          return
        }
        if (path.endsWith('/content') && status === 200) {
          const bytes = await bounded(response.body(), '005 binary response body timeout'), headers = response.headers()
          this.binary.push({ status, path, contentType: headers['content-type'], byteSize: bytes.length,
            sha256: createHash('sha256').update(bytes).digest('hex'), cacheControl: headers['cache-control'], nosniff: headers['x-content-type-options'] })
        } else {
          const selected = schema(method, path, status)
          if (!selected) return
          const raw = await bounded(response.body(), '005 JSON response body timeout')
          if (raw.length > MAX_JSON) throw new Error('Response exceeds capture bounds')
          this.json.push({ schema: selected, status, method, path, value: JSON.parse(raw.toString('utf8')), headers: safeHeaders(response), deliveredToClient: true })
        }
      } catch { this.notCaptured.push({ method, path, status, reason: 'UNREADABLE_BODY_NOT_INVENTED' }) }
    })()
    this.keep(work)
  }
  private keep(work: Promise<void>) { this.pending.add(work); void work.then(() => this.pending.delete(work), () => this.pending.delete(work)) }
  watch(page: Page) { if (!this.pages.has(page)) { this.pages.add(page); page.on('request', this.request); page.on('response', this.response) } }
  recordUndelivered(path: string, status: number, raw: string, headers: Record<string, string>) {
    const selected = schema('POST', path, status)
    if (!selected || Buffer.byteLength(raw) > MAX_JSON) throw new Error('Invalid controlled upstream response')
    this.json.push({ schema: selected, status, method: 'POST', path, value: JSON.parse(raw), headers, deliveredToClient: false })
  }
  async recordActualUpstream(request: Request, response: APIResponse) {
    const path = new URL(request.url()).pathname, status = response.status(), method = request.method()
    const selected = schema(method, path, status)
    if (!selected) throw new Error('The actual005 upstream response cannot be classified safely')
    let raw: Buffer, value: unknown
    try {
      raw = await bounded(response.body(), '005 actual upstream body timeout')
      if (raw.length > MAX_JSON) throw new Error('The actual005 upstream response exceeds the evidence bound')
      value = JSON.parse(raw.toString('utf8'))
    } catch {
      this.notCaptured.push({ method, path, status, reason: 'UNREADABLE_BODY_NOT_INVENTED', observation: 'ACTUAL_UPSTREAM', partialBytesAvailable: false })
      throw new Error('The actual005 upstream body could not be preserved within its evidence bound')
    }
    const record: Captured = { schema: selected, status, method, path, value, headers: safeHeaders(response) }
    // One server response, observed at the proxy. Full browser delivery is only
    // claimed if its independently bounded bytes can also be read and matched.
    this.json.push(record)
    this.upstream.set(request, { record, sha256: createHash('sha256').update(raw).digest('hex') })
  }
  async save(info: TestInfo) {
    for (const page of this.pages) { page.off('request', this.request); page.off('response', this.response) }
    let drainTimedOut = false, closeTimedOut = false
    try { await bounded(Promise.allSettled([...this.pending]), '005 evidence drain timeout', 6_000) }
    catch { drainTimedOut = true }
    const contexts = [...new Set([...this.pages].map(page => page.context()))]
    try {
      const results = await bounded(Promise.allSettled(contexts.map(context => context.close())), '005 owned context close timeout')
      if (results.some(result => result.status === 'rejected')) this.evidenceFailure = true
    } catch { closeTimedOut = true; this.evidenceFailure = true }
    try { await bounded(Promise.allSettled([...this.pending]), '005 final evidence drain timeout', 2_000) }
    catch { drainTimedOut = true }
    const remainingWork = this.pending.size
    if (remainingWork) this.inventoryFailure = true
    writeFileSync(info.outputPath('driver005-http-responses.json'), JSON.stringify(this.json, null, 2) + '\n')
    if (this.binary.length) writeFileSync(info.outputPath('driver005-private-photo-proofs.json'), JSON.stringify(this.binary, null, 2) + '\n')
    writeFileSync(info.outputPath('driver005-capture-summary.json'), JSON.stringify({ jsonRecords: this.json.length, binaryReadRecords: this.binary.length, binaryReadScope: this.binary.length ? 'ACTUAL_RESPONSE_BYTES_HASHED' : 'NOT_RUN_IN_THIS_CASE', notCaptured: this.notCaptured.length,
      privateInputInventoryCoverage: this.inventoryFailure ? 'FAILED_PUBLICATION_REFUSED' : 'OBSERVED_HTTPS_HEADERS_AND_CSRF_RECORDED_PRIVATELY',
      drainTimedOut, ownedContextCloseTimedOut: closeTimedOut, remainingCaptureWork: remainingWork }) + '\n')
    writeFileSync(info.outputPath('driver005-not-captured.json'), JSON.stringify(this.notCaptured, null, 2) + '\n')
    if (this.inventoryFailure) throw new Error('Private005 input inventory coverage failed; artifact publication is refused.')
    if (this.evidenceFailure) throw new Error('005 evidence/context completion could not be attested; preserve the original failures.')
  }
}
export async function contextFor(browser: Browser, info: TestInfo, collector: Collector): Promise<BrowserContext> {
  const use = info.project.use
  const context = await browser.newContext({ baseURL: use.baseURL, ignoreHTTPSErrors: true,
    viewport: use.viewport, screen: use.screen, deviceScaleFactor: use.deviceScaleFactor,
    isMobile: use.isMobile, hasTouch: use.hasTouch, userAgent: use.userAgent })
  context.on('page', page => collector.watch(page))
  return context
}
export async function browserRuntime(browser: Browser, page: Page, info: TestInfo) {
  const playwright = JSON.parse(readFileSync(new URL('../../node_modules/@playwright/test/package.json', import.meta.url), 'utf8')).version
  const actual = await page.evaluate(() => ({ userAgent: navigator.userAgent, devicePixelRatio: window.devicePixelRatio }))
  await info.attach('driver005-browser-runtime', { contentType: 'application/json', body: Buffer.from(JSON.stringify({
    node: process.version, nodeOpenSsl: process.versions.openssl, playwright, chromium: browser.version(),
    project: info.project.name, viewport: page.viewportSize(), ...actual,
    phoneScope: info.project.name === 'mobile-chromium' ? 'Pixel7 Chromium emulation, not a physical phone' : 'desktop Chromium',
    configuredHeadless: info.project.use.headless, networkScope: 'Owned loopback HTTPS gateway and real isolated backend only',
  })) })
}
export async function enter(page: Page, actor: Actor, driver: boolean | 'session' = true) {
  secret(actor.password)
  await page.goto('/__005__/')
  await signIn(page, actor)
  await expect(page.getByRole('button', { name: '登出', exact: true })).toBeVisible()
  if (driver === true) await expect(page.getByRole('heading', { name: '我的司機任務', exact: true })).toBeVisible()
  else if (driver === false) await expect(page.getByRole('heading', { name: '此入口僅限司機本人', exact: true })).toBeVisible()
  for (const cookie of await page.context().cookies()) secret(cookie.value)
}
export async function api<T = unknown>(page: Page, path: string, method = 'GET', body?: unknown,
  options: { key?: string; csrf?: boolean; raw?: string } = {}): Promise<Reply<T>> {
  return page.evaluate(async ({ path, method, body, options }) => {
    const headers: Record<string, string> = { Accept: 'application/json' }
    if (method !== 'GET') {
      if (options.csrf !== false) {
        const csrf = (await (await fetch('/api/v1/auth/csrf', { credentials: 'same-origin', cache: 'no-store' })).json()).data
        headers[csrf.headerName] = csrf.token
      }
      headers['Content-Type'] = 'application/json'; headers['Idempotency-Key'] = options.key ?? crypto.randomUUID()
    }
    const response = await fetch(path, { method, credentials: 'same-origin', cache: 'no-store', headers,
      ...(options.raw !== undefined ? { body: options.raw } : body === undefined ? {} : { body: JSON.stringify(body) }) })
    const originalJson = await response.text()
    return { status: response.status, body: JSON.parse(originalJson), originalJson,
      replayed: response.headers.get('Idempotency-Replayed') }
  }, { path, method, body, options })
}
export function success<T>(reply: Reply<T>) {
  expect(reply.status).toBe(200); expect(reply.body.protocol).toBe(PROTOCOL); expect(reply.body.code).toBe('0000')
  expect(Object.keys(reply.body).sort()).toEqual(['code', 'data', 'message', 'protocol', 'timestamp'])
  return reply.body.data
}
export async function chooseTask(page: Page, assignmentId: string) {
  const tasks = success(await api<Driver005Task[]>(page, BASE))
  const selected = tasks.find(value => value.assignmentId === assignmentId)
  expect(Boolean(selected)).toBe(true)
  await page.getByRole('button').filter({ hasText: selected!.taskNo }).click()
  await expect(page.getByTestId('driver005-task-detail')).toBeVisible()
  return selected!
}
export async function state(page: Page, phase: string, version: number) {
  await expect(page.getByTestId('driver005-current-phase')).toHaveAttribute('data-phase', phase)
  await expect(page.getByTestId('driver005-current-phase')).toHaveAttribute('data-version', String(version))
}
export async function detail(page: Page, assignment: string): Promise<Driver005Detail> { return success(await api<Driver005Detail>(page, `${BASE}/${assignment}`)) }
export async function confirm(page: Page, label: string, assignmentId: string, suffix: string, status = 200) {
  await page.getByRole('button', { name: label, exact: true }).click()
  await expect(page.getByTestId('driver005-operation-review')).toBeVisible()
  const next = page.waitForResponse(value => value.request().method() === 'POST' && new URL(value.url()).pathname === `${BASE}/${assignmentId}/${suffix}`)
  await page.getByRole('button', { name: '確認送出', exact: true }).click()
  const response = await next
  expect(response.status()).toBe(status)
  const raw = await responseText(response)
  return { response, body: JSON.parse(raw) as Envelope<Driver005Result>, raw }
}
export async function confirmStatus(page: Page, label: string, assignmentId: string, suffix: string, status: number) {
  await page.getByRole('button', { name: label, exact: true }).click()
  await expect(page.getByTestId('driver005-operation-review')).toBeVisible()
  const next = page.waitForResponse(value => value.request().method() === 'POST' && new URL(value.url()).pathname === `${BASE}/${assignmentId}/${suffix}`, { timeout: 15_000 })
  await page.getByRole('button', { name: '確認送出', exact: true }).click()
  expect((await next).status()).toBe(status)
}
export async function actualRefusal(route: Route, collector: Collector, headers: Record<string, string>, status: number) {
  try {
    const actual = await route.fetch({ headers, maxRetries: 0, timeout: 15_000 })
    await collector.recordActualUpstream(route.request(), actual)
    expect(actual.status()).toBe(status)
    await route.fulfill({ response: actual })
  } catch (failure) { await route.abort('failed').catch(() => undefined); throw failure }
}
export async function requestHeaders(request: Request) { return bounded(request.allHeaders(), '005 controlled request-header timeout') }
export async function screenshot(page: Page, info: TestInfo, name: string) {
  await expect(page.getByTestId('driver005-workbench')).toBeVisible()
  await expect(page.locator('input[type=password]')).toHaveCount(0)
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true)
  await page.screenshot({ path: info.outputPath(name), fullPage: true })
}
export async function assertControls(page: Page) {
  for (const control of await page.getByRole('button').all()) {
    if (await control.isVisible()) { const box = await control.boundingBox(); expect(Boolean(box && box.height >= 44)).toBe(true) }
  }
}

export function png(width = 2, height = 2, seed = 7): Buffer {
  let random = seed >>> 0
  const rows = Buffer.alloc((width * 3 + 1) * height)
  for (let row = 0; row < height; row++) {
    const start = row * (width * 3 + 1); rows[start] = 0
    for (let index = 1; index <= width * 3; index++) { random ^= random << 13; random ^= random >>> 17; random ^= random << 5; rows[start + index] = random & 255 }
  }
  const chunk = (name: string, data: Buffer) => {
    const type = Buffer.from(name), output = Buffer.alloc(data.length + 12)
    output.writeUInt32BE(data.length); type.copy(output, 4); data.copy(output, 8)
    let crc = 0xffffffff
    for (const value of Buffer.concat([type, data])) { crc ^= value; for (let bit = 0; bit < 8; bit++) crc = crc >>> 1 ^ (crc & 1 ? 0xedb88320 : 0) }
    output.writeUInt32BE((crc ^ 0xffffffff) >>> 0, data.length + 8); return output
  }
  const header = Buffer.alloc(13); header.writeUInt32BE(width); header.writeUInt32BE(height, 4); header[8] = 8; header[9] = 2
  return Buffer.concat([Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]), chunk('IHDR', header), chunk('IDAT', deflateSync(rows)), chunk('IEND', Buffer.alloc(0))])
}
export async function preparePhoto(page: Page, label: string, bytes: Buffer) {
  await page.getByLabel(`選擇${label}照片`, { exact: true }).setInputFiles({ name: `synthetic-${label}.png`, mimeType: 'image/png', buffer: bytes })
  await expect(page.getByRole('button', { name: `準備上傳${label}照片`, exact: true })).toBeEnabled()
  await page.getByRole('button', { name: `準備上傳${label}照片`, exact: true }).click()
  await expect(page.getByTestId('driver005-operation-review')).toBeVisible()
}

export async function loseCommittedPhoto(page: Page, assignment: string, collector: Collector) {
  const path = `${BASE}/${assignment}/photos`
  let attempts = 0, firstKey = '', firstBytes: Buffer | undefined, identical = false
  let yes!: (value: { raw: string; body: Envelope<Driver005Result> }) => void, no!: (failure: Error) => void
  const committed = new Promise<{ raw: string; body: Envelope<Driver005Result> }>((accept, reject) => { yes = accept; no = reject })
  void committed.catch(() => undefined)
  const handler = async (route: Route) => {
    try {
      const request = route.request()
      if (request.method() !== 'POST' || new URL(request.url()).pathname !== path) { await route.continue(); return }
      attempts++
      const headers = await request.allHeaders(), bytes = request.postDataBuffer() ?? Buffer.alloc(0)
      registerHeaders(headers)
      if (attempts === 1) {
        firstKey = headers['idempotency-key'] ?? ''; firstBytes = bytes
        if (!firstKey || bytes.length < 1 || bytes.length > 5 * 1024 * 1024) throw new Error('Invalid controlled photo request')
        const upstream = await route.fetch({ maxRetries: 0, timeout: 45_000 }), raw = await upstream.text()
        if (upstream.status() !== 200) { await route.fulfill({ response: upstream }); no(new Error('The actual photo request did not commit successfully')); return }
        const body = JSON.parse(raw) as Envelope<Driver005Result>
        if (body.protocol !== PROTOCOL || body.code !== '0000' || !body.data.photo) throw new Error('Invalid actual photo success')
        collector.recordUndelivered(path, 200, raw, safeHeaders(upstream))
        yes({ raw, body }); await route.abort('connectionfailed')
      } else {
        identical = Boolean(firstKey && headers['idempotency-key'] === firstKey && firstBytes?.equals(bytes))
        await route.continue()
      }
    } catch { no(new Error('The controlled original photo request could not be observed safely')); await route.abort('failed').catch(() => undefined) }
  }
  const matches = (url: URL) => url.pathname === path
  await page.route(matches, handler)
  return { committed, attempts: () => attempts, identical: () => identical,
    dispose: async () => { await page.unroute(matches, handler); firstBytes = undefined; firstKey = '' } }
}
export function databaseProof(assignment: string, mode: 'pending' | 'unresolved' | 'departed', info: TestInfo, name: string) {
  if (!UUID.test(assignment)) throw new Error('Invalid owned assignment identity')
  const helper = fileURLToPath(new URL('./read-db-proof.py', import.meta.url))
  const output = info.outputPath(name)
  execFileSync('python3', [helper, '--assignment', assignment, '--mode', mode, '--output', output], { stdio: ['ignore', 'pipe', 'pipe'] })
  const report = JSON.parse(readFileSync(`${output}.json`, 'utf8')) as Body
  expect(report.result).toBe('PASS')
  return report
}

interface RestartHandoff {
  version: 1; protocol: typeof PROTOCOL; project: string; credential: Actor
  assignmentId: string; taskId: string; path: string; body: string; key: string; originalJson: string
  photos: { id: string; sha256: string; byteSize: number; contentType: string }[]
  database: Body
}
function handoffPath(info: TestInfo) {
  const name = info.project.name
  if (!['chromium', 'mobile-chromium'].includes(name)) throw new Error(privateFailure)
  const base = process.env.LG_005_BROWSER_HANDOFF_PREFIX ?? `${OWNED}/browser-restart`
  return privatePath(`${base}-${name}.json`, false)
}
export function saveRestart(info: TestInfo, value: Omit<RestartHandoff, 'version' | 'protocol' | 'project'>) {
  const path = handoffPath(info)
  if (existsSync(path)) throw new Error('A private restart handoff must never overwrite another batch')
  secret(value.credential.password); secret(value.key)
  const fd = openSync(path, constants.O_WRONLY | constants.O_CREAT | constants.O_EXCL | constants.O_NOFOLLOW, 0o600)
  try {
    writeFileSync(fd, JSON.stringify({ version: 1, protocol: PROTOCOL, project: info.project.name, ...value }) + '\n')
    fsyncSync(fd)
  } finally { closeSync(fd) }
}
export function restartHandoff(info: TestInfo): RestartHandoff {
  try {
    const path = handoffPath(info)
    if (!existsSync(path)) throw new Error(privateFailure)
    const value = JSON.parse(readFileSync(path, 'utf8')) as RestartHandoff
    if (value.version !== 1 || value.protocol !== PROTOCOL || value.project !== info.project.name || !UUID.test(value.assignmentId)
      || !UUID.test(value.taskId) || value.path !== `${BASE}/${value.assignmentId}/completion-submissions`
      || !value.credential?.password || !value.key || !value.body || !value.originalJson || !Array.isArray(value.photos)) throw new Error(privateFailure)
    secret(value.credential.password); secret(value.key)
    return value
  } catch { throw new Error('The private original005 restart handoff is unavailable; do not reconstruct historical requests.') }
}
