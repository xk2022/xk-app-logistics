# Production dispatch integration acceptance

LG-PRD-004D-06 integrates the D01–D05 engineering work after independent D05
management closure. It is an isolated acceptance package. It does not approve
customer qualification matrices, designated supervisors, exception whitelists,
production policies or production transactions. The ordinary application still
denies every reserved v2 route. V1–V17 migration files and the 29 existing API
contract files remain fixed.

Actual progress, counts and failures belong in the
[validation record](../09_testing/lg-prd-004d-06.md). Commands listed here describe
the supported acceptance procedure and are not execution evidence by themselves.

## Three distinct runtime boundaries

The normal application uses its existing entry, Session/CSRF configuration and
unconfirmed policy providers. It has no D06 launcher, controller, positive policy
or issuance-receipt accessor in its JAR. The current normal JAR is independently
compared with the accepted D05 artifact. That comparison does not recover or
attest the absent historical D04 JAR.

The explicit external test launcher
`com.xksystem.acceptance.d06.D06E2eApplication` loads a narrowly copied test
classpath. The bridge calls the real Recommendation Reader/Adapter/Engine and
the real D04/D05 transaction services against the actual isolated
`xk_logistics_e2e` database. Test policy construction and use verify the actual
database identity and synthetic actor/task/resource scope. No normal profile,
environment property, ADM parameter or browser flag activates this wiring.

The independent `frontend/acceptance/` entry builds to `dist-acceptance/` with
base `/__d06__/`. It imports the unregistered workbench, normal protected login
forms and strict v2 success transport. The normal App and offline Showcase do not
import/register the acceptance entry. The normal frontend Docker context excludes
the entry, output and dedicated build settings. Build-provenance checks and
actual browser network/storage checks cover these separate boundaries; a build
check alone is not proof of runtime behavior.

## HTTP contract boundary

The existing `0.0.4-draft` contract explicitly describes future, unexposed v2
operations. The normal runtime's five-path denial remains the formal production
behavior. Positive activation is **BLOCKED**.

The isolated bridge projects only the draft success fields for recommendations,
approval and dispatch result. It does not expose internal CommandResult snapshots
as a v2 response. Request identities, source/resource versions, approver identity,
policy digest and approval lifetime are derived or revalidated on the server.
Recommendations are a bounded read-only diagnosis, never dispatch authorization.
Manual UUID selection and nullable trailer remain explicit; no new universal
pairing requirement is inferred.

Draft conflict/error policy remains unfinished. A real VERSION_CONFLICT,
RESOURCE_OCCUPIED, expired credential or SQL failure must not be rewritten as
POLICY_NOT_CONFIRMED to satisfy a narrower schema. Isolated failures use the
separate [harness error contract](../../tests/contracts/d06-contract-validation.md).
The two new validators check actual success bodies against the unchanged draft
and actual harness failures against their separate test-only schema. They do not
amend or claim approval of a production error registry.

## Issuance receipt and transaction boundary

D04 issues an immutable approval, but has no HTTP issuance-receipt port. The
isolated bridge uses `d06_harness.issue_receipt` for scoped key/body/original-JSON
deduplication in the same JPA/JDBC transaction as actual issuance. It never stores
an Approval in the legacy v1 CommandResult ledger, and does not introduce V18 or
modify the `logistics` migration history. The test schema has its own immutable
receipt checks and separate restart/readback obligations; the existing 51-table
product restore checker is not falsely described as covering that extra schema.

The production issuance-persistence design remains **PENDING/BLOCKED**. The
isolated receipt is an acceptance adapter, not an approved deployment schema.
Identical retries return the original approval and expiry, not a replacement
credential. Changed-body requests reject. Fresh current ADMIN/designation checks
precede replay; ordinary ADMIN membership is not designation.

Assignment/reassignment/revocation use the actual D05 writer. Current authority,
qualification, policy identity, Generation, source and effective occupation are
revalidated. D04 consumption, assignment, complete typed reservations, event and
immutable transaction receipt commit together. A failed transaction leaves no
partial new occupation or consumption. Shared resources may only be exchanged
from the exact owned old allocation; outside occupation cannot be waived.

## Workbench behavior

The acceptance workbench requires protected normal login and excludes DRIVER
from whole-dispatch data. Recommendation retrieval does not select or submit an
operation. Every issue/assign/reassign/revoke needs an explicit preview and human
confirmation. Only ADMIN sees the issuance action; server-side designation is
still mandatory.

Unknown delivery freezes the original body, key and version in memory. Only an
explicit retry reuses them. CSRF refresh performs GET only, never automatic POST.
The UI never renders keys, full request JSON or authentication values. A known
version/policy conflict preserves local input and requires an explicit current
read/comparison/adoption. Adoption does not replay an older command and clears
an old approval identifier.

Historical approval/transaction receipts and freshly read current state remain
separate. Effective resource occupation is queried independently; a legacy
assignment row or `released_at` alone does not prove current occupation under
V13 completion semantics. The workbench does not treat v1 administrative or
synthetic policy flags as D05 qualification authority.

Fresh unauthorized state clears private task/resource/receipt data. A security
403 followed by an unavailable current-actor check hides private DOM while
retaining the unresolved intent; only a separately successful current-actor
verification resumes it. Background/focus and logout checks preserve this
boundary. Leaving a pending view requires explicit confirmation and never claims
that an already committed operation rolled back.

## Reproduction and evidence

Run the ordinary frontend and backend quality commands before the dedicated
entry build:

```sh
npm --prefix frontend run lint
npm --prefix frontend run typecheck
npm --prefix frontend test
npm --prefix frontend run build
npm --prefix frontend run build:showcase
npm --prefix frontend run build:acceptance
```

From `backend/`, run `./mvnw --strict-checksums --batch-mode --no-transfer-progress clean verify`
with the verified Java21 toolchain. Use the actual Surefire/Failsafe XML for
counts. Do not add historical D05 results to a new D06 execution total.

The explicit [D06 browser procedure](../../tests/e2e/D06-README.md) supplies the
owned gateway, runtime allowlist, independent fixture and separate browser
commands. Keep the original 133-account fixture and 40 desktop/Pixel7 cases
intact. D06 actors and generated secrets join the complete private inventory.
All CRM/TOM/FMS business setup and lifecycle writes use real APIs and PostgreSQL;
controlled response loss waits for a real backend commit instead of fabricating
a success response.

Run the original ten response-contract validators plus the two D06 validators,
the existing stdlib restore-tool tests, the full M4 restart/restore/default-JAR/
Console drill and local Showcase checks. Capture safe desktop/mobile confirmation,
occupation and history screens. Keep traces off and run the unchanged complete
credential/privacy guard before retaining browser archives. Retain raw failures
and owned-resource cleanup results as well as successful corrections.

The successful full-drill run in this package used explicitly recorded resource
staging under a constrained local Docker store. Its wrapper removed only three
already-stopped owned HTTP containers after the original wrong-database check,
with full-ID/label/image/state validation and without forced or volume removal.
All original drill assertions remained intact, but that execution is not a pure
observer run or an unchanged-runtime-layout claim. Preserve the exact wrapper /
staging journal and the earlier failures when reproducing or reviewing it; do
not copy this into a general cleanup/pruning rule or touch another workspace.

After controlled owned-resource cleanup, sequential backend and frontend source
Docker builds also passed using Cloud-session CA/proxy-aware BuildKit inputs.
Original Dockerfiles, pins, repositories and strict TLS verification remained
unchanged. This is a qualified source-build result, not a claim that an
unconfigured network build passed. Never-started backend inspection proved the
entire normal JAR identical to the fully tested artifact, including 385 main
class bytes and exclusion of test classes. Its original `-DskipTests` packaging
does not add test executions. A read-only frontend image probe checked locked
inputs, acceptance/context exclusion and absence of build secrets without
starting a webserver or API. Preserve all earlier proxy/storage/inspection
failures; local capacity is an operational caveat, not a remaining build gate.

Dependency validation uses the normal root/frontend high-level npm audit,
test-inclusive resolved Maven SBOM and pinned OSV tooling. The default Gitleaks
scan retains its actual exit code and all findings; per-finding review never
changes Exit1 into SCANNER_PASS or weakens exclusions/rules/thresholds.

No command here dispatches CI. Before any authorized feature push, independently
check workflow triggers, open product PR state, expected remote parents and main
SHAs. Submit source and private evidence separately with actual input manifests,
then fetch and independently rehash the remote Commit/Tree and evidence. Never
overwrite another workspace's newer remote work.

## Completion and next stage

D06 is not complete until every required execution is accounted for as actual
PASS, FAIL or NOT RUN with its reason, and final feature evidence is durable and
remotely verified. Formal activation, CI, procurement, deployment and main merge
remain outside this package. Preserve D04 historical JAR NOT ATTESTED and all
earlier immutable evidence.

After D06 engineering delivery, stop for management acceptance. LG-PRD-005
requires that acceptance and a separately authorized next work package; do not
begin it automatically. Customer qualification/designation/whitelist and other
unapproved production policies remain separate activation gates.
