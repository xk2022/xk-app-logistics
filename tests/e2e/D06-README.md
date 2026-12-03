# Isolated D06 dispatch integration acceptance

These are commands for an authorized local synthetic acceptance run. They do not
enable production v2, approve a qualification matrix, designate customer managers,
define a formal conflict registry, deploy, or start LG-PRD-005. The original forty
browser cases and original 133-account fixture remain unchanged. D06 cases are in
`*.d06.ts` files and run only with their explicit separate configurations.

The ordinary JAR keeps `/api/v2/**` denied. The external D06 launcher, five-path
security chain, synthetic providers, HTTP bridge and `d06_harness.issue_receipt`
exist only on the strictly copied test classpath. The schema is a harness ledger,
not a new migration or a production persistence implementation. Current logistics
schema remains V1–V17 / 51 tables. The dedicated UI is a third build at
`/__d06__/`; the ordinary App, normal gateway, normal build and Showcase do not
register it.

## Owned environment

Use fresh private files in an owned 0700 directory. The example ports below must
be confirmed unused before startup. Never stop an existing project to free a port.

```sh
export D06_PRIVATE=/tmp/xk-d06-owned
export E2E_FIXTURE_PATH="$D06_PRIVATE/fixture.json"
export M4_SECRET_INVENTORY_PATH="$D06_PRIVATE/inventory.json"
export D06_REPLAY_HANDOFF_DIR="$D06_PRIVATE/replay-handoff"
export E2E_BASE_URL=https://localhost:18443
```

The new `source.env` must be a 0600 file containing a fresh random local database
password (never print it or pass it as a process argument), project
`xk-d06-20261203`, `POSTGRES_DB=xk_logistics_e2e`, `POSTGRES_USER=xk_d06`,
`POSTGRES_PORT=55436`, `BACKEND_PORT=18084`, `FRONTEND_PORT=15173`, and
`HTTPS_PORT=18443`. Its `COMPOSE_FILE` uses the four absolute paths, in order:
`compose.yaml`, `compose.dev.yaml`, `compose.e2e.yaml`, `compose.d06-e2e.yaml`.
Use a fresh private replay-handoff directory with mode0700. The scripts reject
unsafe paths, a non-owned project, the wrong actual database or an existing output.

Build with the verified JDK21, Node/npm and pinned dependencies. After full Maven
verify, the explicit fixture classpath is prepared with:

```sh
cd backend
./mvnw --strict-checksums --batch-mode --no-transfer-progress test-compile \
  org.apache.maven.plugins:maven-dependency-plugin:3.10.0:build-classpath \
  -Dmdep.outputFile=target/e2e-classpath.txt -Dmdep.includeScope=test
cd ..
python3 tests/e2e/prepare-tms-runtime.py
python3 tests/e2e/prepare-d06-runtime.py --https-port 18443
npm --prefix frontend run build
npm --prefix frontend run build:showcase
npm --prefix frontend run build:acceptance
node tests/showcase/assert-build-separation.mjs --acceptance
```

Generate the local DEV certificate using the existing project TLS helper before
starting the gateway. Keep private keys, `.env`, fixture files, the combined secret
inventory and restart handoff outside archived test reports.

```sh
docker compose --env-file "$D06_PRIVATE/source.env" up --detach --build --wait --wait-timeout 180
python3 tests/e2e/prepare-d06-fixture.py --source-env "$D06_PRIVATE/source.env" \
  --fixture "$E2E_FIXTURE_PATH" --inventory "$M4_SECRET_INVENTORY_PATH"
```

The unchanged Java fixture checks that the isolated account table is empty and
creates its original 133 accounts. It seeds no CRM/TOM/FMS business facts and no
D06 actors. Each new D06 browser case uses the untouched global control ADMIN to
create four distinct D06 actors through real UPMS APIs, changes every initial
password through the actual protected page, and registers both old/new secrets
durably before use. All CRM/TOM/FMS data is created through real APIs. Desktop and
mobile use separate `D06-D-...` / `D06-M-...` task/resource cohorts.
Each cohort creates its own enabled driver-license dictionary item through the
real ADM API and supplies it to every new FMS driver. A missing/disabled license
item must stay unavailable; the fixture never weakens Reader/D04/D05 guards or
treats an administrative dictionary as customer-approved legal qualification.

## Preserve each actual browser phase

The scripts intentionally keep the standard Playwright HTML/test-result paths so
the unchanged artifact privacy guard still covers the complete current report.
**Before the next Playwright invocation, run the privacy guard and copy the
complete current HTML report, test-results and actual JSON reporter output to a
new immutable private evidence directory. Never let the next runner replace the
only copy of a failed or successful phase.** Do not put the private inventory or
handoff into those directories. To check all accumulated artifacts, validated
phase copies may additionally be placed below the project `artifacts/` directory;
the unchanged privacy guard recursively scans that directory and embedded reports.

Run the original forty cases with their original config and genuine headed/native
Xvfb checks. A locally unpacked verified Xvfb installation can be prepended to PATH;
do not alter the caller's desktop or use synthetic visibility events.

```sh
xvfb-run --auto-servernum npm run test:e2e -- --headed --workers=2 --retries=0
E2E_FIXTURE_PATH="$M4_SECRET_INVENTORY_PATH" python3 tests/e2e/assert_report_privacy.py
# Freeze original40 reports and run their ten existing API response validators.
xvfb-run --auto-servernum npx playwright test --config tests/e2e/playwright.d06.config.ts --headed
E2E_FIXTURE_PATH="$M4_SECRET_INVENTORY_PATH" python3 tests/e2e/assert_report_privacy.py
```

The two new cases (one each on desktop and Pixel7) exercise real normal session
login, cookie protection, read-only recommendation, explicit human selection and
confirmation, real designated approval, ordinary and approved replacement,
three-resource occupation, genuine stale-generation conflict, unknown-result
recovery through actual committed response loss and real CSRF refusal, predeparture
revoke, immutable history, DRIVER and non-designated ADMIN refusal and the permanent
v1 fence. Explicit safe screenshots cover confirmation, occupation and revoked
history. No request keys, request JSON, credentials, headers or private photographs
are attached. Browser observations do not replace the backend transaction and
concurrency tests.

Success buckets `d06-v2-success-responses.json` are validated only against the
three unchanged draft success schemas. Domain errors are recorded separately as
`d06-harness-error-responses.json` and use an explicitly **non-formal** harness
schema. A real VERSION_CONFLICT is never relabeled POLICY_NOT_CONFIRMED. Formal
positive activation, production issuance persistence and unfinished formal error
contracts remain BLOCKED/PENDING.

```sh
python3 tests/contracts/validate_d06_v2_success_contract.py \
  --responses 'test-results/**/d06-v2-success-responses.json'
python3 tests/contracts/validate_d06_harness_error_contract.py \
  --responses 'test-results/**/d06-harness-error-responses.json'
```

## Real JVM restart and durable original issuance replay

The main browser phase writes each first real issue request and original actor
only into the private0600 handoff. Do not export it. Record a three-ledger count /
whole-row textual-SHA snapshot, then **actually restart the owned backend JVM** and
wait for health. No test control endpoint or in-memory reconstruction substitutes
for this step.

```sh
python3 tests/e2e/d06-restart-state.py --source-env "$D06_PRIVATE/source.env" \
  --output "$D06_PRIVATE/restart-before.json"
docker compose --env-file "$D06_PRIVATE/source.env" restart backend
docker compose --env-file "$D06_PRIVATE/source.env" up --detach --wait --wait-timeout 180 backend
# The main D06 report must already be privacy-checked and frozen before this invocation.
xvfb-run --auto-servernum npx playwright test --config tests/e2e/playwright.d06-restart.config.ts --headed
python3 tests/e2e/d06-restart-state.py --source-env "$D06_PRIVATE/source.env" \
  --compare "$D06_PRIVATE/restart-before.json" --output "$D06_PRIVATE/restart-after.json"
E2E_FIXTURE_PATH="$M4_SECRET_INVENTORY_PATH" python3 tests/e2e/assert_report_privacy.py
```

The restarted two cases log in again with the original designated actor, obtain
fresh CSRF and submit the same private path/body/key. They require byte-identical
original narrow Approval JSON, approval UUID, generation and expiry plus a true
replay header. The separate actual restart/readiness logs and changed backend
StartedAt support process evidence; a reused Docker container ID does not mean the
JVM was not restarted. Exact three-table row-state comparison proves no new or
changed approval/binding/harness receipt. It does not claim a complete DML audit.
The strict success validator requires all three schemas overall: validate the
frozen main-phase and restarted-phase success buckets together; the restart phase
alone intentionally contains only an Approval envelope.

After these reports are frozen, run the sixteen existing restore-tool units and
the unchanged full M4 integration drill with restore port18445, its original ten
HTTP validators, then the complete combined-inventory privacy guard. The existing
51-table checker covers only `logistics`; the three-ledger restart helper separately
includes `d06_harness.issue_receipt`. Showcase remains a separate local build and
browser suite, never a substitute for this real PostgreSQL lifecycle.

On every outcome preserve the raw command/stdout/stderr/ExitCode and failed reports.
Cleanup the M4 drill's registered resources using its existing `--cleanup-only`
command while its source environment and registry still exist. Only then teardown
this owned source project and volume. Keep the complete inventory until every
retained report/archive passes privacy, then remove private source/fixture/inventory/
handoff files. Never teardown another project, delete another workspace, or hide a
cleanup failure. No CI, PR, main merge, paid resource, deployment or LG-PRD-005.
