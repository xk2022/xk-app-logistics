# LG-PRD-004D-04 validation

Status: IMPLEMENTED / TARGETED VERIFICATION PASSED / MANAGEMENT ACCEPTANCE PENDING.
This is not production activation.

Baseline: `88152d9699e35f4d5f3a3829cbac812b2ca63e1b` on
`feat/production-dispatch-foundation`. Engineering standards are pinned to
`d8accb21f8e1be1f6ce88c7c1c5cc6c8a3e06d11`.

The predecessor's independent management audit is complete; its historical
tests were not rerun for closure. This package runs only new and affected
verification against synthetic, disposable PostgreSQL data. Historical counts
are not presented as newly executed results.

See the [internal engine contract](../08_development/exception-approval-engine.md)
for transaction ownership, source binding, immutable audit, default denial, and
the next package's receipt integration requirements.

## Actual results

The final affected `clean verify` completed with Exit Code 0:

| Group | PASS | FAIL | SKIP |
|---|---:|---:|---:|
| Selected unit tests, including 6 new approval contract cases | 22 | 0 | 0 |
| Selected PostgreSQL/HTTP integration tests | 92 | 0 | 0 |
| Total actually executed in the final batch | 114 | 0 | 0 |

Integration selection: `ExceptionApprovalIT` (34),
`ExceptionApproverAuthorizationIT` (6), `PlatformIT` (17),
`TmsDefaultPolicyIT` (1), `UpmsIT` (18), `RecommendationIntegrationIT` (15),
and the existing FMS module/schema boundary method (1). Unit selection:
`ExceptionApprovalsTest`, `SecurityPolicyTest`, `UpmsErrorsTest`,
`TmsValidationTest`, `TmsErrorsTest`, `DraftPolicyVersionTest`, and
`UnconfirmedProductionDispatchPolicyTest`.

The new integration matrix covers designated ADMIN and original approver
revalidation, typed whitelist and all nonwaivable blockers, exact source/resource/
generation/policy binding, nullable trailer, maximum lifetime and microsecond
boundaries, duplicate and concurrent use, current occupation, immutable history,
payload corruption, absent/read-only/foreign transactions, outer rollback,
deferred wrong or missing assignment witnesses, and default formal denial.
The expiry-after-wait case observes the worker's actual PostgreSQL Lock wait and
blocking PID before advancing the server test clock. Concurrent use commits
exactly one complete assignment witness. These are isolated engineering fixtures;
they do not install a production dispatcher.

Empty startup migrates to V15 with 49 tables including Flyway history and no
approval seeds. The new V14-to-V15 upgrade case preserves the observed rows in
every legacy business table and all 14 historical Flyway checksums; re-migration
executes zero migrations. Legacy test cleanup lists explicitly include the two
new FK-linked tables, retaining their existing no-CASCADE behavior. Historical
V14 assertions remain unchanged. The selected recommendation regression observes
49 stable table digests and zero DML in its own read-only measurement window;
approval creation and consumption are intentionally writable operations.

## Failures retained and corrected

The first attempt compiled the main code but failed test compilation on an
AssertJ generic overload; no JUnit cases ran. A typed local variable resolved it.
The second attempt ran 22 unit cases successfully and had 47 integration passes
and 44 failures/errors. The new transaction guard incorrectly expected the JDBC
ConnectionHolder synchronization flag, which Spring's JPA manager does not set.
The corrected guard checks the active bound EntityManager and actual JPA/JDBC
connection identity, non-autocommit, and database writable state. The same run
also found legacy cleanup FK lists and a latest-schema count needing V15 updates.
All original failure outputs and XML remain preserved beside the final batch.
No exception expectation, security guard, or scan exclusion was relaxed.

## Provenance and limits

Tools: Temurin 21.0.12.1+1, Maven Wrapper 3.9.16, Docker 29.9.2,
PostgreSQL 17.12 by the existing pinned image digest, and unchanged Spring Boot
4.1.3 / Spring ORM 7.0.11. The recorder preserves exact arguments, stdout, stderr,
exit codes, timestamps, tool hashes, and a complete backend input manifest. Tests
ran from baseline HEAD plus the recorded worktree; committed candidate bytes are
independently matched to that manifest before delivery. Raw XML and artifact
class inventories remain private. Synthetic allow policies are absent from the
normal JAR.

V1–V14, all 29 existing API documents, existing security guards, dependencies,
recommendation implementation, and frontend bytes are compared with the accepted
baseline. Workflow triggers and security checks retain their original behavior.
The corrected independent source/DDL review supersedes
the preliminary review's mistaken JDBC-holder assumption; both are retained.
Secret scans use the unchanged default rules, with actual scanner exit codes
and any finding review recorded in private delivery receipts.

CI, deployment, frontend/browser checks, dependency rescanning, and the full
historical regression suite are NOT RUN for this backend-only, explicitly no-CI
package. The predecessor's historical 163/468 counts remain historical evidence,
not this batch's results. Customer designation/whitelist and qualification policy
remain unapproved. Future dispatch receipt integration, v1 bypass prevention,
and engineering management acceptance are still required before the next stage;
formal v2 denial remains active.

## V15 operational-tool compatibility supplement

A final source audit found that the existing CI empty-database inventory and
restore-tool snapshot validator still expected V14 / 47 tables. The follow-up
commit updates the exact current inventory to V15 / 49, adds zero-row checks for
both approval ledgers, and retains the existing V14 check. Trigger conditions,
jobs, permissions, pinned actions, and security/scan checks are unchanged.
Historical M4 evidence remains V14 / 47.

The affected stdlib restore-tool suite actually completed **16 PASS / 0 FAIL**:
the original 12 CHECK comparison cases plus four new exact-snapshot cases. Missing
or changed approval ledgers, unknown extra tables, and missing/extra/reordered
migrations still reject; this is an updated exact inventory, not a wildcard.
No backend input changed after the 114-case batch. Its complete 276-file manifest
is checked against the final follow-up commit as well. The original candidate's
evidence remains immutable, with this supplement and precise final SHA recorded
separately in private publication receipts.

This supplementary tool verification does not execute CI, browsers, the complete
restore drill, or a second backend regression batch. Those remain NOT RUN.

## Management compatibility correction

The subsequent independent management review verified the original 114 JUnit,
16 tool cases and all 1,117 remote evidence entries without rerunning that full
batch. A new targeted case then exposed a missed TOM source-text boundary: valid
NUL in an unrelated address causes PostgreSQL's V15 JSON projection to fail at
the approval consumption commit. The original evidence remains unchanged; the
new failure is retained separately as a management finding.

V16 replaces only that source proof with a digest of the complete original
textual source snapshot, computed by the actual shared writer. It preserves the
old migrations, rows and all other proof conditions. New targeted verification
covers accepted NUL/NFD/decimal/offset source values, wrong source bytes, missing
digests, rollback and a nonempty V15 upgrade without historical digest backfill.
The necessary corrective batch actually completed with Exit Code 0: **45 JUnit
PASS** (6 units, 37 approval integrations, two empty/upgrade platform cases) and
**16 tool PASS**, with no failures or skipped selected cases. The nonempty V15
fixture commits through its original deferred proof before upgrading; legacy
columns, 15 migration checksums and immutable rows remain unchanged, with the new
historical digest field NULL and no backfill. Missing new digests and changed
source bytes reject, roll back, and allow a later valid retry.

These 61 corrective cases are separate from the original 114/16 historical
evidence, which was independently verified rather than rerun in full. The
corrected commit and exact original/final raw reports are recorded in the private
management acceptance report. CI, full historical regression, browser and
complete recovery drill remain NOT RUN.
