import { writeFileSync } from 'node:fs'
import { expect, test } from '@playwright/test'
import { api, ok, enter, readHandoff, type Approval } from './d06-browser'

test.describe.configure({ retries: 0 })
test('D06 real restarted backend returns the original durable issuance receipt after fresh login and CSRF', async ({ page }, info) => {
  test.setTimeout(90_000)
  const original = readHandoff(info.project.name)
  await enter(page, original.credential, true)
  const replay = await api<Approval>(page, original.path, 'POST', undefined, { key: original.key, raw: original.body })
  ok(replay)
  expect(replay.replayed).toBe('true')
  expect(replay.originalJson).toBe(original.originalJson)
  const previous = JSON.parse(original.originalJson).data as Approval
  expect(replay.data.approvalId).toBe(previous.approvalId)
  expect(replay.data.expiresAt).toBe(previous.expiresAt)
  expect(replay.data.generation).toBe(previous.generation)
  writeFileSync(info.outputPath('d06-v2-success-responses.json'), JSON.stringify([{ schema: 'ApprovalEnvelope', value: replay.payload }]))
  writeFileSync(info.outputPath('d06-restart-observations.json'), JSON.stringify({
    scope: 'ISOLATED_TEST_HARNESS_ONLY', originalApprovalAndExpiryUnchanged: true,
    originalJsonByteIdentical: true, replayHeaderTrue: true,
    actualRestartAndThreeLedgerHashes: 'Verified separately by recorded Docker restart and before/after d06-restart-state.py',
  }))
  ok(await api(page, '/api/v1/auth/logout', 'POST'))
})
