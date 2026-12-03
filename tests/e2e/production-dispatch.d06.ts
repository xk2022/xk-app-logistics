import { expect, test, type Page } from '@playwright/test'
import { D06Collector, RULE, POLICY, api, ok, denied, contextFor, enter, createActors, createBusiness,
  detail, choose, adopt, safeScreenshot, loseCommittedConfirmation, saveHandoff,
  type Approval, type Body, type Candidate, type Recommendations, type Result } from './d06-browser'

test.describe.configure({ retries: 0 })
const collectors = new Map<string, D06Collector>()
test.beforeEach(async ({ page }, info) => { const collector = new D06Collector(); collectors.set(info.testId, collector); collector.watch(page) })
test.afterEach(async ({}, info) => { const collector = collectors.get(info.testId); if (collector) await collector.save(info); collectors.delete(info.testId) })

async function response(page: Page, path: string, click: () => Promise<unknown>, status = 200) {
  const pending = page.waitForResponse(value => value.request().method() === 'POST' && new URL(value.url()).pathname === path)
  await click(); const value = await pending
  expect(value.status()).toBe(status)
  return { response: value, payload: await value.json() as Body, originalJson: await value.text() }
}
async function review(page: Page, kind: '指派' | '改派' | '撤派') {
  await page.getByRole('button', { name: `檢視${kind}確認`, exact: true }).click()
  await expect(page.getByRole('dialog', { name: `${kind}確認`, exact: true })).toBeVisible()
}
async function issue(page: Page, taskId: string) {
  await page.getByRole('button', { name: '檢視單次核准確認', exact: true }).click()
  await expect(page.getByRole('dialog', { name: '核准確認', exact: true })).toBeVisible()
  const path = `/api/v2/tms/tasks/${taskId}/dispatch-exceptions`
  const request = page.waitForRequest(value => value.method() === 'POST' && new URL(value.url()).pathname === path)
  const result = await response(page, path, () => page.getByRole('button', { name: '確認核准', exact: true }).click())
  const originalRequest = await request
  expect(result.payload.code).toBe('0000')
  const approval = result.payload.data as Approval
  expect(Object.keys(approval).sort()).toEqual(['approvalId', 'expiresAt', 'generation', 'policyVersion', 'taskId'])
  expect(approval.taskId).toBe(taskId); expect(approval.policyVersion).toBe(POLICY)
  const remaining = Date.parse(approval.expiresAt) - Date.now()
  expect(remaining > 0 && remaining <= 24 * 60 * 60 * 1000).toBe(true)
  await expect(page.getByLabel('例外核准識別（可空白）', { exact: true })).toHaveValue(approval.approvalId)
  return { ...result, approval, path, body: originalRequest.postData()!, key: (await originalRequest.allHeaders())['idempotency-key'] }
}
async function exactResult(value: Body, expected: Partial<Result>) {
  expect(Object.keys(value).sort()).toEqual(['assignmentId', 'generation', 'policyVersion', 'status', 'taskId'])
  for (const [key, expectedValue] of Object.entries(expected)) expect(value[key]).toBe(expectedValue)
  expect(value.policyVersion).toBe(POLICY)
  expect('source' in value || 'customer' in value || 'driver' in value || 'originalJson' in value).toBe(false)
}

test('D06 isolated manual workbench integrates recommendation, real approvals, atomic dispatch, conflict recovery and immutable history', async ({ page, browser }, info) => {
  test.setTimeout(600_000)
  const collector = collectors.get(info.testId)!
  const actors = await createActors(browser, info, collector)
  const contexts = await Promise.all([contextFor(browser, info, collector), contextFor(browser, info, collector), contextFor(browser, info, collector), contextFor(browser, info, collector)])
  try {
    const [adminPage, dispatcher, driverPage, anonymous] = await Promise.all(contexts.map(context => context.newPage()))
    await enter(page, actors.designated, true)
    const session = (await page.context().cookies()).find(value => value.name === 'XKSESSION')
    expect(Boolean(session?.secure && session.httpOnly && session.sameSite === 'Lax')).toBe(true)
    expect(await page.evaluate(() => document.cookie.includes('XKSESSION='))).toBe(false)
    await enter(adminPage, actors.admin)
    await enter(dispatcher, actors.dispatcher)
    const noDriverTaskRequests: string[] = []
    driverPage.on('request', value => { const path = new URL(value.url()).pathname; if (path.startsWith('/api/v2/tms/') || path.startsWith('/api/v1/tms/tasks')) noDriverTaskRequests.push(path) })
    await enter(driverPage, actors.driver, true)
    await expect(driverPage.locator('[data-d06-acceptance-workbench]')).toHaveCount(0)
    expect(noDriverTaskRequests).toHaveLength(0)
    await anonymous.goto('/__d06__/')

    const cohort = { ...await createBusiness(page, info, actors), actors }
    const path = `/api/v2/tms/tasks/${cohort.taskId}`
    await page.getByLabel('任務識別', { exact: true }).fill(cohort.taskId)
    await page.getByRole('button', { name: '載入任務', exact: true }).click()
    await expect(page.getByText('目前任務版本 0', { exact: true })).toBeVisible()
    const query = page.waitForResponse(value => value.request().method() === 'GET' && new URL(value.url()).pathname === `${path}/recommendations`)
    await page.getByRole('button', { name: '查詢推薦', exact: true }).click()
    const recommended = await query; expect(recommended.status()).toBe(200)
    const recommendations = (await recommended.json()).data as Recommendations
    expect(recommendations.generation).toBe(0); expect(recommendations.policyVersion).toBe(POLICY)
    expect(recommendations.candidates.length).toBeGreaterThan(0)
    const candidate: Candidate = recommendations.candidates[0]
    await page.getByRole('button', { name: `選取推薦 ${candidate.rank}`, exact: true }).click()
    await expect(page.getByLabel('司機識別', { exact: true })).toHaveValue(candidate.driverId)
    // The recommendation neither issues approval nor submits a command.
    expect((await detail(page, cohort.taskId)).task.generation).toBe(0)

    await choose(page, cohort.drivers.exception, cohort.mains[0], cohort.trailers[0])
    await page.getByLabel('操作原因', { exact: true }).fill('D06 合成主管單次核准')
    await page.getByLabel('例外規則（以逗號分隔）', { exact: true }).fill(RULE)
    const firstApproval = await issue(page, cohort.taskId)
    expect(firstApproval.approval.generation).toBe(0)
    const afterIssue = await detail(page, cohort.taskId)
    expect(afterIssue.task.generation).toBe(0); expect(afterIssue.current).toBeNull()
    saveHandoff({ version: 1, project: info.project.name, credential: actors.designated,
      path: firstApproval.path, body: firstApproval.body, key: firstApproval.key, originalJson: firstApproval.originalJson })

    await review(page, '指派')
    await safeScreenshot(page, info, 'd06-manual-confirmation.png')
    const loss = await loseCommittedConfirmation(page, `${path}/dispatch-confirmations`, cohort.taskId, collector)
    let first!: Result
    try {
      await page.getByRole('button', { name: '確認指派', exact: true }).click()
      const actual = await loss.committed
      first = actual.payload.data as Result
      await exactResult(first as unknown as Body, { taskId: cohort.taskId, generation: 1, status: 'ASSIGNED' })
      await expect(page.getByRole('heading', { name: '操作結果尚未確認', exact: true })).toBeVisible()
      expect(loss.attempts()).toBe(1)
      const actualCurrent = await detail(dispatcher, cohort.taskId)
      expect(actualCurrent.current!.id).toBe(first.assignmentId)
      expect(actualCurrent.current!.reservations).toHaveLength(3)
      expect(actualCurrent.current!.reservations.every(value => value.releasedAt === null)).toBe(true)
      await page.getByRole('button', { name: '以原請求重試', exact: true }).click()
      await expect(page.getByRole('button', { name: '以原請求重試', exact: true })).toBeEnabled()
      expect(loss.attempts()).toBe(2)
      // A real CSRF refusal must not automatically submit another command.
      await expect(page.getByRole('heading', { name: '操作結果尚未確認', exact: true })).toBeVisible()
      const retried = await response(page, `${path}/dispatch-confirmations`, () => page.getByRole('button', { name: '以原請求重試', exact: true }).click())
      expect(retried.response.headers()['idempotency-replayed']).toBe('true')
      expect(retried.originalJson).toBe(actual.originalJson)
      expect(loss.attempts()).toBe(3); expect(loss.matchesOriginal()).toBe(true)
    } finally { await loss.dispose() }
    await expect(page.getByRole('region', { name: '交易原始收據', exact: true })).toBeVisible()
    await adopt(page, 1)
    await safeScreenshot(page, info, 'd06-effective-resource-occupation.png')

    const mine = ok(await api<{ content: Body[] }>(driverPage, '/api/v1/tms/my-tasks?size=100'))
    expect(mine.content).toHaveLength(1); expect(mine.content[0].assignmentId).toBe(first!.assignmentId)
    expect('orderId' in mine.content[0] || 'customerName' in mine.content[0] || 'remark' in mine.content[0]).toBe(false)
    denied(await api(anonymous, `${path}/recommendations`), 401, 'E0401')
    denied(await api(driverPage, `${path}/recommendations`), 403, 'E0403')
    const invalidLimit = await api(page, `${path}/recommendations?limit=0`)
    denied(invalidLimit, 400, 'E0400', 'VALIDATION_ERROR')
    expect(Object.keys((invalidLimit.data as Body).fields as Body)).toContain('limit')
    const replacementBody = { expectedGeneration: 1, driverId: cohort.drivers.replacement.id,
      mainVehicleId: cohort.mains[2].id, trailerId: cohort.trailers[2].id, policyVersion: POLICY, ruleCodes: [RULE], reason: 'D06 非指定主管不得核准' }
    denied(await api(adminPage, `${path}/dispatch-exceptions`, 'POST', replacementBody), 403, 'HARNESS_FORBIDDEN', 'NOT_DESIGNATED_ADMIN')
    const staleBody = { expectedGeneration: 0, driverId: cohort.drivers.ordinary.id, mainVehicleId: cohort.mains[1].id,
      trailerId: cohort.trailers[1].id, policyVersion: POLICY, approvalId: null, reason: 'D06 stale request' }
    denied(await api(dispatcher, `/api/v2/tms/dispatches/${first!.assignmentId}/reassign`, 'POST', staleBody), 409, 'E1601', 'VERSION_CONFLICT')
    const missingCsrf = await api(dispatcher, `/api/v2/tms/dispatches/${first!.assignmentId}/reassign`, 'POST', { ...staleBody, expectedGeneration: 1 }, { csrf: false })
    denied(missingCsrf, 403, 'E0403')
    expect(missingCsrf.data).toBeNull()
    const unchangedAfterCsrf = await detail(page, cohort.taskId)
    expect(unchangedAfterCsrf.task.generation).toBe(1)
    expect(unchangedAfterCsrf.current!.id).toBe(first!.assignmentId)
    denied(await api(dispatcher, `/api/v2/tms/tasks/${cohort.otherTaskId}/dispatch-confirmations`, 'POST', {
      expectedGeneration: 0, driverId: cohort.drivers.ordinary.id, mainVehicleId: cohort.mains[0].id,
      trailerId: cohort.trailers[1].id, policyVersion: POLICY, approvalId: null,
    }), 409, 'E1602', 'RESOURCE_OCCUPIED')
    expect((await detail(page, cohort.otherTaskId)).task.generation).toBe(0)
    denied(await api(page, firstApproval.path, 'POST', { ...JSON.parse(firstApproval.body), reason: 'D06 changed intent' }, { key: firstApproval.key }), 409, 'E1607', 'IDEMPOTENCY_KEY_REUSED')
    const approvalReplay = await api<Approval>(page, firstApproval.path, 'POST', undefined, { key: firstApproval.key, raw: firstApproval.body })
    ok(approvalReplay); expect(approvalReplay.replayed).toBe('true'); expect(approvalReplay.originalJson).toBe(firstApproval.originalJson)

    // Hold the real UI's frozen generation1 intent while a distinct actor commits
    // generation2. The browser's later real409 must preserve its original input.
    const rawReason = '  D06 e\u0301 原改派原因保留  '
    await choose(page, cohort.drivers.ordinary, cohort.mains[1], cohort.trailers[1])
    await page.getByLabel('操作原因', { exact: true }).fill(rawReason)
    await review(page, '改派')
    const ordinary = ok(await api<Result>(dispatcher, `/api/v2/tms/dispatches/${first!.assignmentId}/reassign`, 'POST', { ...staleBody, expectedGeneration: 1 }))
    expect(ordinary.generation).toBe(2)
    const conflict = await response(page, `/api/v2/tms/dispatches/${first!.assignmentId}/reassign`, () => page.getByRole('button', { name: '確認改派', exact: true }).click(), 409)
    expect(conflict.payload.code).toBe('E1601'); expect((conflict.payload.data as Body).reason).toBe('VERSION_CONFLICT')
    await expect(page.getByLabel('操作原因', { exact: true })).toHaveValue(rawReason)
    await expect(page.getByText('目前任務版本 1', { exact: true })).toBeVisible()
    await adopt(page, 2)
    expect(ok(await api<{ content: unknown[] }>(driverPage, '/api/v1/tms/my-tasks?size=100')).content).toHaveLength(0)

    await choose(page, cohort.drivers.replacement, cohort.mains[2], cohort.trailers[2])
    await page.getByLabel('操作原因', { exact: true }).fill('D06 replacement approval and manual reassignment')
    const nextApproval = await issue(page, cohort.taskId)
    expect(nextApproval.approval.generation).toBe(2)
    expect(nextApproval.approval.approvalId === firstApproval.approval.approvalId).toBe(false)
    await review(page, '改派')
    const changed = await response(page, `/api/v2/tms/dispatches/${ordinary.assignmentId}/reassign`, () => page.getByRole('button', { name: '確認改派', exact: true }).click())
    expect(changed.payload.code).toBe('0000')
    const current = changed.payload.data as Result
    await exactResult(current as unknown as Body, { taskId: cohort.taskId, generation: 3, status: 'ASSIGNED' })
    await adopt(page, 3)
    await page.getByLabel('操作原因', { exact: true }).fill('D06 合成出發前撤派保留歷史')
    await review(page, '撤派')
    const revoked = await response(page, `/api/v2/tms/dispatches/${current.assignmentId}/revoke`, () => page.getByRole('button', { name: '確認撤派', exact: true }).click())
    await exactResult(revoked.payload.data as Body, { assignmentId: current.assignmentId, taskId: cohort.taskId, generation: 4, status: 'REVOKED' })
    await adopt(page, 4)
    const terminal = await detail(page, cohort.taskId)
    expect(terminal.current).toBeNull(); expect(terminal.task.generation).toBe(4); expect(terminal.history.totalElements).toBe(3)
    expect(terminal.history.content.every(value => value.reservations.every(item => item.releasedAt !== null))).toBe(true)
    expect(terminal.history.content.map(value => value.status).sort()).toEqual(['REVOKED', 'SUPERSEDED', 'SUPERSEDED'])
    denied(await api(page, `/api/v1/tms/tasks/${cohort.taskId}/dispatch`, 'POST', {
      expectedGeneration: 4, driverId: cohort.drivers.ordinary.id, mainVehicleId: cohort.mains[1].id, trailerId: null,
    }), 409, 'E1609', 'PROTECTED_RELATION')
    await expect(page.getByRole('heading', { name: '不可變派工歷史', exact: true })).toBeVisible()
    await safeScreenshot(page, info, 'd06-revoked-immutable-history.png')
    const controls = page.getByRole('button', { name: /^(檢視.*確認|查詢推薦|重新讀取目前派工)$/ })
    for (const button of await controls.all()) {
      if (await button.isVisible()) { const box = await button.boundingBox(); expect(box && box.height >= 44).toBe(true) }
    }
    // These are observations of real HTTP/UI, not a database concurrency proof.
    await info.attach('d06-browser-observations', { contentType: 'application/json', body: Buffer.from(JSON.stringify({
      isolated: true, formalActivation: 'BLOCKED', recommendationWasNotAuthorization: true,
      lostResponseCommittedAtRealBackend: true, originalIntentSurvivedCsrf: true,
      realStaleGenerationPreservedInput: true, finalGeneration: 4, historyRecords: 3,
    })) })
    ok(await api(page, '/api/v1/auth/logout', 'POST'))
    ok(await api(adminPage, '/api/v1/auth/logout', 'POST'))
    ok(await api(dispatcher, '/api/v1/auth/logout', 'POST'))
    ok(await api(driverPage, '/api/v1/auth/logout', 'POST'))
  } finally { await Promise.all(contexts.map(value => value.close())) }
})
