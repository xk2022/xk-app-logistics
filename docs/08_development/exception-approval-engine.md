# Exception approval engineering contract

This package implements an internal approval engine. It does not activate a
production exception policy or expose an approval HTTP endpoint. The normal
`ExceptionApprovalPolicy.unconfirmed()` has no designated administrators or
approved rules and always denies. Positive policy implementations exist only on
the isolated test classpath. Existing `/api/v2` denial remains in force.

`ExceptionApprovalService` is deliberately unregistered: it has no Spring bean,
controller, scheduler, environment switch, or ADM activation parameter. Ordinary
ADMIN membership alone never grants designation. Unknown policy, missing
designation, or an unapproved rule rejects an issue or consumption request.

## Approval identity and trusted facts

An immutable approval binds company scope, task UUID, expected dispatch
generation, order source version, driver/main vehicle/nullable trailer UUIDs and
master versions, policy version and digest, designation and whitelist versions,
the exact approved internal rule set, reason, approver UUID and authentication
version, issue time, and expiry. A random UUID identifies the approval; possession
of that UUID does not grant authority. A canonical payload digest detects changed
fields in addition to the database's immutable history constraints.

The engine derives the actor and clock on the server. Issue requires a freshly
validated ADMIN and an independently designated approval administrator. Consumption
requires a fresh ADMIN or DISPATCHER and independently revalidates the original
approver's current active ADMIN status and authentication version. UPMS exposes a
narrow stored-approver port; it does not manufacture a historical session or use
the account's optimistic version as an authentication version.

Both operations obtain current FMS and TOM facts through their public module
ports. Locks follow UPMS canonical authorization, sorted FMS resources, TOM
source, TMS anchor, then approval. Administrative availability is separate from
legal eligibility. Legal, safety, and required qualification assessments must all
be VERIFIED; UNKNOWN and REJECTED cannot be waived. The requested rules must equal
the trusted assessment's internal violations and every rule must be explicitly
classified INTERNAL by the current approved whitelist. Effective occupation uses
the existing `released_at IS NULL AND completion_id IS NULL` predicate and cannot
be waived. A current assignment, unaccepted source, unmet prerequisite, or source
version mismatch also rejects the request.

The lifetime is positive and at most 24 hours, validated before precision
conversion. Stored instants use PostgreSQL microseconds; expiry is truncated
without extending the requested lifetime. Validity is `[approvedAt, expiresAt)`.
Consumption reads the clock after its lock waits, so exact expiry rejects.

## Atomic consumption contract for the next package

`consumeWithinTransaction(principal, approvalId, context, plannedAssignmentId)`
requires the caller's existing writable application JPA transaction and the same
DataSource used by JDBC. Missing, read-only, and unrelated transactions reject.
There is no independent transaction or commit inside the engine.

The caller must first own canonical authorization and preserve the documented
lock order. It calls consumption before creating the planned assignment and
receives a **pending** result. V15's deferred constraint requires the exact new
assignment, source snapshots, next generation (`expectedGeneration + 1`), complete
active typed reservation set, actor/time, and dispatch event in that same
transaction. An existing assignment cannot serve as the witness. An unattached
consumption, wrong witness, constraint failure, or outer rollback leaves no
committed consumption. A unique approval ID permits at most one committed use;
the assignment witness is unique as well.

The next dispatch package must integrate its command receipt, replay/body
consistency checks, legacy bypass prevention, and all dispatch writes in this
same transaction. It must not expose the pending result as a committed success.
This package does not implement that dispatch orchestrator or enable v2 routes.
Any future mutable policy source must participate in the same canonical locking
and approved policy identity contract; there is no production allow source here.

## Migration and audit boundary

V15 adds only `tms_exception_approval` and
`tms_exception_approval_consumption`. It seeds no administrators, rules, policy,
customers, or business data. Approval rows are the issue audit; consumption rows
are the use audit. Database triggers reject UPDATE and DELETE of both ledgers.
The deferred proof runs on new consumption and preserves later authorized
assignment history transitions without rewriting approval history.

V1–V14, existing API contracts, legacy policy modes, completion/release behavior,
and security guards remain unchanged. Ordinary database writes cannot rewrite
the ledgers; a privileged DBA that disables triggers or truncates tables is an
operational trust boundary, not a claimed cryptographic protection. No customer
supervisor or whitelist has been approved by this implementation.

### V16 source text compatibility correction

The original V15 selected-field JSON extraction could reject otherwise valid TOM
text containing NUL. V16 preserves V1–V15 and adds a full source snapshot digest to
new consumption facts. The service derives it from the freshly locked TOM source
using the exact TmsStore JSON writer used for assignment snapshots. The deferred
seal hashes the complete stored textual JSON bytes; it never decodes unrelated
strings, casts source text to jsonb, removes NUL, or normalizes Unicode/numbers/
offsets. All other assignment/resource/generation/actor/time seals remain intact.

Historical consumption rows receive only the new nullable schema field, with no
data backfill or update. A separate BEFORE INSERT guard requires a valid digest
for every new consumption; existing rows remain immutable. A wrong source byte
sequence fails the deferred proof and rolls back the complete transaction.

Actual verification and limitations are recorded in the
[004D-04 validation record](../09_testing/lg-prd-004d-04.md). Raw command output,
reports, checksums, and deployment-specific governance evidence remain in the
controlled private delivery repository.
