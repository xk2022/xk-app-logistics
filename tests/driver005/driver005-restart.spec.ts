import { expect, test } from '@playwright/test'
import { BASE, Collector, api, browserRuntime, chooseTask, databaseProof, detail, enter, restartHandoff, screenshot, state, success } from './browser-support'
import type { Driver005Result } from '../../frontend/src/driver005Api'

test('005 actual JVM restart preserves private photo content and original pending-submission receipt', async ({ page, browser }, info) => {
  const collector = new Collector(); collector.watch(page)
  try {
    await browserRuntime(browser, page, info)
    const original = restartHandoff(info)
    await enter(page, original.credential)
    await chooseTask(page, original.assignmentId); await state(page, 'AWAITING_COMPLETION', 3)
    await expect(page.getByTestId('driver005-submission')).toBeVisible()
    const observed = await detail(page, original.assignmentId)
    expect(observed.photos.map(({ id, sha256, byteSize, contentType }) => ({ id, sha256, byteSize, contentType }))).toEqual(original.photos)
    for (const photo of original.photos) {
      const result = await page.evaluate(async (path) => {
        const response = await fetch(path, { credentials: 'same-origin', cache: 'no-store' })
        const bytes = await response.arrayBuffer(), hash = await crypto.subtle.digest('SHA-256', bytes)
        return { status: response.status, bytes: bytes.byteLength, type: response.headers.get('Content-Type'),
          hash: [...new Uint8Array(hash)].map(value => value.toString(16).padStart(2, '0')).join(''),
          cache: response.headers.get('Cache-Control'), nosniff: response.headers.get('X-Content-Type-Options') }
      }, `${BASE}/${original.assignmentId}/photos/${photo.id}/content`)
      expect(result.status).toBe(200); expect(result.bytes).toBe(photo.byteSize); expect(result.hash).toBe(photo.sha256)
      expect(result.type).toBe(photo.contentType); expect(result.cache).toContain('no-store'); expect(result.nosniff).toBe('nosniff')
    }
    const replay = await api<Driver005Result>(page, original.path, 'POST', undefined, { key: original.key, raw: original.body })
    const data = success(replay)
    expect(replay.replayed).toBe('true'); expect(replay.originalJson === original.originalJson).toBe(true)
    expect(data.execution.phase).toBe('AWAITING_COMPLETION'); expect(data.execution.version).toBe(3)
    const after = databaseProof(original.assignmentId, 'pending', info, 'restart-pending-database-proof')
    const before = original.database.observation as Record<string, unknown>, now = after.observation as Record<string, unknown>
    for (const key of ['submissionId', 'photoMetadataSha256', 'originalReceiptDataSha256', 'submissionRowSha256', 'commandCount', 'photoCount']) {
      expect(now[key]).toBe(before[key])
    }
    await screenshot(page, info, 'd005-after-jvm-restart.png')
    await info.attach('driver005-restart-observations', { contentType: 'application/json', body: Buffer.from(JSON.stringify({
      scope: 'Root must separately preserve the actual old/new JVM PID/start identities; this browser phase alone is not restart proof.',
      originalPrivatePhotosReReadAndHashMatched: original.photos.length, originalPendingReceiptByteIdentical: true,
      allResourcesStillOccupied: true, noCompletionConfirmationOrOrderClosure: true,
    })) })
  } finally { await collector.save(info) }
})
