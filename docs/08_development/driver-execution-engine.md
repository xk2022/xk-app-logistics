# Driver execution engineering candidate

Status: engineering implementation; verification is recorded separately. This
does not activate a production API, customer qualification policy, storage
provider, photo reading policy, manager authority or resource release. Normal
security continues to deny every `/api/v2/**` route. The positive HTTP bridge and
provider exist only on the test classpath against the actual isolated
`xk_logistics_e2e` database with synthetic actors and resources. There is no
application property, normal bean or normal controller that enables this engine.

## Compatibility and ownership

V1–V17 and the existing API documents are unchanged. V18 adds an independent
driver aggregate because the legacy photo schema supports a different PNG-only
contract and legacy completion means completed **and released**. The new engine
does not forge legacy progress receipts or write a completion/closure witness.
It reuses the normal current-actor, bound-driver, FMS/TOM/TMS source and resource
locks through their existing interfaces, then explicitly rechecks assignment,
task, driver, Generation and execution version.

An assignment has one database-enforced execution protocol. Existing legacy
facts acquire a technical `LEGACY_V1` ownership marker during migration; this is
discovery provenance, not a fabricated acceptance or departure. First writes in
both protocols atomically claim/touch the same ownership and assignment scope
rows. Conflicting or stale repeatable-read transactions fail rather than hiding
another protocol's new facts. Logical ownership cannot be changed or deleted.

Legacy successful receipts keep their original replay path after fresh identity
checks. New legacy writes reject a driver-005-owned assignment after the replay
lookup; legacy details reject it instead of incorrectly displaying virtual
WAITING. The original minimal task discovery list remains its own contract.

Accepting a task and uploading WAITING photos do not invent a departure. The
existing dispatch engine can still revoke/reassign before actual departure.
After departure, both its started check and database resource/assignment fences
reject release/reassignment. A driver completion submission never sets
`completion_id`, releases a driver/main vehicle/trailer, completes an order or
unlocks a dependent task.

## State and concurrency

| Operation | Required state/version | Result |
| --- | --- | --- |
| Accept | virtual WAITING/0; no existing run | acknowledged WAITING/0 with server acceptance time |
| Departure | acknowledged WAITING/0 | DEPARTED/1; at least one selected verified DEPARTURE photo |
| Progress | DEPARTED/1 | IN_PROGRESS/2; no additional minimum-photo rule is invented |
| Arrival | IN_PROGRESS/2 | AWAITING_COMPLETION/3; at least one selected verified ARRIVAL photo |
| Completion submission | AWAITING_COMPLETION/3, valid arrival proof, no unresolved cases | same phase/version; immutable PENDING_ADMIN_CONFIRMATION witness |

Every write extends one immutable parent-event/receipt chain, including writes
that do not advance the movement version. All times are server times truncated
to PostgreSQL microseconds. A backwards clock is rejected. Accept and submit
are not movement events and do not masquerade as a legacy version increment.

Each command uses a current authenticated DRIVER and a fresh bound physical
driver. The engine rechecks session lifetime and the trusted policy after lock
waits and external-object operations. Generation must equal both the active
assignment and the locked dispatch anchor. Unknown eligibility or policy,
changed policy version/digest, revoked identity, wrong driver and stale
assignment do not gain permission through a prior recommendation or receipt.

The JPA and JDBC managers/stores must expose the same real application
connection in one writable transaction. Idempotency is actor/method/canonical
path/key scoped. A successful key replays its exact original data JSON; changed
content is rejected. Advisory in-flight locks do not wait indefinitely. Business
rows, event/photo selections, case changes, submission and success receipts roll
back together, including late SQL/deferred-proof failures.

## Independent candidate HTTP surface

The engineering candidate prefix is `/api/v2/tms/driver/tasks`. These routes are
implemented only by an isolated test bridge. Its envelope is explicitly
`NON_FORMAL_005`, not an adopted production error registry or a replacement for
any v1 response. The independently recorded schema/validator owns the wire
description; Java DTOs are `DriverExecutionDtos`.

| Method/path relative to prefix | Input |
| --- | --- |
| GET collection prefix (no trailing slash) | own active tasks in this protocol; no acknowledgement write |
| GET `/{assignmentId}` | own fresh detail, policy, photos, cases and immutable history |
| POST `/{assignmentId}/accept` | `expectedGeneration`, `expectedExecutionVersion` |
| POST `/{assignmentId}/depart` | base fields plus `photoIds` |
| POST `/{assignmentId}/progress` | base fields; target phase is server-owned |
| POST `/{assignmentId}/arrive` | base fields plus `photoIds` |
| POST `/{assignmentId}/completion-submissions` | base fields; no safe-release boolean or release operation |
| POST `/{assignmentId}/photos` | bounded raw bytes; query Generation/version/purpose and optional complete supplement context |
| GET `/{assignmentId}/photos/{photoId}/content` | freshly authorized private original bytes |
| POST `/{assignmentId}/exceptions` | base fields plus `reason`, `photoIds` |
| POST `/{assignmentId}/exception-supplements` | base fields plus `exceptionId`, `requestId`, `expectedCaseVersion`, `reason`, `photoIds` |

Every write needs the existing secure Session, header-only CSRF token and one
`Idempotency-Key`. JSON rejects unknown/duplicate fields, invalid UTF-8, unsafe
numeric versions, duplicate photo IDs and client attempts to supply a server
timestamp. Photo selection is limited to five and stored in a deterministic
order. A result is an original receipt observation; the client obtains current
task state separately rather than treating an old replay as current state.

## Private photo boundaries

The independent validator accepts genuine single JPEG/PNG images only, at most
5 MiB each, at most 4096 pixels **per side**, and verifies structure, dimensions,
decode and exact SHA-256. This is different from the original total-pixel/PNG
technical contract, which remains intact. Exact original bytes are retained;
there is no silent transcode, metadata rewrite or public/signed URL.

DEPARTURE photos bind acknowledged WAITING/0. ARRIVAL photos bind IN_PROGRESS/2.
The selected sets are sealed to their event and cannot be appended after
success, reused for another milestone or silently moved to a later Generation.
An original exception photo has no case/request context before report; a
supplement photo has the complete immutable case, request and current case
version context. Upload does not advance the movement or case version.

The storage port promises an independently durable immutable object and exact
readback. That does **not** make an external object store part of database ACID.
An object written before a rolled-back database transaction remains private and
unreferenced. An internal diagnostic takes the same per-intent advisory lock in a
fresh READ COMMITTED transaction; it does not quarantine an in-flight upload.
Unreferenced completed intents can be quarantined without deleting bytes.
Quarantine is operational history, not a standalone read grant or denial: fresh
database metadata, identity, scope and policy still decide access. Historical
referenced photos from a revoked assignment are not storage orphans.

Normal storage and photo reading remain unavailable. Missing/corrupt objects,
changed bytes, length, type, dimensions or SHA cause failure. All private reads
use `no-store`/private caching and `nosniff`; no client secret, key, provider path
or raw replay request is rendered. Retention engineering preserves at least
three years from closure and requires deletion approval; unknown legal hold or
backup lifecycle prevents deletion. There is no production deletion capability
or automatic purge. See [photo validation](driver-photo-validation.md).

## Exceptions and later management

A report records the original reason, current execution version, server time,
selected photos and immutable audit event. Case versions are separate from
movement versions. An unresolved case blocks completion submission even when no
case existed when the transaction began; commands share the run/scope lock.

Supplement requests in positive tests are explicit pre-existing synthetic
dependency facts. No normal manager request/resolve endpoint is added in this
work package. A request moves OPEN/version0 to NEEDS_SUPPLEMENT/version1; the
driver's valid supplement creates new history and returns OPEN/version2, still
unresolved. It does not overwrite the report or silently resolve the case.
`RESOLVED` is reserved for later management; the 005 engine has no resolving
writer. Manager confirmation, safety release and order closure belong to the
separately authorized next stage.

## Verification and release boundary

Source presence is not a test result. Actual unit/PostgreSQL/HTTP/frontend/
browser runs, failures, versions and source pins are saved by the engineering
runner and acceptance record. Only synthetic isolated data is allowed. Normal,
Showcase and isolated `/__005__/` acceptance builds must remain separate.
Desktop/mobile-browser checks do not represent physical-device or customer UAT.
There is no CI, paid resource, deployment or main merge in this work package.
