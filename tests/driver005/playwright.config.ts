import { defineConfig, devices } from '@playwright/test'
import { constants, closeSync, existsSync, fsyncSync, lstatSync, mkdirSync, openSync, readFileSync, readdirSync, writeFileSync } from 'node:fs'
import { createHash, randomBytes } from 'node:crypto'
import { isAbsolute, resolve, sep } from 'node:path'
import { fileURLToPath } from 'node:url'

if (process.env.CI || process.env.GITHUB_ACTIONS) throw new Error('005 browser acceptance is a locally authorized isolated run only')
const baseURL = process.env.LG_005_BROWSER_BASE_URL ?? 'https://localhost:8444'
const target = new URL(baseURL)
if (target.protocol !== 'https:' || !['localhost', '127.0.0.1'].includes(target.hostname)
  || target.pathname !== '/' || target.username || target.password || target.search || target.hash) {
  throw new Error('005 browser acceptance requires owned loopback HTTPS')
}
const declared = process.env.LG_005_BROWSER_OUTPUT
if (!declared || !isAbsolute(declared)) throw new Error('A new explicit private browser output directory is required')
const output = resolve(declared)
const artifactRoot = '/workspace/artifacts/lg-prd-005-private'
if (!output.startsWith(artifactRoot + sep) || output === artifactRoot) throw new Error('Browser output must stay in the private005 artifact root')
for (let path = output; path !== '/'; path = resolve(path, '..')) {
  if (existsSync(path) && lstatSync(path).isSymbolicLink()) throw new Error('Symlink browser output is refused')
}
const phase = process.env.LG_005_BROWSER_PHASE ?? 'main'
if (phase !== 'main' && phase !== 'restart' && phase !== 'report') throw new Error('Unknown005 browser phase')
const sourceSha256 = createHash('sha256').update(readFileSync(fileURLToPath(import.meta.url))).digest('hex')
const markerPath = `${output}/.005-run-coordinator.json`
const nonceName = 'LG_005_BROWSER_RUN_NONCE'
function processIdentity(pid: number) {
  const directory = `/proc/${pid}`
  const raw = readFileSync(`${directory}/stat`, 'utf8'), fields = raw.slice(raw.lastIndexOf(')') + 2).trim().split(/\s+/)
  if (fields[0] === 'Z' || lstatSync(directory).uid !== process.getuid?.()) throw new Error('The005 run coordinator is unavailable')
  process.kill(pid, 0)
  return fields[19]
}
const workerImport = /^\d+$/.test(process.env.TEST_WORKER_INDEX ?? '') && /^\d+$/.test(process.env.TEST_PARALLEL_INDEX ?? '')
if (!workerImport) {
  if (existsSync(output) && readdirSync(output).length !== 0) throw new Error('A prior browser batch must never be overwritten')
  mkdirSync(output, { recursive: true, mode: 0o700 })
  const nonce = randomBytes(32).toString('hex')
  const marker = { version: 1, runNonceSha256: createHash('sha256').update(nonce).digest('hex'),
    coordinatorPid: process.pid, coordinatorStartTicks: processIdentity(process.pid), configSha256: sourceSha256, output, phase }
  const fd = openSync(markerPath, constants.O_WRONLY | constants.O_CREAT | constants.O_EXCL | constants.O_NOFOLLOW, 0o600)
  try { writeFileSync(fd, JSON.stringify(marker) + '\n'); fsyncSync(fd) } finally { closeSync(fd) }
  process.env[nonceName] = nonce // Inherited by this run's workers; raw nonce is never an artifact.
} else {
  const nonce = process.env[nonceName]
  if (!nonce || !/^[0-9a-f]{64}$/.test(nonce) || !existsSync(markerPath)) throw new Error('The current005 coordinator proof is unavailable')
  const file = lstatSync(markerPath)
  if (!file.isFile() || file.isSymbolicLink() || file.uid !== process.getuid?.() || (file.mode & 0o077) !== 0) throw new Error('The005 coordinator marker must remain private and regular')
  const marker = JSON.parse(readFileSync(markerPath, 'utf8'))
  if (marker.version !== 1 || marker.output !== output || marker.phase !== phase || marker.configSha256 !== sourceSha256
    || marker.runNonceSha256 !== createHash('sha256').update(nonce).digest('hex')
    || !Number.isSafeInteger(marker.coordinatorPid) || marker.coordinatorPid < 1 || marker.coordinatorPid === process.pid
    || marker.coordinatorStartTicks !== processIdentity(marker.coordinatorPid)) throw new Error('Only this live005 coordinator may reuse its current batch')
}

export default defineConfig({
  testDir: fileURLToPath(new URL('.', import.meta.url)),
  testMatch: phase === 'restart' ? 'driver005-restart.spec.ts' : phase === 'report' ? 'driver005-report.spec.ts' : 'driver005.spec.ts',
  fullyParallel: false,
  retries: 0,
  workers: 1,
  timeout: 240_000,
  expect: { timeout: 15_000 },
  outputDir: `${output}/test-results`,
  reporter: [['list'], ['html', { open: 'never', outputFolder: `${output}/playwright-report` }],
    ['json', { outputFile: `${output}/results.json` }]],
  use: {
    baseURL,
    headless: true,
    ignoreHTTPSErrors: true, // Only the owned loopback DEV TLS origin above is permitted.
    trace: 'off',
    video: 'off',
    screenshot: 'off', // Only explicit post-login, private-data-safe screenshots are retained.
  },
  projects: [
    { name: 'chromium', use: { ...devices['Desktop Chrome'] } },
    { name: 'mobile-chromium', use: { ...devices['Pixel 7'] } },
  ],
})
