import { beforeEach, describe, expect, it, vi } from 'vitest'

const id = (n: number) => `00000000-0000-4000-8000-${String(n).padStart(12, '0')}`
const task = id(1), assignment = id(2), driver = id(3), main = id(4), trailer = id(5), approval = id(6)
const timestamp = '2026-12-03T16:00:00.123456+08:00', policy = 'SYNTHETIC_D06_V1'
const selection = () => ({ expectedGeneration: 0, driverId: driver, mainVehicleId: main, trailerId: null, policyVersion: policy })
const result = (generation = 1, status = 'ASSIGNED') => ({ assignmentId: assignment, taskId: task, generation, status, policyVersion: policy })
const approved = () => ({ approvalId: approval, taskId: task, generation: 0, policyVersion: policy, expiresAt: timestamp })
const recommendation = () => ({ generation: 0, policyVersion: policy, evaluatedAt: timestamp, truncated: false, candidates: [{ driverId: driver, mainVehicleId: main, trailerId: trailer, driverVersion: 1, mainVersion: 2, trailerVersion: 3, rank: 1, reasons: ['合成比較'] }] })
function ok(data: unknown, replayed?: string) { return new Response(JSON.stringify({ code: '0000', message: '成功', timestamp, data }), { status: 200, headers: replayed === undefined ? {} : { 'Idempotency-Replayed': replayed } }) }
function denied(status: number, code: string, data: unknown) { return new Response(JSON.stringify({ code, message: '合成拒絕', timestamp, data }), { status }) }
function csrf() { return ok({ token: 'csrf-d06', headerName: 'X-CSRF-TOKEN' }) }
function queued(...items: (Response | Error)[]) {
  const fetch = vi.fn<typeof globalThis.fetch>()
  for (const item of items) { if (item instanceof Error) fetch.mockRejectedValueOnce(item); else fetch.mockResolvedValueOnce(item) }
  vi.stubGlobal('fetch', fetch); return fetch
}
beforeEach(() => { vi.resetModules() })

describe('isolated draft-success transport', () => {
  it('reads only server recommendations with a bounded limit and no inferred authorization', async () => {
    const fetch = queued(ok(recommendation()))
    const api = await import('./productionDispatchApi')
    expect(await api.getProductionRecommendations(task.toUpperCase(), 20)).toEqual(recommendation())
    expect(fetch).toHaveBeenCalledExactlyOnceWith(`/api/v2/tms/tasks/${task}/recommendations?limit=20`, expect.objectContaining({ method: 'GET', credentials: 'same-origin', redirect: 'error' }))
    expect(() => api.makeProductionIntent('assign', task, null, { ...selection(), approvalId: null, eligible: true } as never, 'test-a')).toThrow()
  })

  it('uses exact five draft paths and projected issue/command results', async () => {
    const fetch = queued(ok(recommendation()), csrf(), ok(approved(), 'false'), ok(result(), 'false'), ok(result(2), 'false'), ok(result(3, 'REVOKED'), 'true'))
    const api = await import('./productionDispatchApi')
    await api.getProductionRecommendations(task)
    const issue = api.makeProductionIntent('issue', task, null, { ...selection(), ruleCodes: ['INTERNAL'], reason: '合成核准' }, 'test-a')
    const assign = api.makeProductionIntent('assign', task, null, { ...selection(), approvalId: approval }, 'test-b')
    const reassign = api.makeProductionIntent('reassign', task, assignment, { ...selection(), expectedGeneration: 1, approvalId: null, reason: '合成改派' }, 'test-c')
    const revoke = api.makeProductionIntent('revoke', task, assignment, { expectedGeneration: 2, reason: '合成撤派' }, 'test-d')
    expect((await api.submitProductionIntent(issue)).data).toEqual(approved())
    expect((await api.submitProductionIntent(assign)).data).toEqual(result())
    expect((await api.submitProductionIntent(reassign)).data).toEqual(result(2))
    expect((await api.submitProductionIntent(revoke)).replayed).toBe(true)
    expect(fetch.mock.calls.map(([path]) => String(path))).toEqual([
      `/api/v2/tms/tasks/${task}/recommendations?limit=20`, '/api/v1/auth/csrf',
      `/api/v2/tms/tasks/${task}/dispatch-exceptions`, `/api/v2/tms/tasks/${task}/dispatch-confirmations`,
      `/api/v2/tms/dispatches/${assignment}/reassign`, `/api/v2/tms/dispatches/${assignment}/revoke`,
    ])
    expect(fetch.mock.calls[3][1]).toMatchObject({ method: 'POST', credentials: 'same-origin', headers: { 'Idempotency-Key': assign.key, 'X-CSRF-TOKEN': 'csrf-d06' }, body: assign.json })
  })

  it('freezes original issue body before awaiting CSRF and preserves nullable trailer', async () => {
    let release!: (value: Response) => void
    const fetch = vi.fn<typeof globalThis.fetch>().mockImplementationOnce(() => new Promise((resolve) => { release = resolve })).mockResolvedValueOnce(ok(approved()))
    vi.stubGlobal('fetch', fetch)
    const api = await import('./productionDispatchApi')
    const rules = ['INTERNAL'], input = { ...selection(), ruleCodes: rules, reason: ' 原始原因 ' }
    const intent = api.makeProductionIntent('issue', task, null, input, 'test-a')
    const promise = api.submitProductionIntent(intent)
    input.reason = '改寫'; input.expectedGeneration = 10; rules[0] = 'CHANGED'
    release(csrf()); await promise
    expect(JSON.parse(String(fetch.mock.calls[1][1]?.body))).toEqual({ ...selection(), ruleCodes: ['INTERNAL'], reason: ' 原始原因 ' })
    expect(Object.isFrozen(intent)).toBe(true); expect(Object.isFrozen(intent.body)).toBe(true)
    expect('ruleCodes' in intent.body && Object.isFrozen(intent.body.ruleCodes)).toBe(true)
  })

  it.each([
    { expectedGeneration: -1 }, { expectedGeneration: 0.5 }, { expectedGeneration: 9_007_199_254_740_992 },
    { driverId: 'bad' }, { mainVehicleId: 'bad' }, { trailerId: main }, { policyVersion: 'not a version' },
  ])('rejects invalid manual input without making a request: %o', async (patch) => {
    const fetch = queued()
    const api = await import('./productionDispatchApi')
    expect(() => api.makeProductionIntent('assign', task, null, { ...selection(), approvalId: null, ...patch }, 'test-a')).toThrow(api.ProductionDispatchApiError)
    expect(fetch).not.toHaveBeenCalled()
  })

  it('requires explicit null fields and rejects client policy grants or revoke extensions', async () => {
    const api = await import('./productionDispatchApi')
    const missing = { ...selection(), approvalId: null } as Record<string, unknown>; delete missing.trailerId
    expect(() => api.makeProductionIntent('assign', task, null, missing as never, 'test-a')).toThrow()
    expect(() => api.makeProductionIntent('revoke', task, assignment, { expectedGeneration: 1, reason: '撤派', approvalId: null } as never, 'test-a')).toThrow()
    expect(() => api.makeProductionIntent('issue', task, null, { ...selection(), reason: '核准', ruleCodes: ['INTERNAL', 'INTERNAL'] }, 'test-a')).toThrow()
    expect(() => api.makeProductionIntent('issue', task, null, { ...selection(), reason: '', ruleCodes: ['INTERNAL'] }, 'test-a')).toThrow()
  })

  it.each([
    { ...result(), assignment: { source: 'must not leak' } },
    { ...result(), taskId: id(99) }, { ...result(), generation: 2 },
    { ...result(), policyVersion: 'DIFFERENT' }, { ...result(), status: 'REVOKED' },
  ])('keeps a success-shape/context mismatch uncertain: %o', async (data) => {
    queued(csrf(), ok(data))
    const api = await import('./productionDispatchApi')
    const intent = api.makeProductionIntent('assign', task, null, { ...selection(), approvalId: null }, 'test-a')
    await expect(api.submitProductionIntent(intent)).rejects.toMatchObject({ code: 'INVALID_RESPONSE', uncertain: true })
  })

  it('rejects malformed or extra recommendation facts and does not promote administrative flags', async () => {
    const api = await import('./productionDispatchApi')
    const value = recommendation()
    expect(() => api.parseProductionRecommendations({ ...value, candidates: [{ ...value.candidates[0], eligible: true }] })).toThrow()
    expect(() => api.parseProductionRecommendations({ ...value, candidates: [{ ...value.candidates[0], trailerId: null }] })).toThrow()
    expect(() => api.parseProductionRecommendations({ ...value, candidates: [{ ...value.candidates[0], rank: 101 }] })).toThrow()
    expect(() => api.parseProductionRecommendations({ ...value, candidates: [{ ...value.candidates[0], reasons: [true] }] })).toThrow()
  })

  it('refreshes CSRF using GET after403 and only repeats POST when explicitly called again', async () => {
    const fetch = queued(csrf(), denied(403, 'E0403', null), csrf(), ok(result(), 'true'))
    const api = await import('./productionDispatchApi')
    const intent = api.makeProductionIntent('assign', task, null, { ...selection(), approvalId: null }, 'test-a')
    await expect(api.submitProductionIntent(intent)).rejects.toMatchObject({ status: 403, code: 'E0403' })
    expect(fetch.mock.calls.filter(([, options]) => options?.method === 'POST')).toHaveLength(1)
    expect((await api.submitProductionIntent(intent)).replayed).toBe(true)
    const posts = fetch.mock.calls.filter(([, options]) => options?.method === 'POST')
    expect(posts[1][1]?.body).toBe(posts[0][1]?.body)
    expect((posts[1][1]?.headers as Record<string, string>)['Idempotency-Key']).toBe(intent.key)
  })

  it('preserves precise domain conflicts and an older unknown intent is not settled by409', async () => {
    queued(csrf(), denied(409, 'E1601', { reason: 'VERSION_CONFLICT', actualGeneration: 7 }))
    const api = await import('./productionDispatchApi')
    const intent = api.makeProductionIntent('assign', task, null, { ...selection(), approvalId: null }, 'test-a')
    let failure: unknown
    try { await api.submitProductionIntent(intent) } catch (error) { failure = error }
    expect(failure).toMatchObject({ status: 409, code: 'E1601', reason: 'VERSION_CONFLICT', actualGeneration: 7, uncertain: false })
    expect(api.productionResultUncertain(failure)).toBe(false)
    expect(api.productionResultUncertain(failure, true)).toBe(true)
  })

  it('retains genuine late SQL500 as uncertain without rewriting it to policy denial', async () => {
    queued(csrf(), denied(500, 'HARNESS_INTERNAL', { reason: 'WRITE_FAILED' }))
    const api = await import('./productionDispatchApi')
    const intent = api.makeProductionIntent('assign', task, null, { ...selection(), approvalId: null }, 'test-a')
    await expect(api.submitProductionIntent(intent)).rejects.toMatchObject({ code: 'HARNESS_INTERNAL', reason: 'WRITE_FAILED', uncertain: true })
  })

  it('separates a failed CSRF preflight from a request whose delivery is unknown', async () => {
    const fetch = queued(new Error('preflight unavailable'))
    const api = await import('./productionDispatchApi')
    const intent = api.makeProductionIntent('assign', task, null, { ...selection(), approvalId: null }, 'test-a')
    await expect(api.submitProductionIntent(intent)).rejects.toMatchObject({ code: 'AUTH_PREFLIGHT_FAILED', uncertain: false })
    expect(fetch.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
  })

  it('keeps network loss after sending the original POST uncertain', async () => {
    queued(csrf(), new Error('delivery lost'))
    const api = await import('./productionDispatchApi')
    const intent = api.makeProductionIntent('assign', task, null, { ...selection(), approvalId: null }, 'test-a')
    await expect(api.submitProductionIntent(intent)).rejects.toMatchObject({ code: 'NETWORK_ERROR', uncertain: true })
  })

  it('checks approval context, replay header and strict envelopes before acknowledging success', async () => {
    const api = await import('./productionDispatchApi')
    const intent = api.makeProductionIntent('issue', task, null, { ...selection(), reason: '核准', ruleCodes: ['INTERNAL'] }, 'test-a')
    queued(csrf(), ok({ ...approved(), generation: 1 }))
    await expect(api.submitProductionIntent(intent)).rejects.toMatchObject({ code: 'INVALID_RESPONSE', uncertain: true })
    queued(ok(approved(), 'not-boolean'))
    await expect(api.submitProductionIntent(intent)).rejects.toMatchObject({ code: 'INVALID_RESPONSE', uncertain: true })
  })
})
