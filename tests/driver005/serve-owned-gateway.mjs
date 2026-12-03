/** Local, test-only TLS gateway. It never activates a policy or changes a backend response. */
import { createServer } from 'node:https'
import { request as httpRequest } from 'node:http'
import { createServer as createProbe } from 'node:net'
import { createReadStream, existsSync, lstatSync, readFileSync, realpathSync } from 'node:fs'
import { dirname, extname, isAbsolute, resolve, sep } from 'node:path'
import { fileURLToPath } from 'node:url'

if (process.env.CI || process.env.GITHUB_ACTIONS) throw new Error('The owned005 gateway is forbidden in CI')
const owned = '/tmp/xk-lg-prd-005-owned'
const expectedBuild = fileURLToPath(new URL('../../frontend/dist-driver-acceptance/', import.meta.url))
const build = resolve(expectedBuild)
const host = '127.0.0.1', port = 8444, upstreamHost = '127.0.0.1', upstreamPort = 18085
const canonical = `localhost:${port}`
function privateFile(name) {
  const value = resolve(name)
  if (!isAbsolute(name) || !value.startsWith(`${owned}/tls/`)) throw new Error('An explicit owned005 TLS file is required')
  for (let part = value; part !== '/'; part = dirname(part)) {
    if (existsSync(part) && lstatSync(part).isSymbolicLink()) throw new Error('Owned005 TLS symbolic links are refused')
  }
  const file = lstatSync(value), parent = lstatSync(dirname(value))
  if (!file.isFile() || (file.mode & 0o077) || !parent.isDirectory() || (parent.mode & 0o077)) throw new Error('Owned005 TLS inputs must remain private')
  return readFileSync(value)
}
if (!lstatSync(build).isDirectory() || realpathSync(build) !== build || !lstatSync(resolve(build, 'index.html')).isFile()) {
  throw new Error('The isolated005 build is required; source and normal product fallbacks are refused')
}
const provenance = JSON.parse(readFileSync(resolve(build, 'driver-acceptance-build.json'), 'utf8'))
if (provenance.entry !== 'driver-acceptance/main.tsx' || provenance.base !== '/__005__/' || !Array.isArray(provenance.modules)) {
  throw new Error('Unexpected isolated005 build provenance')
}
const tls = {
  cert: privateFile(process.env.LG_005_TRUST_CERT ?? `${owned}/tls/cert.pem`),
  key: privateFile(process.env.LG_005_TLS_KEY ?? `${owned}/tls/key.pem`),
  minVersion: 'TLSv1.2',
}
const types = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8', '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon',
  '.woff': 'font/woff', '.woff2': 'font/woff2' }
const hop = new Set(['connection', 'keep-alive', 'proxy-authenticate', 'proxy-authorization', 'te', 'trailer', 'transfer-encoding', 'upgrade'])
function finish(response, status) {
  if (response.headersSent) { response.destroy(); return }
  response.writeHead(status, { 'Content-Type': 'text/plain; charset=utf-8', 'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff' })
  response.end(status === 404 ? 'Not found' : status === 405 ? 'Method not allowed' : status === 502 ? 'Owned backend unavailable' : 'Request refused')
}
function proxy(request, response) {
  const headers = {}
  const connection = String(request.headers.connection ?? '').toLowerCase().split(',').map(value => value.trim())
  for (const [name, value] of Object.entries(request.headers)) {
    const lower = name.toLowerCase()
    if (hop.has(lower) || connection.includes(lower) || lower === 'host' || lower === 'forwarded' || lower.startsWith('x-forwarded-') || lower === 'x-real-ip') continue
    headers[name] = value
  }
  Object.assign(headers, { host: canonical, 'x-forwarded-proto': 'https', 'x-forwarded-host': canonical,
    'x-forwarded-port': String(port), 'x-forwarded-for': host, forwarded: `for=${host};proto=https;host="${canonical}"` })
  const actual = httpRequest({ hostname: upstreamHost, port: upstreamPort, path: request.url, method: request.method, headers, timeout: 120_000 }, original => {
    const permitted = {}
    for (const [name, value] of Object.entries(original.headers)) if (!hop.has(name.toLowerCase())) permitted[name] = value
    response.writeHead(original.statusCode ?? 502, permitted)
    original.on('error', () => response.destroy())
    original.pipe(response)
  })
  actual.on('error', () => finish(response, 502))
  actual.on('timeout', () => actual.destroy())
  request.on('aborted', () => actual.destroy())
  response.on('close', () => { if (!response.writableEnded) actual.destroy() })
  request.pipe(actual)
}
const server = createServer(tls, (request, response) => {
  try {
    if (!['localhost:8444', '127.0.0.1:8444'].includes(String(request.headers.host ?? ''))) { finish(response, 400); return }
    if (request.socket.remoteAddress !== host) { finish(response, 403); return }
    const url = new URL(request.url ?? '/', `https://${canonical}`)
    if (url.pathname === '/api' || url.pathname.startsWith('/api/')) { proxy(request, response); return }
    if (request.method !== 'GET' && request.method !== 'HEAD') { finish(response, 405); return }
    if (!url.pathname.startsWith('/__005__/')) { finish(response, 404); return }
    const relative = decodeURIComponent(url.pathname.slice('/__005__/'.length)) || 'index.html'
    if (relative.split('/').some(part => part === '..' || part.startsWith('.') || part.includes('\\')) || relative.includes('\0')) { finish(response, 404); return }
    const file = resolve(build, relative)
    if (!file.startsWith(build + sep) || !existsSync(file) || !lstatSync(file).isFile() || realpathSync(file) !== file) { finish(response, 404); return }
    const contentType = types[extname(file)]
    if (!contentType) { finish(response, 404); return }
    response.writeHead(200, { 'Content-Type': contentType, 'Content-Length': lstatSync(file).size,
      'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff', 'Referrer-Policy': 'no-referrer' })
    if (request.method === 'HEAD') response.end()
    else createReadStream(file).on('error', () => response.destroy()).pipe(response)
  } catch { finish(response, 400) }
})
server.requestTimeout = 120_000
server.headersTimeout = 30_000
server.on('clientError', (_error, socket) => socket.destroy())
server.on('tlsClientError', () => { /* Deliberately omit authentication material and request URLs. */ })
server.on('error', () => { console.error('Owned005 TLS gateway could not bind; no existing service was stopped.'); process.exitCode = 1 })
await new Promise((accept, reject) => {
  const probe = createProbe()
  probe.once('error', reject)
  probe.listen(port, host, () => probe.close(accept))
}).catch(() => { throw new Error('Owned005 gateway port is unavailable; do not stop another listener') })
server.listen(port, host, () => console.log(JSON.stringify({ state: 'LISTENING', protocol: 'NON_FORMAL_005',
  origin: `https://${canonical}`, backend: `http://${upstreamHost}:${upstreamPort}`, staticBase: '/__005__/', pid: process.pid,
  tlsMinimum: tls.minVersion, incomingForwardingHeaders: 'STRIPPED', responseBodies: 'STREAMED_UNCHANGED' })))
for (const signal of ['SIGINT', 'SIGTERM']) process.once(signal, () => server.close(() => process.exit(0)))
