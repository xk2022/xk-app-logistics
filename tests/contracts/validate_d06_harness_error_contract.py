"""Validate isolated D06 harness errors; this is not an approved formal v2 error registry."""
from __future__ import annotations

import argparse
import json

from d06_contract_common import ROOT, fail, load_json, local_references_only, schema_validators, validate_responses

PATH = ROOT / "tests/contracts/d06-harness-error-schema.json"
URI = "urn:xk:d06:harness-errors:non-formal:1"
NAME = "D06HarnessErrorEnvelope"


def load_contract():
    document = load_json(PATH)
    if (not isinstance(document, dict) or document.get("$id") != URI
            or document.get("x-scope") != "NON_FORMAL_ISOLATED_D06_HARNESS_ONLY"
            or set(document.get("$defs", {})) != {NAME}):
        fail("Expected the explicitly non-formal isolated harness error contract")
    local_references_only(document, root_id=URI)
    return schema_validators(document, URI, document["$defs"])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--responses", nargs="+", help="Glob(s) of original sanitized [{schema,value}] error bodies")
    group.add_argument("--static-only", action="store_true", help="Audit metadata only; actual HTTP is explicitly NOT RUN")
    args = parser.parse_args()
    contracts = load_contract()
    if args.static_only:
        print(json.dumps({"scope": "NON_FORMAL_ISOLATED_D06_HARNESS_ONLY", "schemaAudit": "PASS", "HTTP": "NOT RUN",
                          "formalErrorRegistry": "PENDING_NOT_DEFINED_BY_THIS_SCHEMA"}))
        return
    validate_responses(args.responses or ["test-results/**/d06-harness-error-responses.json"], {NAME}, contracts,
                       label="NON_FORMAL_ISOLATED_D06_HARNESS_ERRORS", required_schemas={NAME})


if __name__ == "__main__":
    main()
