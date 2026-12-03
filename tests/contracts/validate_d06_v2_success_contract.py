"""Validate isolated D06 success bodies against the unchanged, non-exposed v2 draft."""
from __future__ import annotations

import argparse
import hashlib
import json

import yaml

from d06_contract_common import ROOT, fail, local_references_only, schema_validators, validate_responses

SPEC_PATH = ROOT / "docs/06_api/tms-production-draft-openapi.yaml"
SPEC_SHA256 = "4e8f895690fee8a93297c7f4d7aa24a1a63f4a0df8259025244d75369a70fbd0"
URI = "urn:xk:d06:unchanged-production-draft:0.0.4"
RESPONSES = {"RecommendationsEnvelope", "ApprovalEnvelope", "DispatchResultEnvelope"}
SCHEMAS = {
    "PolicyDenied", "ExceptionRequest", "ConfirmRequest", "ReassignRequest", "RevokeRequest",
    "Candidate", "Recommendations", "Approval", "DispatchResult",
    "RecommendationsEnvelope", "ApprovalEnvelope", "DispatchResultEnvelope",
}
OPERATIONS = {
    ("/api/v2/tms/tasks/{taskId}/recommendations", "get"): ("RecommendationsEnvelope", None),
    ("/api/v2/tms/tasks/{taskId}/dispatch-exceptions", "post"): ("ApprovalEnvelope", "ExceptionRequest"),
    ("/api/v2/tms/tasks/{taskId}/dispatch-confirmations", "post"): ("DispatchResultEnvelope", "ConfirmRequest"),
    ("/api/v2/tms/dispatches/{id}/reassign", "post"): ("DispatchResultEnvelope", "ReassignRequest"),
    ("/api/v2/tms/dispatches/{id}/revoke", "post"): ("DispatchResultEnvelope", "RevokeRequest"),
}
METHODS = {"get", "put", "post", "delete", "options", "head", "patch", "trace"}


class UniqueLoader(yaml.SafeLoader):
    pass


def unique_mapping(loader, node):
    result = {}
    for key_node, value_node in node.value:
        key = loader.construct_object(key_node)
        if key in result:
            fail("The pinned v2 draft repeats a YAML property")
        result[key] = loader.construct_object(value_node)
    return result


UniqueLoader.add_constructor("tag:yaml.org,2002:map", unique_mapping)


def load_contract():
    try:
        raw = SPEC_PATH.read_bytes()
        if hashlib.sha256(raw).hexdigest() != SPEC_SHA256:
            fail("The preserved v2 draft bytes changed; do not repin without an explicit contract review")
        spec = yaml.load(raw.decode("utf-8"), Loader=UniqueLoader)
        if (spec["openapi"] != "3.1.0" or spec["info"]["version"] != "0.0.4-draft"
                or "no success response is enabled" not in spec["info"]["description"]):
            fail("Expected the unchanged future-only, non-exposed production draft")
        local_references_only(spec)
        schemas = spec["components"]["schemas"]
        operations = {(path, method): operation for path, item in spec["paths"].items()
                      for method, operation in item.items() if method in METHODS}
        if set(schemas) != SCHEMAS or set(operations) != set(OPERATIONS):
            fail("Expected exactly the five future paths and twelve preserved schemas")
        for identity, operation in operations.items():
            response, request = OPERATIONS[identity]
            if operation.get("security") != [{"session": []}] or set(operation["responses"]) != {"200", "401", "403", "409"}:
                fail("Future draft Session or response declarations changed")
            if operation["responses"]["200"]["content"]["application/json"]["schema"] != {"$ref": f"#/components/schemas/{response}"}:
                fail("Future success envelope declaration changed")
            if request:
                if (operation["requestBody"].get("required") is not True
                        or operation["requestBody"]["content"]["application/json"]["schema"] != {"$ref": f"#/components/schemas/{request}"}):
                    fail("Future write request declaration changed")
                refs = {item.get("$ref") for item in operation["parameters"] if "$ref" in item}
                if refs != {"#/components/parameters/Csrf", "#/components/parameters/Idempotency"}:
                    fail("Future write Session/CSRF/idempotency declarations changed")
    except (OSError, UnicodeError, yaml.YAMLError, KeyError, TypeError, AttributeError):
        fail("Cannot read the preserved future-only v2 draft")
    return schema_validators(spec, URI, schemas)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--responses", nargs="+", help="Glob(s) of original sanitized [{schema,value}] response bodies")
    group.add_argument("--static-only", action="store_true", help="Audit pinned metadata only; actual HTTP is explicitly NOT RUN")
    args = parser.parse_args()
    contracts = load_contract()
    if args.static_only:
        print(json.dumps({"draft": "0.0.4-draft", "sourceSha256": SPEC_SHA256,
                          "schemaAudit": "PASS", "HTTP": "NOT RUN", "productionActivation": "BLOCKED"}))
        return
    validate_responses(args.responses or ["test-results/**/d06-v2-success-responses.json"], RESPONSES, contracts,
                       label="D06_ISOLATED_FUTURE_SUCCESS_ONLY_NOT_PRODUCTION_ACTIVATION", required_schemas=RESPONSES)


if __name__ == "__main__":
    main()
