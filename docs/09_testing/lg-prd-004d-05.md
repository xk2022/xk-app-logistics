# LG-PRD-004D-05 validation

Status: affected engineering verification passed; awaiting independent engineering
management acceptance. Production activation remains blocked.

The accepted D04 baseline is
`e770087a6cf7195e0dfd959c50e27f25131ca9e3` (tree
`d64a9e39a710aea0fdd5d0e98e8c1e0712a7e3c2`). Its independent management closure
was persisted in the private delivery repository. Historical 1,117 evidence
payloads plus 393 management payloads remain unchanged; original scanner Exit 1
is retained. Historical complete suites were not rerun to reconstruct evidence.

This package uses isolated synthetic PostgreSQL data only. Its service and allow
providers are unregistered, the ordinary policy rejects, and v2 remains denied.
See [the transaction contract](../08_development/production-dispatch-transactions.md).

CI, browser E2E, full historical regression, deployment, main merge and formal
policy activation are NOT RUN for this package. CI is prohibited by the delivery
instruction. Customer qualification matrices, designated approvers and approved
exception rules remain unavailable; no production permission is inferred.

Raw commands, stdout/stderr, exit codes, JUnit XML, source pins, tool versions,
security reports and SHA256SUMS are retained in the controlled private delivery
repository. Any failed engineering attempts remain separate from final results.

## Actual affected verification

The effective final result is **149 distinct JUnit PASS (25 unit + 124 integration)
plus 16 tool PASS = 165 PASS, 0 unresolved FAIL, 0 skipped selected cases**. Repeated
cases are counted once. This is not a full historical regression result.

- New D05: six validation/default-policy units and 44 real PostgreSQL cases,
  including assign/reassign/revoke, three-resource occupation, nullable trailer,
  fresh facts after recommendation, original-byte replay, true lock-wait expiry,
  ordinary/replacement approval integration, concurrency and full rollback.
- Compatibility: 37 D04 approval cases, 39 v1 dispatch cases, empty initialization,
  nonempty V16→V17 upgrade, FMS module boundary and actual v2 HTTP denial.
- Restore tooling: all 16 standard-library cases, preserving its existing 12
  security checks while validating the current 51-table / V1–V17 inventory.

The first clean verify compiled and passed 25 units, but V17's three ungrouped
CASE expressions caused SQLState 42601 during context initialization. Its 124
integration XML errors do not attest executed behavior. The failing SQL and raw
outputs are preserved. Parenthesizing those expressions corrected the syntax
without editing V1–V16.

The next clean verify passed 25 units and 123 integration cases. IT20 correctly
returned E0401 for an unusable forced-password-change account whose temporary
credential expiry was absent; the test incorrectly expected E0403. Only that
precise assertion and its explanatory comment changed. A necessary targeted
clean verify then passed six repeated units and corrected IT20. Original failed
reports remain unchanged; the final effective list selects IT20 from the corrected
run, and the other successful cases from the preceding run. No repeated case is
added to the total.

Maven compilation and packaging succeeded with Java 21, Spring Boot 4.1.3,
Hibernate 7.4.15.Final and pinned PostgreSQL 17.12. Migration verification preserves
all 48 legacy business-table row hashes/column definitions and 16 existing Flyway
checksums; both new ledgers start empty. New writes remain synthetic test-only.
