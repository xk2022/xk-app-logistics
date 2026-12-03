import { expect, test, type Page } from '@playwright/test'
import { randomUUID } from 'node:crypto'
import { BASE, Collector, actualRefusal, api, assertControls, browserRuntime, chooseTask, confirm, confirmStatus, contextFor, databaseProof, detail, enter,
  loseCommittedPhoto, png, preparePhoto, projectFixture, saveRestart, screenshot, state, success,
  requestHeaders, responseJson, responseText, type Body, type Envelope } from './browser-support'
import type { Driver005Result } from '../../frontend/src/driver005Api'

test.describe.configure({ retries: 0 })
const collectors = new Map<string, Collector>()
test.beforeEach(async ({ page, browser }, info) => {
  const collector = new Collector(); collectors.set(info.testId, collector); collector.watch(page)
  await browserRuntime(browser, page, info)
})
test.afterEach(async ({}, info) => { const collector = collectors.get(info.testId); if (collector) await collector.save(info); collectors.delete(info.testId) })

async function retainPrivateUiForRefusal(page: Page) {
  await page.getByLabel('選擇異常照片', { exact: true }).setInputFiles({ name: 'synthetic-unsubmitted.png', mimeType: 'image/png', buffer: png(3, 3, 465) })
  await expect(page.getByRole('button', { name: '準備上傳異常照片', exact: true })).toBeEnabled()
  await page.getByRole('button', { name: '查看私有照片', exact: true }).first().click()
  const preview = page.getByAltText('本人私有出發照片', { exact: true })
  await expect(preview).toBeVisible()
  const retained = await preview.evaluate(element => {
    const source = element.getAttribute('src'), scope = globalThis as unknown as { __005PriorPreviewUrl?: string }
    scope.__005PriorPreviewUrl = source ?? undefined
    return Boolean(source?.startsWith('blob:'))
  })
  expect(retained).toBe(true)
}
async function revokedPrivatePreview(page: Page) {
  await expect.poll(async () => page.evaluate(async () => {
    const original = (globalThis as unknown as { __005PriorPreviewUrl?: string }).__005PriorPreviewUrl
    if (!original) return false
    try { await fetch(original); return false } catch { return true }
  }), { timeout: 5_000 }).toBe(true)
  await page.evaluate(() => { delete (globalThis as unknown as { __005PriorPreviewUrl?: string }).__005PriorPreviewUrl })
}

test('005 own-driver mobile-first lifecycle uses real private photos, original retry and pending submission without release', async ({ page, browser }, info) => {
  const cohort = projectFixture(info).normal, collector = collectors.get(info.testId)!
  await enter(page, cohort.driver)
  await chooseTask(page, cohort.assignmentId)
  await state(page, 'WAITING', 0)
  const accepted = await confirm(page, '接受這次派工', cohort.assignmentId, 'accept')
  expect(accepted.body.data.execution.acceptedAt !== null).toBe(true)
  await state(page, 'WAITING', 0)

  // The upstream request genuinely commits before its first browser reply is dropped.
  await preparePhoto(page, '出發', png())
  const lost = await loseCommittedPhoto(page, cohort.assignmentId, collector)
  try {
    await page.getByRole('button', { name: '確認送出', exact: true }).click()
    const original = await lost.committed
    await expect(page.getByTestId('driver005-unknown')).toBeVisible()
    await page.waitForTimeout(300) // Bounded observation: an unknown outcome must not auto-POST.
    expect(lost.attempts()).toBe(1)
    const pending = page.waitForResponse(value => value.request().method() === 'POST' && new URL(value.url()).pathname === `${BASE}/${cohort.assignmentId}/photos`)
    await page.getByRole('button', { name: '以原次內容重試', exact: true }).click()
    const replay = await pending
    expect(replay.status()).toBe(200); expect(replay.headers()['idempotency-replayed']).toBe('true')
    expect((await responseText(replay)) === original.raw).toBe(true)
    expect(lost.attempts()).toBe(2); expect(lost.identical()).toBe(true)
  } finally { await lost.dispose() }
  await expect(page.getByTestId('driver005-receipt')).toContainText('重送取得原次成功收據')
  await expect(page.getByLabel('出發照片 1', { exact: true })).toBeEnabled()
  await page.getByLabel('出發照片 1', { exact: true }).check()
  await page.getByRole('button', { name: '查看私有照片', exact: true }).first().click()
  await expect(page.getByAltText('本人私有出發照片', { exact: true })).toBeVisible()
  const beforeDeparture = await detail(page, cohort.assignmentId)
  expect(beforeDeparture.photos).toHaveLength(1)
  expect(beforeDeparture.photos[0].purpose).toBe('DEPARTURE')
  expect(beforeDeparture.photos[0].executionVersion).toBe(0)
  await screenshot(page, info, 'd005-departure-evidence.png')
  await confirm(page, '準備出發', cohort.assignmentId, 'depart')
  await state(page, 'DEPARTED', 1)
  await confirm(page, '開始運輸', cohort.assignmentId, 'progress')
  await state(page, 'IN_PROGRESS', 2)

  // Real Chromium upload throttling makes genuine XHR byte progress observable.
  // This changes transport rate only; the real backend validates/stores the bytes.
  await preparePhoto(page, '抵達', png(128, 128, 9182))
  const cdp = await page.context().newCDPSession(page)
  await cdp.send('Network.enable')
  await cdp.send('Network.emulateNetworkConditions', { offline: false, latency: 20, downloadThroughput: 1_048_576, uploadThroughput: 8192 })
  try {
    const pending = page.waitForResponse(value => value.request().method() === 'POST' && new URL(value.url()).pathname === `${BASE}/${cohort.assignmentId}/photos`)
    await page.getByRole('button', { name: '確認送出', exact: true }).click()
    const meter = page.getByRole('progressbar', { name: '照片實際傳送進度', exact: true })
    await expect(meter).toBeVisible()
    await expect.poll(async () => meter.evaluate(element => (element as HTMLProgressElement).value), { timeout: 10_000 }).toBeGreaterThan(0)
    const progress = await meter.evaluate((element) => ({ value: (element as HTMLProgressElement).value, max: (element as HTMLProgressElement).max }))
    expect(progress.value > 0 && progress.max > 0 && progress.value <= progress.max).toBe(true)
    const uploaded = await pending
    expect(uploaded.status()).toBe(200)
  } finally {
    await cdp.send('Network.emulateNetworkConditions', { offline: false, latency: 0, downloadThroughput: -1, uploadThroughput: -1 })
    await cdp.detach()
  }
  await expect(page.getByLabel('抵達照片 1', { exact: true })).toBeEnabled()
  await page.getByLabel('抵達照片 1', { exact: true }).check()
  await confirm(page, '準備回報抵達', cohort.assignmentId, 'arrive')
  await state(page, 'AWAITING_COMPLETION', 3)
  await screenshot(page, info, 'd005-arrival-ready.png')
  const submitted = await confirm(page, '準備提交完成', cohort.assignmentId, 'completion-submissions')
  expect(submitted.body.data.submission?.status).toBe('PENDING_ADMIN_CONFIRMATION')
  expect(submitted.body.data.execution.phase).toBe('AWAITING_COMPLETION')
  expect(submitted.body.data.execution.version).toBe(3)
  await expect(page.getByTestId('driver005-submission')).toBeVisible()
  await state(page, 'AWAITING_COMPLETION', 3)
  await expect(page.getByRole('button', { name: /釋放|結案|管理確認/ })).toHaveCount(0)
  await assertControls(page)
  await screenshot(page, info, 'd005-pending-admin.png')
  const current = await detail(page, cohort.assignmentId)
  const proof = databaseProof(cohort.assignmentId, 'pending', info, 'pending-database-proof')
  const request = submitted.response.request(), key = (await request.allHeaders())['idempotency-key'], raw = request.postData()
  expect(Boolean(key && raw)).toBe(true)
  saveRestart(info, { credential: cohort.driver, assignmentId: cohort.assignmentId, taskId: cohort.taskId,
    path: `${BASE}/${cohort.assignmentId}/completion-submissions`, body: raw!, key, originalJson: submitted.raw,
    photos: current.photos.map(({ id, sha256, byteSize, contentType }) => ({ id, sha256, byteSize, contentType })), database: proof })

  // Other roles never load the workbench, then receive real server refusals.
  for (const account of [cohort.admin, cohort.dispatcher]) {
    const context = await contextFor(browser, info, collector), other = await context.newPage()
    try {
      let taskQueries = 0
      other.on('request', value => { if (new URL(value.url()).pathname.startsWith(BASE)) taskQueries++ })
      await enter(other, account, false)
      expect(taskQueries).toBe(0); await expect(other.getByTestId('driver005-workbench')).toHaveCount(0)
      const refused = await api(other, `${BASE}/${cohort.assignmentId}`)
      expect(refused.status).toBe(403)
    } finally { await context.close() }
  }
  const strangerContext = await contextFor(browser, info, collector), stranger = await strangerContext.newPage()
  try {
    await enter(stranger, cohort.otherDriver, 'session')
    expect((await api(stranger, `${BASE}/${cohort.assignmentId}`)).status).toBe(404)
    const image = current.photos[0]
    const deniedPhoto = await stranger.evaluate(async (path) => {
      const response = await fetch(path, { credentials: 'same-origin' })
      await response.text() // Consume the actual denial before closing the context/capture stream.
      return response.status
    },
      `${BASE}/${cohort.assignmentId}/photos/${image.id}/content`)
    expect(deniedPhoto).toBe(404)
  } finally { await strangerContext.close() }
  await info.attach('driver005-normal-observations', { contentType: 'application/json', body: Buffer.from(JSON.stringify({
    formalActivation: 'BLOCKED', phoneScope: info.project.name === 'mobile-chromium' ? 'Pixel7 emulation; not physical UAT' : 'desktop browser',
    lostUploadCommittedAtRealBackend: true, exactManualRetryPreservedOriginalReceipt: true,
    uploadProgressWasActualXHRBytes: true, finalPhase: 'AWAITING_COMPLETION', finalVersion: 3,
    status: 'PENDING_ADMIN_CONFIRMATION', noDriverResourceReleaseOrOrderClosure: true,
  })) })
})

test('005 real CSRF refusal, stale execution version and unresolved supplement preserve own-driver privacy', async ({ page, browser }, info) => {
  const fixture = projectFixture(info), cohort = fixture.conflict, collector = collectors.get(info.testId)!
  await enter(page, cohort.driver)
  await chooseTask(page, cohort.assignmentId); await state(page, 'DEPARTED', 1)
  databaseProof(cohort.assignmentId, 'departed', info, 'conflict-before-database-proof')
  await retainPrivateUiForRefusal(page)
  const path = `${BASE}/${cohort.assignmentId}/progress`
  const matches = (url: URL) => url.pathname === path
  const csrfRefusal = async (route: import('@playwright/test').Route) => {
    const headers = { ...await requestHeaders(route.request()), 'x-csrf-token': randomUUID() }
    await actualRefusal(route, collector, headers, 403)
  }
  await page.route(matches, csrfRefusal)
  try { await confirmStatus(page, '開始運輸', cohort.assignmentId, 'progress', 403) }
  finally { if (!page.isClosed()) await page.unroute(matches, csrfRefusal) }
  await expect(page.getByTestId('driver005-workbench')).toHaveCount(0)
  await expect(page.getByTestId('driver005-task-detail')).toHaveCount(0)
  await expect(page.locator('input[type=file]')).toHaveCount(0)
  await expect(page.locator('img')).toHaveCount(0)
  await revokedPrivatePreview(page)
  await expect(page.getByRole('heading', { name: '請重新確認登入', exact: true })).toBeVisible()
  let posts = 0
  const count = (request: import('@playwright/test').Request) => { if (request.method() === 'POST' && new URL(request.url()).pathname.startsWith(BASE)) posts++ }
  page.on('request', count)
  await page.getByRole('button', { name: '重新確認登入狀態', exact: true }).click()
  await expect(page.getByRole('heading', { name: '我的司機任務', exact: true })).toBeVisible()
  expect(posts).toBe(0)
  await chooseTask(page, cohort.assignmentId); await state(page, 'DEPARTED', 1)
  await expect(page.getByRole('button', { name: '準備上傳異常照片', exact: true })).toBeDisabled()

  // A distinct actual command changes the server after the UI freezes version1.
  await page.getByRole('button', { name: '開始運輸', exact: true }).click()
  await expect(page.getByTestId('driver005-operation-review')).toBeVisible()
  const external = success(await api<Driver005Result>(page, path, 'POST', { expectedGeneration: cohort.generation, expectedExecutionVersion: 1 }))
  expect(external.execution.version).toBe(2)
  const failed = page.waitForResponse(value => value.request().method() === 'POST' && new URL(value.url()).pathname === path)
  await page.getByRole('button', { name: '確認送出', exact: true }).click()
  const failure = await failed
  expect(failure.status()).toBe(409)
  const rejected = await responseJson<Envelope<Body>>(failure)
  expect(rejected.data.reason).toBe('VERSION_CONFLICT')
  await state(page, 'DEPARTED', 1)
  await expect(page.getByTestId('driver005-operation-review')).toBeVisible()
  await page.getByRole('button', { name: '讀取最新任務', exact: true }).click()
  await expect(page.getByTestId('driver005-incoming')).toBeVisible()
  const beforeAdopt = posts
  await page.getByRole('button', { name: '採用目前狀態並清除原次操作', exact: true }).click()
  await page.getByRole('button', { name: '確認清除本機操作', exact: true }).click()
  await state(page, 'IN_PROGRESS', 2)
  expect(posts).toBe(beforeAdopt)
  page.off('request', count)

  // Real logout invalidates the server session; a later query clears private DOM.
  await retainPrivateUiForRefusal(page)
  expect((await api(page, '/api/v1/auth/logout', 'POST')).status).toBe(200)
  await page.getByRole('button', { name: '讀取最新任務', exact: true }).click()
  await expect(page.getByLabel('密碼', { exact: true })).toBeVisible()
  await expect(page.getByTestId('driver005-workbench')).toHaveCount(0)
  await expect(page.getByTestId('driver005-task-detail')).toHaveCount(0)
  await expect(page.locator('input[type=file]')).toHaveCount(0)
  await expect(page.locator('img')).toHaveCount(0)
  await revokedPrivatePreview(page)

  const context = await contextFor(browser, info, collector), own = await context.newPage(), blocked = fixture.exception
  try {
    await enter(own, blocked.driver); await chooseTask(own, blocked.assignmentId); await state(own, 'AWAITING_COMPLETION', 3)
    const before = await detail(own, blocked.assignmentId)
    const original = before.exceptions.find(value => value.id === blocked.exceptionId)
    expect(Boolean(original?.activeRequest)).toBe(true)
    await expect(own.getByRole('button', { name: '準備提交完成', exact: true })).toBeDisabled()
    const denied = await api<Body>(own, `${BASE}/${blocked.assignmentId}/completion-submissions`, 'POST', {
      expectedGeneration: blocked.generation, expectedExecutionVersion: 3,
    })
    expect(denied.status).toBe(409); expect(denied.body.data.reason).toBe('UNRESOLVED_EXCEPTIONS')
    await own.getByLabel('補件案件', { exact: true }).selectOption(blocked.exceptionId!)
    await own.getByLabel('補件原因', { exact: true }).fill('005 合成補件：提供現場狀態，不表示解除異常。')
    await preparePhoto(own, '補件', png(3, 3, 778))
    const upload = own.waitForResponse(value => value.request().method() === 'POST' && new URL(value.url()).pathname === `${BASE}/${blocked.assignmentId}/photos`)
    await own.getByRole('button', { name: '確認送出', exact: true }).click()
    expect((await upload).status()).toBe(200)
    await expect(own.getByLabel('補件照片 1', { exact: true })).toBeEnabled()
    await own.getByLabel('補件照片 1', { exact: true }).check()
    const supplement = await confirm(own, '準備提交補件', blocked.assignmentId, 'exception-supplements')
    expect(supplement.body.data.exception?.status).toBe('OPEN')
    expect(supplement.body.data.exception?.version).toBe(2)
    const after = await detail(own, blocked.assignmentId), recorded = after.exceptions.find(value => value.id === blocked.exceptionId)!
    expect(recorded.reason).toBe(original!.reason); expect(recorded.reportedAt).toBe(original!.reportedAt)
    expect(recorded.history.map(value => value.action)).toContain('SUPPLEMENT')
    await expect(own.getByRole('button', { name: '準備提交完成', exact: true })).toBeDisabled()
    databaseProof(blocked.assignmentId, 'unresolved', info, 'unresolved-after-supplement-database-proof')
    await screenshot(own, info, 'd005-unresolved-supplement.png')
  } finally { await context.close() }
  await info.attach('driver005-resilience-observations', { contentType: 'application/json', body: Buffer.from(JSON.stringify({
    csrfRefusalCameFromActualBackend: true, refusalErasedPrivateDomAndFileInputs: true,
    previouslyOpenedPrivateBlobRevokedAfter403And401: true, previouslyPreparedUnsubmittedPhotoNotRetainedAfterReverification: true,
    serverProgressWasAnExternalActualCommandNotDbConcurrencyProof: true, staleUiVersionWasRejected: true,
    adoptingObservationDidNotPost: true, realSessionLogoutErasedPrivateDom: true,
    supplementDidNotResolveCaseOrAllowSubmission: true, manager006Operations: 'NOT IMPLEMENTED',
  })) })
})
