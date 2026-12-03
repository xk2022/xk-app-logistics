# LG-PRD-004D-06 validation

Status: **ENGINEERING_VERIFIED_AWAITING_MANAGEMENT_ACCEPTANCE**. D05
independent management closure was completed and persisted before D06 began.
The functional engineering checks have passed. Exact security scan exits,
finding reviews and final publication/readback identities are recorded in the
pinned private final report; they are not inferred or prefilled here. This is not D06 final management
acceptance. Production policies and positive production v2 activation remain
**BLOCKED**.

The accepted product baseline is
`8eb2322f113175f9f2133dcf1e97f727153d3364` / Tree
`a47920222d833417b7a353718b4d2a1cea2b3f50`. Final D06 source/Tree identities and
remote publication receipts belong to the pinned private final report; no future SHA is manufactured here.
The original D05 report and all earlier evidence remain unchanged.

## Actual verification recorded so far

| Scope | Actual result | Interpretation |
| --- | --- | --- |
| Full backend Maven verify | 767 PASS: 175 unit + 592 integration, including 34 new D06 cases | New D06 execution, separate from the original 149 D05 acceptance cases |
| Frontend full first batch | 1,194 PASS across 43 files | Includes the original 35 new client/workbench cases |
| Corrected affected frontend batch | 37 PASS | Rechecks the 35 cases and adds 2 new acceptance-entry initialization/DRIVER cases |
| Final entry-type correction batch | 2 PASS | Repeated entry cases, not added again |
| Effective different frontend cases | 1,196 PASS | 1,194 original different cases + 2 additional entry cases; no double counting |
| Frontend lint and typecheck | Final Exit0 | Original failed lint/typecheck outputs are retained |
| Normal, Showcase and acceptance frontend builds | Final Exit0 | Acceptance build's initial matcher-type error is retained separately |
| Explicit three-build isolation | Exit0, acceptanceBuildVerified=true | Normal, Showcase and acceptance artifacts checked explicitly; the earlier default invocation checked only normal/Showcase exclusion |
| Normal JAR provenance | Matches accepted D05 JAR | Does not recover or replace the absent historical D04 binary |
| Verified-artifact lean runtime image/startup | Exit0 | Uses the exact accepted normal JAR and pinned JRE/entrypoint; independent of later source-image builds |
| Backend source Docker build and binary inspection | Final Exit0 | Cloud-session CA/proxy-aware BuildKit execution; original Dockerfile, pins, repositories and strict TLS retained; exact fully tested normal JAR bytes |
| Frontend source Docker build and read-only inspection | Final Exit0 | 223 locked npm packages, zero audit findings; normal context excludes acceptance entry/configuration, all three generated outputs, environment files and build secrets |
| Original headed browser regression | 40 PASS:20 desktop +20 Pixel7 | Original cases retained, zero skipped/flaky cases; privacy guard Exit0 |
| D06 live lifecycle/workbench | Corrected batch 2 PASS:desktop +mobile | First batch 2 FAIL retained; corrected batch has zero skipped/flaky cases and six safe PNGs |
| Genuine backend JVM restart/replay | 2 PASS:desktop +mobile | Actual StartedAt changed; all three relevant ledger counts/whole-row hashes match before/after |
| Local Showcase browser isolation | 8 PASS | Desktop/mobile actual local Showcase execution with six safe PNGs; not a deployment |
| Resource-staged full runtime/Console drill | Exit0, summary status=passed | All original assertions retained, with separately recorded owned-resource staging |
| Actual HTTP contract validators | 12 Exit0 | 3,339 response records: 3,297 v1 + 20 isolated v2 success + 22 non-formal harness errors; records are not test cases |
| npm/OSV dependency scans | Exit0 | Root/frontend high-level audit and pinned resolved-dependency scanning completed; final Gitleaks is separate |

The backend full suite includes real PostgreSQL HTTP/transaction tests and the
existing empty-init/nonempty V16→V17 preservation tests. The standalone restore
comparison tools have 16 PASS. The separately executed full runtime/Console and
actual response-contract results are detailed below instead of being inferred
from those unit or build checks.

The successful browser scopes total 40 original +2 lifecycle +2 restart +8
Showcase distinct cases. The failed first lifecycle batch is not added as another
two successful cases. Each phase has its own privacy result and immutable
SHA256SUMS. These are browser cases, not additional JUnit or frontend unit cases.

## Failed commands and necessary corrections

The first frontend lint failed because the initial authentication effect called
a callback that synchronously set checking state. The initial request now owns
an abortable asynchronous completion lifecycle. A first authoritative401 ends
initial loading and clears private state so normal login can render; the added
entry tests cover that path and DRIVER exclusion.

The first typecheck failed because a default `crypto.randomUUID()` inferred a
UUID template type for Idempotency-Key. The public client parameter is now
explicitly `string`, matching the unchanged 1–128-character key contract. The
tests were not weakened into UUID-only examples.

The first acceptance build failed because the new entry test did not explicitly
load the Vitest jest-dom matcher declaration in the narrower acceptance tsconfig.
The test imports `@testing-library/jest-dom/vitest`; it was not removed or
excluded and its assertions were not changed. Corrected acceptance build and
the two affected tests passed.

The source Docker image build has actual failed attempts: the container Maven
proxy path first failed, and the session-aware source build and an inspection
attempt then failed with **ENOSPC / insufficient local storage**. Their original
outputs remain FAIL. After controlled owned-resource cleanup, sequential backend
and frontend source builds passed in 68 and 20 seconds. They used this Cloud
session's CA/proxy-aware BuildKit inputs while retaining the original Dockerfiles,
version pins, repositories and strict TLS verification. This does not assert an
unconfigured network build would pass without those session inputs.

A never-started backend inspection container confirmed that the entire
60,872,024-byte JAR is identical to the fully tested normal JAR SHA256
`80cb2bdcdd6456dc3aa165d9913986d9553da8208bbbfef08757da99c62da4c9`,
with all 385 main class bytes equal, zero intersection with 216 test class
identities and no D06 runtime classes. The original Docker packaging recipe uses
`-DskipTests`; this build adds no JUnit cases. The separate verified-artifact lean
runtime image also built and started with that exact JAR, the pinned JRE and
normal entrypoint, with test wiring supplied only through the external classpath.

The frontend source image's read-only probe reported Node24.22.3/npm11.19.1 and
unchanged package manifest, lockfile and App pins. Acceptance HTML/configuration,
all three generated output directories, environment files and build secrets were
absent, and the normal App did not register the harness. This probe started no
webserver or API. Source-image build gates therefore passed under the documented
session configuration; the earlier failures remain history. Local disk capacity
is a future operational caveat rather than an unresolved build gate.

The first external-runtime startup failed to locate the D06 launcher because
the prepared classpath root inherited private umask permissions. The test helper
was corrected only to make that public classpath root traversable; private
fixture files retained their permissions. Corrected preparation/startup and the
original 133-account fixture completed. A premature fixture attempt before the
schema existed remains failed and is not counted as successful setup.

The first D06 lifecycle browser batch had two actual failures. The new test
incorrectly expected a reason field for the existing v2 security403 response,
whose unchanged body is E0403 with data=null. Its relay also aborted a genuine
upstream403 rather than delivering that refusal to the browser. Only the new
helper/spec were corrected to preserve the actual403/body and unchanged
Generation; product authentication/CSRF rules were not relaxed. The next desktop
and mobile lifecycle batch passed, preserving the original key/body through
unknown delivery and explicit retry. An initial reporter path/freezer error was
retained; the actual report copy was verified before sealing either phase.

The real JVM-restart phase then passed on both viewports after fresh normal login
and CSRF retrieval. The container StartedAt genuinely changed. The three observed
ledgers were `d06_harness.issue_receipt`, `logistics.tms_exception_approval` and
`logistics.tms_reassignment_approval_binding`; each retained identical counts and
full row hashes before/after. This is not a browser refresh or process-local-cache
claim, nor a claim that unobserved tables were covered by that particular hash
comparison. The private replay handoff is not exported as evidence.

The explicit three-output build guard returned acceptanceBuildVerified=true.
The earlier default guard returned that flag false while still checking the
normal/Showcase exclusion boundary. Neither run claims a recovered historical
normal frontend byte baseline.

Infrastructure transport-recovery errors are recorded separately from product
test outcomes. Runtime copies, screenshot/report phases and corrections do not
overwrite earlier sealed output.

## Full-drill execution and retained failures

The full M4 runtime drill ultimately passed on resource-staged attempt5, with
its prior failures retained. Its first preflight rejected an owned gateway port
outside the unchanged original allowlist. Only the owned gateway moved to an
existing accepted local port; the original guard was not widened.

The first actual full-drill attempt completed the preceding 51-table populated
restart/restore, normal-policy/no-DML and wrong-database checks, then failed at
the offline Console recovery step. Its original PTY was not captured by that
tool; the cause is **UNKNOWN**, not an invented diagnosis or Console PASS. A
separate prompt-only diagnostic reached the operator prompt without submitting
an account/password and was deliberately terminated; it is diagnostic evidence,
not a successful account-command test.

A traced retry failed earlier on a fixed ADM cohort-code collision because the
unchanged original drill is a one-shot fixture. It produced no new Console
execution. The original browser database was preserved by an owned rename; a
fresh actual `xk_logistics_e2e` database and original 133-account fixture were then
created for a clean retry. The combined private inventory retains all secrets
from both runs for privacy validation. No old business data, guard or original
drill assertion was deleted or weakened to force a result.

The third attempt failed during restored normal-runtime launch, before a Console
success could be established. The fourth attempt captured a definitive Docker
Exit125 with ENOSPC and zero observed operator prompts, before the application
could start. That fourth result is an infrastructure launch failure, not a
product Console failure. It does not retroactively diagnose the first attempt,
whose missing original PTY still leaves its cause UNKNOWN.

The fifth attempt executed the original drill assertions successfully in
123.382 seconds. Its wrapper performed an explicit resource-staging operation
after the original wrong-database check had passed: it removed exactly three
already-stopped owned HTTP containers after checking complete IDs, Compose
ownership labels, images, exited state and creation identity. Removal was not
forced and did not remove volumes. The database identity/mounts, images and
network were retained, as were other workspaces. This is a **resource-staged
execution**, not a pure observation wrapper or an assertion that the original
runtime layout was untouched. The staging journal, actual wrapper source and
original unchanged drill source/assertion hashes are separate evidence.

The final actual summary reports:

- All 51 product-table data/schema/history fingerprints match across populated
  restart, backup/restore and source-state checks; all 10 synthetic photo objects
  retain integrity.
- The synthetic factory refuses a different actual database without writes.
  Ordinary JAR startup leaves the 51 tables unchanged and normal policies remain
  unconfirmed, while permitted legacy history/replays retain their contracts.
- Real TTY recovery exits 0 with 5 observed prompts; two old sessions are revoked,
  another session remains valid, and business facts are unchanged.
- Real TTY initialization exits 0 with 6 observed prompts and the first-password
  barrier. Repeating initialization on a nonempty database returns the expected
  actual Exit1 without a completion witness; the negative assertion passes.
- The final source-state comparison and owned drill-runtime cleanup pass. These
  data/schema assertions do not claim that the three staged HTTP containers
  retained their former identities.

The full restore phase uses the fresh legacy-cohort database created after the
original browser database was preserved. It does not claim a restored nonempty
D06 harness ledger. The earlier true-JVM-restart receipt proof covers its own
three nonempty ledgers separately. V16→V17 nonempty upgrade and empty-init
coverage are supplied by the actual PostgreSQL backend integration cases.

## Actual response-contract validation

All 12 validator commands completed with actual Exit0. Their retained stdout and
input SHA manifests account for 3,339 observed response records, not 3,339 distinct
test cases or inferred browser actions:

| Scope | Actual response records | Artifact files |
| --- | ---: | ---: |
| Original order | 509 | 27 |
| TOM acceptance | 73 | 19 |
| FMS vehicle | 209 | 13 |
| FMS driver | 321 | 13 |
| v1 TMS | 547 | 19 |
| Execution | 204 | 13 |
| Progress/evidence | 401 | 11 |
| Exception | 309 | 8 |
| Completion | 321 | 7 |
| Closure | 403 | 5 |
| Isolated v2 success | 20 | 4 |
| Non-formal harness errors | 22 | 2 |

The first ten scopes total 3,297 v1 records and preserve their original validator
source and contract/source-hash guards. The v2 success scope checks all three
future-success schemas: recommendations, approval and dispatch result. The 22
domain failures are explicitly NON_FORMAL harness errors; they do not expand the
production error registry or relabel real conflicts as policy-unconfirmed.

The original M4 drill never issues exception API requests. Its phase-specific
exception response coverage is explicitly **NOT RUN**; the 309 actual exception
responses come from the original browser phase. No empty substitute bucket is
fabricated. A successful schema/body check does not independently establish
authorization, atomicity or production activation; those are covered by their
separate integration/runtime assertions.

## Remaining NOT RUN / management boundaries and limitations

The pinned private final report records actual Gitleaks exit/findings and
per-finding review, retained-artifact privacy, the latest published Commit/Tree,
and independent remote evidence readback. This product record does not invent
those identities or relabel scanner Exit1 as SCANNER_PASS. Final owned-project
container, volume and network inspection found none; earlier phase privacy and
drill cleanup retain their own recorded scope.

Source-image builds passed with documented session network inputs after staged
cleanup; disk capacity and network setup remain operational considerations for
future runs. Historical normal frontend byte baseline
recovery remains unclaimed. Desktop and Pixel7 acceptance checks verify labels,
44px actions and no horizontal overflow, but the mobile workbench has a long
vertical document when recommendations, confirmations, receipts and history are
shown together. It still requires scrolling and is not a claim of physical-device
or customer usability sign-off. Production UI/transaction activation remains
BLOCKED. The package does not advance to final management completion merely
because these functional checks passed.

## Isolation and historical boundaries

Positive v2/UI behavior exists only in an explicitly mounted test classpath and
independent `/__d06__/` frontend build against actual `xk_logistics_e2e` synthetic
data. The normal v2 security boundary stays denied; no production allow flag,
approved customer matrix, designation or whitelist is introduced. The separate
`d06_harness.issue_receipt` is not a production migration or issuance design.
V1–V17 and the 29 original API files remain fixed. Harness domain conflicts are
not misclassified as the draft POLICY_NOT_CONFIRMED response.

Original scanner Exit1 and per-finding classifications remain original evidence,
never relabeled SCANNER_PASS. Historical D04 JAR recovery remains
**NOT ATTESTED**; the current normal JAR comparison is a different fact.

Raw commands/stdout/stderr/ExitCode, XML, frontend/Playwright/API reports,
screenshots, tool versions, input manifests and SHA256SUMS belong in the
controlled private delivery repository. Failed attempts and successful
corrections retain distinct immutable namespaces. Current final commit identities
and remote evidence totals must be filled only after actual publication.

CI, main merge, procurement, deployment, formal activation and LG-PRD-005 are
not authorized here and are NOT RUN. See the
[scope and handoff](../08_development/production-dispatch-integration.md).
