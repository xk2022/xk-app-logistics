# D06 isolated HTTP body validation

These validators do not expose an API or approve a customer policy. The existing
production draft stays `0.0.4-draft`, explicitly non-exposed, with its original
SHA-256 `4e8f895690fee8a93297c7f4d7aa24a1a63f4a0df8259025244d75369a70fbd0`.
No existing API specification or validator is changed by these additions.

The success collector contains only original response bodies in exact
`[{"schema":"...","value":{...}}]` records. Its allowlist is
`RecommendationsEnvelope`, `ApprovalEnvelope` and `DispatchResultEnvelope`.
The validator audits the pinned five-path metadata and twelve component schemas,
then validates all actual success bodies against the unchanged draft. At least
one of each success schema must be present across the matched evidence files.
The five HTTP path/status, actor, CSRF, source version, replay and transaction
properties remain real scenario/IT assertions; body schema checks alone do not
prove those properties or production readiness.

Actual domain conflicts cannot be relabeled `POLICY_NOT_CONFIRMED` to fit the
future draft's only declared policy-denial shape. The separate
`D06HarnessErrorEnvelope` is explicitly **NON_FORMAL_ISOLATED_D06_HARNESS_ONLY**.
It describes the test bridge's common security/TMS errors and named harness
errors. `E1601`–`E1609` must retain their exact existing reason mapping;
validation errors retain their typed field map, and the bridge's generic write
failure exposes neither SQL nor internal exception detail. An uppercase domain
reason in `HARNESS_CONFLICT` is a structural test format, not an approved formal
v2 error registry. Exact semantic reason assertions belong to the scenario/IT.

Using the existing hash-pinned `tests/contracts/requirements.txt` environment:

```sh
python tests/contracts/validate_d06_v2_success_contract.py \
  --responses 'test-results/**/d06-v2-success-responses.json'
python tests/contracts/validate_d06_harness_error_contract.py \
  --responses 'test-results/**/d06-harness-error-responses.json'
```

No match, an empty file, duplicate JSON keys, nonfinite numbers, invalid Unicode,
an unknown schema, extra record metadata or an invalid body returns nonzero.
JSON Schema retrieval is disabled. Error diagnostics never print submitted
values, raw response bodies, request headers, credentials or idempotency keys.
Both scripts offer `--static-only` for metadata inspection, which explicitly
reports actual HTTP as **NOT RUN** rather than a successful integration result.

The normal/Showcase separation check always rejects the acceptance marker,
entry/client identities, test route prefix and test-only launcher markers in
either ordinary output. The existing offline-demo CSP/provenance/module checks
and optional normal-byte baseline remain in force. After building the separate
acceptance output, use:

```sh
node tests/showcase/assert-build-separation.mjs --acceptance
```

The extra flag checks `frontend/dist-acceptance/acceptance-build.json`, the actual
independent entry/client/workbench modules and local-only HTML scripts. It also
requires the acceptance entry to exclude the normal application entry, Showcase
offline model and unit-test sources. Existing callers without the flag continue
to run all prior checks and the new exclusion checks; they do not falsely claim
the third output was built or verified.
