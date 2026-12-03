import type { Driver005Action, Driver005Detail, Driver005Event, Driver005Exception, Driver005Photo, Driver005Phase, Driver005Result, Driver005Task } from './driver005Api'

/** Public, entirely synthetic unit fixtures. Not imported by any application entry. */
export const driver005Time = '2026-12-03T10:00:00.123456Z'
export const driver005Id = (value: number) => `00000000-0000-4000-8000-${String(value).padStart(12, '0')}`
export function driver005Task(phase: Driver005Phase = 'WAITING', accepted = false): Driver005Task {
  return { assignmentId: driver005Id(1), taskId: driver005Id(2), taskNo: '005-UNIT-SYNTHETIC', taskKind: '合成運輸', pickupName: '合成提貨處', deliveryName: '合成交付處', generation: 7,
    execution: { phase, version: { WAITING: 0, DEPARTED: 1, IN_PROGRESS: 2, AWAITING_COMPLETION: 3 }[phase], acceptedAt: accepted || phase !== 'WAITING' ? driver005Time : null, departedAt: phase === 'WAITING' ? null : driver005Time, submittedAt: null, submissionStatus: 'NOT_SUBMITTED' } }
}
export function driver005Detail(phase: Driver005Phase = 'WAITING', accepted = false): Driver005Detail {
  return { task: driver005Task(phase, accepted), pickupAddress: '隔離合成提貨地址', deliveryAddress: '隔離合成交付地址', siteContact: { name: null, phone: null }, plannedStartAt: null, plannedEndAt: null,
    mainVehiclePlate: 'SYN-005', trailerPlate: null, policy: { enabled: true, canReadPhotos: true, blocker: null, maxBytes: 5242880, maxSide: 4096, maxPhotosPerMilestone: 5, allowedContentTypes: ['image/jpeg', 'image/png'] }, photos: [], exceptions: [], history: [] }
}
export function driver005Photo(id = 4, phase: Driver005Photo['purpose'] = 'DEPARTURE', version = 0): Driver005Photo {
  return { id: driver005Id(id), assignmentId: driver005Id(1), taskId: driver005Id(2), generation: 7, executionVersion: version, purpose: phase, contentType: 'image/png', byteSize: 33, width: 1, height: 1, sha256: '0'.repeat(64), verifiedAt: driver005Time, exceptionId: null, requestId: null, caseVersion: null }
}
export function driver005Case(status: Driver005Exception['status'] = 'OPEN'): Driver005Exception {
  return { id: driver005Id(5), assignmentId: driver005Id(1), generation: 7, reportedExecutionVersion: 1, reason: '合成異常原文', reportedAt: driver005Time, status, version: status === 'NEEDS_SUPPLEMENT' ? 1 : 0,
    activeRequest: status === 'NEEDS_SUPPLEMENT' ? { id: driver005Id(6), caseVersion: 1, reason: '合成補件要求', requestedAt: driver005Time } : null, history: [] }
}
export function driver005Result(action: Driver005Action, baseline = driver005Task(), photo: Driver005Photo | null = null, selected: string[] = []): Driver005Result {
  const execution = structuredClone(baseline.execution)
  const to = action === 'DEPART' ? 'DEPARTED' : action === 'PROGRESS' ? 'IN_PROGRESS' : action === 'ARRIVE' ? 'AWAITING_COMPLETION' : execution.phase
  execution.phase = to; execution.version = { WAITING: 0, DEPARTED: 1, IN_PROGRESS: 2, AWAITING_COMPLETION: 3 }[to]
  if (action === 'ACK') execution.acceptedAt = driver005Time
  if (action === 'DEPART') execution.departedAt = driver005Time
  if (action === 'SUBMIT') { execution.submittedAt = driver005Time; execution.submissionStatus = 'PENDING_ADMIN_CONFIRMATION' }
  const exception = action === 'REPORT_EXCEPTION' ? driver005Case() : action === 'SUPPLEMENT' ? { ...driver005Case(), version: 2 } : null
  const event: Driver005Event = { id: driver005Id(10), action, fromPhase: baseline.execution.phase, toPhase: to, fromVersion: baseline.execution.version, toVersion: execution.version, occurredAt: driver005Time,
    photoIds: photo ? [photo.id] : selected, exceptionId: exception?.id ?? photo?.exceptionId ?? null }
  return { assignmentId: baseline.assignmentId, taskId: baseline.taskId, generation: baseline.generation, execution, event, photo, exception,
    submission: action === 'SUBMIT' ? { id: driver005Id(11), submittedAt: driver005Time, executionVersion: 3, status: 'PENDING_ADMIN_CONFIRMATION' } : null }
}
export function driver005PngHeader(width = 1, height = 1, length = 33): Uint8Array<ArrayBuffer> {
  const value = new Uint8Array(length); value.set([137, 80, 78, 71, 13, 10, 26, 10]); new DataView(value.buffer).setUint32(8, 13); value.set([73, 72, 68, 82], 12)
  new DataView(value.buffer).setUint32(16, width); new DataView(value.buffer).setUint32(20, height); return value
}
export function driver005Envelope(data: unknown, replayed?: boolean): Response {
  return new Response(JSON.stringify({ protocol: 'NON_FORMAL_005', code: '0000', message: '合成成功', timestamp: driver005Time, data }), { headers: { 'Content-Type': 'application/json', 'X-Engineering-Protocol': 'NON_FORMAL_005', ...(replayed === undefined ? {} : { 'Idempotency-Replayed': String(replayed) }) } })
}
