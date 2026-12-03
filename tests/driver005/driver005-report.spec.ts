import { createHash } from 'node:crypto'
import { expect, test, type Page } from '@playwright/test'
import { BASE, Collector, api, browserRuntime, chooseTask, confirm, databaseProof, detail, enter,
  png, preparePhoto, projectFixture, responseJson, state, type Body, type Envelope } from './browser-support'
import type { Driver005Photo, Driver005Result } from '../../frontend/src/driver005Api'

async function upload(page: Page, assignment: string, label: string, seed: number): Promise<Driver005Photo> {
  const bytes = png(3, 3, seed)
  await preparePhoto(page, label, bytes)
  const received = page.waitForResponse(value => value.request().method() === 'POST' && new URL(value.url()).pathname === `${BASE}/${assignment}/photos`, { timeout: 15_000 })
  await page.getByRole('button', { name: '確認送出', exact: true }).click()
  const response = await received
  expect(response.status()).toBe(200)
  const result = await responseJson<Envelope<Driver005Result>>(response)
  expect(result.protocol).toBe('NON_FORMAL_005'); expect(result.code).toBe('0000')
  expect(Boolean(result.data.photo)).toBe(true)
  const photo = result.data.photo!
  expect(photo.sha256).toBe(createHash('sha256').update(bytes).digest('hex'))
  expect(photo.byteSize).toBe(bytes.length)
  await expect(page.getByLabel(`${label}照片 1`, { exact: true })).toBeEnabled()
  return photo
}

test('005 real driver exception form preserves new OPEN report reason photo audit and blocks completion', async ({ page, browser }, info) => {
  const collector = new Collector(); collector.watch(page)
  try {
    await browserRuntime(browser, page, info)
    // These are the untouched normal cohorts in the retry fixture, not either
    // original normal cohort whose completed submission is used for restart.
    const cohort = projectFixture(info).normal
    await enter(page, cohort.driver); await chooseTask(page, cohort.assignmentId); await state(page, 'WAITING', 0)
    await confirm(page, '接受這次派工', cohort.assignmentId, 'accept')
    await upload(page, cohort.assignmentId, '出發', 1001)
    await page.getByLabel('出發照片 1', { exact: true }).check()
    await confirm(page, '準備出發', cohort.assignmentId, 'depart'); await state(page, 'DEPARTED', 1)
    await confirm(page, '開始運輸', cohort.assignmentId, 'progress'); await state(page, 'IN_PROGRESS', 2)
    await upload(page, cohort.assignmentId, '抵達', 1002)
    await page.getByLabel('抵達照片 1', { exact: true }).check()
    await confirm(page, '準備回報抵達', cohort.assignmentId, 'arrive'); await state(page, 'AWAITING_COMPLETION', 3)
    await expect(page.getByRole('button', { name: '準備提交完成', exact: true })).toBeEnabled()
    await expect(page.getByRole('button', { name: '準備回報異常', exact: true })).toBeDisabled()

    const reason = '005 合成異常回報：現場狀態待確認，照片不表示解除異常或完成。'
    await page.getByLabel('異常原因', { exact: true }).fill(reason)
    const photo = await upload(page, cohort.assignmentId, '異常', 1003)
    expect(photo.assignmentId).toBe(cohort.assignmentId); expect(photo.taskId).toBe(cohort.taskId)
    expect(photo.generation).toBe(cohort.generation); expect(photo.executionVersion).toBe(3); expect(photo.purpose).toBe('EXCEPTION')
    await expect(page.getByLabel('異常原因', { exact: true })).toHaveValue(reason)
    await page.getByLabel('異常照片 1', { exact: true }).check()
    const recorded = await confirm(page, '準備回報異常', cohort.assignmentId, 'exceptions')
    const report = recorded.body.data.exception!, event = recorded.body.data.event!
    expect(Boolean(report && event)).toBe(true)
    expect(event.action).toBe('REPORT_EXCEPTION'); expect(event.exceptionId).toBe(report.id)
    expect(event.photoIds).toEqual([photo.id]); expect(event.toPhase).toBe('AWAITING_COMPLETION'); expect(event.toVersion).toBe(3)
    expect(report.status).toBe('OPEN'); expect(report.version).toBe(0); expect(report.reason).toBe(reason)
    expect(report.reportedAt).toBe(recorded.body.timestamp)
    expect(report.history).toHaveLength(1)
    expect(report.history[0].action).toBe('REPORT_EXCEPTION'); expect(report.history[0].reason).toBe(reason)
    expect(report.history[0].photoIds).toEqual([photo.id]); expect(report.history[0].occurredAt).toBe(report.reportedAt)
    const after = await detail(page, cohort.assignmentId)
    expect(after.exceptions).toHaveLength(1); expect(after.exceptions[0].id).toBe(report.id)
    expect(after.exceptions[0].reason).toBe(reason); expect(after.exceptions[0].reportedAt).toBe(report.reportedAt)
    expect(after.task.execution.submissionStatus).toBe('NOT_SUBMITTED'); expect(after.task.execution.submittedAt).toBeNull()
    await expect(page.getByRole('heading', { name: '異常與補件歷史', exact: true })).toBeVisible()
    await state(page, 'AWAITING_COMPLETION', 3)
    await expect(page.getByRole('button', { name: '準備提交完成', exact: true })).toBeDisabled()
    const blocked = await api<Body>(page, `${BASE}/${cohort.assignmentId}/completion-submissions`, 'POST', {
      expectedGeneration: cohort.generation, expectedExecutionVersion: 3,
    })
    expect(blocked.status).toBe(409); expect(blocked.body.data.reason).toBe('UNRESOLVED_EXCEPTIONS')
    databaseProof(cohort.assignmentId, 'unresolved', info, 'report-created-resource-proof')
    await expect(page.getByRole('button', { name: /釋放|結案|管理確認/ })).toHaveCount(0)
    await page.locator('.d005-photo').filter({ hasText: /^異常照片/ }).getByRole('button', { name: '查看私有照片', exact: true }).click()
    await expect(page.getByAltText('本人私有異常照片', { exact: true })).toBeVisible()
    await page.getByRole('heading', { name: '異常與補件歷史', exact: true }).scrollIntoViewIfNeeded()
    await expect(page.locator('input[type=password]')).toHaveCount(0)
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true)
    await page.screenshot({ path: info.outputPath('d005-report-created-viewport.png'), fullPage: false })
    await info.attach('driver005-report-form-observations', { contentType: 'application/json', body: Buffer.from(JSON.stringify({
      protocol: 'NON_FORMAL_005', reportCreatedByActualFormPrepareAndConfirm: true,
      actualRawReasonAndServerTimePreserved: true, uploadedPhotoBoundToOwnTaskGenerationVersionAndAudit: true,
      caseStatus: 'OPEN', caseVersion: 0, executionPhase: 'AWAITING_COMPLETION', executionVersion: 3,
      completionSubmissionRejected: true, resourcesRemainOccupied: true, legacyCompletionOrClosure: false,
      managerResolution: 'NOT IMPLEMENTED', phoneScope: info.project.name === 'mobile-chromium' ? 'Pixel7 emulation, not physical UAT' : 'desktop browser',
    })) })
  } finally { await collector.save(info) }
})
