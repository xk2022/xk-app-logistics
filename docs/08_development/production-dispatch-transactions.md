# Production dispatch transaction engineering contract

LG-PRD-004D-05 supplies an internal transaction orchestrator, not a production
policy activation or HTTP endpoint. `ProductionDispatchService` has no Spring
registration, controller, scheduler, environment switch or ADM enable flag.
`ProductionDispatchRules.unconfirmed()` denies every command, including receipt
replay. Positive writes additionally require the actual isolated
`xk_logistics_e2e` database and synthetic policy mode. Existing v2 denial remains.
Qualification matrices, designated supervisors and exception whitelists still
require customer approval; an ADMIN role alone grants none of these policies.

## Manual commands and fresh facts

The internal command takes an explicit action and manually selected driver,
main vehicle and nullable trailer. The adopted draft contract does not require
a trailer for every vehicle category. ASSIGN targets a task; REASSIGN and REVOKE
target the current assignment. The expected Generation and policy identity must
match. No recommendation token or assessment authorizes a write.

Recommendation diagnostics use the real Reader, Adapter and Engine in a separate
REPEATABLE READ read-only window. They cannot run inside the write transaction or
replace its fresh qualification and occupation checks. Unknown legal, safety or
necessary qualification facts reject. Effective occupation cannot be waived.

The writer uses one writable application JPA transaction and its JDBC connection.
It locks canonical UPMS authorization, sorted old/new FMS resources, TOM source,
TMS anchor and approval. It rechecks the current actor, source, prerequisites,
policy, resource versions and effective occupation after waiting for locks.
Normal assignment and reassignment require current verified qualifications.
REVOKE is restricted to an unchanged, unstarted assignment; it releases resources
without granting a new eligibility decision. Unconfirmed policy still rejects it.

## Atomic state and approvals

A successful command advances Generation exactly once. Assignment creation,
driver/main/trailer reservations, event, immutable receipt and optional approval
consumption commit together. A conflict, deferred constraint or outer rollback
leaves none of those writes committed. Reassignment ends and releases the old
assignment before consuming a bound approval, while preserving its old Generation
until the new assignment is written. The new facts use the exact returned approval
consumption time; time cannot move backwards past the old end.

`issueForReplacement` prepares an approval only for the complete, unchanged
reservation set owned by the task being replaced. It binds the old assignment,
task, Generation, version, preparer and time. It never releases or assigns a
resource. Other tasks' occupation remains a hard rejection. Identical resource
triples cannot be prepared or executed as a replacement. V17 requires a consumed
replacement approval to have its matching new REASSIGN receipt in that same
transaction. The original ordinary approval flow remains available to its prior
unmanaged engineering contract.

## Receipts and compatibility

Idempotency binds company, actor, method, canonical path, key and body hash. A
matching successful replay returns the original stored JSON bytes without another
Generation, reservation, event or consumption. Changed scope/body rejects. Fresh
actor authorization and the isolated approved test gate precede replay. Today's
qualification or an expired already-consumed credential does not rewrite a
successful receipt inside that gate.

V17 appends two immutable tables: `tms_production_dispatch_command` and
`tms_reassignment_approval_binding`. Deferred seals require same-transaction typed
facts, event and complete reservation sets, and hash complete stored textual JSON
for receipts and snapshots. They do not decode unrelated NUL-containing source
strings or normalize Unicode, numbers or offsets. UPDATE/DELETE is rejected;
privileged DBA trigger removal and truncation remain operational trust boundaries.

V1–V16 migration bytes and existing API files are preserved. Existing successful
v1 receipts replay after fresh authorization. New v1 writes are fenced for any
task with production-ledger history, including after its revoke; untouched legacy
tasks retain their prior behavior. Release-only resource guards preserve V13's
later completion-ID transitions. No existing historical row is backfilled or
reclassified as an approved production transaction.

See the [validation record](../09_testing/lg-prd-004d-05.md) for actual commands,
counts and limitations. Raw evidence remains in the private delivery repository.
