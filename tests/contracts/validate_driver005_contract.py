"""Validate actual isolated NON_FORMAL_005 responses; never enable a production route."""
from __future__ import annotations

import argparse
import datetime as dt
from decimal import Decimal
import glob
import hashlib
import json
from pathlib import Path
import re
import sys

import jsonschema
from referencing import Registry, Resource
from referencing.exceptions import NoSuchResource, Unresolvable
from referencing.jsonschema import DRAFT202012

ROOT = Path(__file__).resolve().parents[2]
CONTRACT = ROOT / "docs/06_api/driver-execution-v2-draft.json"
CONTRACT_SHA256 = "b5f66a3d219e1b3132fc79ae3627ef80e02e43289fc3b617238a3155053b6e76"
URI = "urn:xk:driver-execution:non-formal-005:0.1.0"
BASE = "/api/v2/tms/driver/tasks"
PROTOCOL = "NON_FORMAL_005"
SCHEMAS = ("Driver005TaskListEnvelope", "Driver005DetailEnvelope",
           "Driver005ResultEnvelope", "Driver005ErrorEnvelope")
OPERATIONS = {"accept": "ACK", "depart": "DEPART", "progress": "PROGRESS",
              "arrive": "ARRIVE", "completion-submissions": "SUBMIT",
              "photos": "UPLOAD_PHOTO", "exceptions": "REPORT_EXCEPTION",
              "exception-supplements": "SUPPLEMENT"}
PHASES = {"WAITING": 0, "DEPARTED": 1, "IN_PROGRESS": 2, "AWAITING_COMPLETION": 3}
METHODS = {"GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS"}
UUID_RE = re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\Z")
SEGMENT_RE = re.compile(r"[A-Za-z0-9_-]{1,100}\Z")
MAX_FILE_BYTES = 16 * 1024 * 1024
MAX_RECORDS = 250000
CHECKER = jsonschema.FormatChecker()


class EvidenceError(Exception):
    """Safe fixed diagnostics only; submitted values must never enter this exception."""


def require(condition, message):
    if not condition:
        raise EvidenceError(message)


@CHECKER.checks("date-time")
def date_time(value):
    if not isinstance(value, str):
        return True
    match = re.fullmatch(
        r"([0-9]{4}-[0-9]{2}-[0-9]{2})[Tt](?:[01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9]"
        r"(?:\.[0-9]+)?(?:[Zz]|[+-](?:[01][0-9]|2[0-3]):[0-5][0-9])", value)
    try:
        return bool(match and dt.date.fromisoformat(match[1]))
    except ValueError:
        return False


@CHECKER.checks("uuid")
def uuid(value):
    return not isinstance(value, str) or UUID_RE.fullmatch(value) is not None


def unique_properties(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, "Duplicate JSON property")
        result[key] = value
    return result


def no_constants(_value):
    raise EvidenceError("Non-finite JSON number")


def unicode_only(value):
    if isinstance(value, str):
        value.encode("utf-8", errors="strict")
    elif isinstance(value, dict):
        for key, child in value.items():
            unicode_only(key)
            unicode_only(child)
    elif isinstance(value, list):
        for child in value:
            unicode_only(child)


def read_json(path):
    require(not path.is_symlink() and path.is_file(), "Evidence must be a regular non-symlink file")
    require(path.stat().st_size <= MAX_FILE_BYTES, "Evidence file exceeds the bounded input size")
    value = json.loads(path.read_text(encoding="utf-8"), parse_float=Decimal,
                       parse_constant=no_constants, object_pairs_hook=unique_properties)
    unicode_only(value)
    return value


def local_references(document):
    def visit(value, root=False):
        if isinstance(value, dict):
            if "$id" in value:
                require(root and value["$id"] == URI, "Contract resource identity changed")
            for keyword in ("$ref", "$dynamicRef"):
                if keyword in value:
                    ref = value[keyword]
                    require(isinstance(ref, str) and ref.startswith("#/"), "Only offline local references are allowed")
                    node = document
                    for part in ref[2:].split("/"):
                        part = part.replace("~1", "/").replace("~0", "~")
                        require(isinstance(node, dict) and part in node, "Unresolved local contract reference")
                        node = node[part]
            for child in value.values():
                visit(child)
        elif isinstance(value, list):
            for child in value:
                visit(child)
    visit(document, True)


def no_retrieval(uri):
    raise NoSuchResource(ref=uri)


def load_validators():
    raw = CONTRACT.read_bytes()
    require(hashlib.sha256(raw).hexdigest() == CONTRACT_SHA256,
            "Independent 005 contract bytes changed; an explicit contract review and pin update are required")
    document = read_json(CONTRACT)
    require(document.get("$schema") == "https://json-schema.org/draft/2020-12/schema"
            and document.get("x-engineering-status") == "ENGINEERING_ONLY_ACTIVATION_BLOCKED"
            and document.get("x-protocol") == PROTOCOL and document.get("x-route-base") == BASE,
            "Expected the independent non-formal isolated 005 contract")
    local_references(document)
    jsonschema.Draft202012Validator.check_schema(document)
    registry = Registry(retrieve=no_retrieval).with_resource(
        URI, Resource.from_contents(document, default_specification=DRAFT202012))
    return {name: jsonschema.Draft202012Validator(
        {"$ref": f"{URI}#/$defs/{name}"}, registry=registry, format_checker=CHECKER)
        for name in SCHEMAS}


def input_paths(patterns):
    paths = set()
    for pattern in patterns:
        target = pattern if Path(pattern).is_absolute() else str(ROOT / pattern)
        paths.update(Path(value) for value in glob.glob(target, recursive=True))
    require(bool(paths), "No actual response evidence matched; HTTP validation is NOT RUN")
    require(len(paths) <= 512, "Too many evidence input files")
    resolved = [path.resolve() for path in paths]
    require(len(set(resolved)) == len(resolved), "Evidence inputs alias the same file")
    return sorted(paths)


def route(path, *, positive):
    require(isinstance(path, str) and len(path) <= 350 and path.startswith(BASE), "Invalid isolated response path")
    suffix = path[len(BASE):]
    if not suffix:
        return "list", None, None
    require(suffix.startswith("/"), "Response path is outside the isolated prefix")
    parts = suffix[1:].split("/")
    require(len(parts) in (1, 2, 4) and all(SEGMENT_RE.fullmatch(part) for part in parts),
            "Only bounded recognized response route templates may be captured")
    assignment = parts[0]
    if positive:
        require(UUID_RE.fullmatch(assignment) is not None, "Successful response has an invalid assignment identifier")
    if len(parts) == 1:
        return "detail", assignment, None
    if len(parts) == 2:
        require(parts[1] in OPERATIONS, "Unknown isolated operation route")
        return OPERATIONS[parts[1]], assignment, None
    require(parts[1] == "photos" and parts[3] == "content", "Unknown isolated content route")
    if positive:
        require(UUID_RE.fullmatch(parts[2]) is not None, "Successful content response has an invalid photo identifier")
    return "content", assignment, parts[2]


def headers(value):
    require(isinstance(value, dict) and set(value) <= {"engineeringProtocol", "replayed", "cacheControl", "nosniff"},
            "Only explicitly safe response headers may be captured")
    require({"engineeringProtocol", "cacheControl", "nosniff"} <= set(value),
            "Captured headers must retain isolated protocol and private-response protections")
    # The Java recorder retains an explicit null when an error has no replay
    # header; it represents absence and must never be accepted as replay proof.
    require(all(isinstance(item, str) or key == "replayed" and item is None
                for key, item in value.items()), "Safe response header values must be strings")
    expected = {"engineeringProtocol": PROTOCOL, "cacheControl": "private, no-store, max-age=0", "nosniff": "nosniff"}
    for key, expected_value in expected.items():
        if key in value:
            require(value[key] == expected_value, "Isolated protocol or private-response protection header mismatch")
    if "replayed" in value and value["replayed"] is not None:
        require(value["replayed"] in ("true", "false"), "Invalid idempotency replay response header")


def event(value):
    require(value["fromVersion"] == PHASES[value["fromPhase"]]
            and value["toVersion"] == PHASES[value["toPhase"]], "Event phase/version mismatch")
    if value["action"] in ("UPLOAD_PHOTO", "REPORT_EXCEPTION", "SUPPLEMENT"):
        require(value["fromPhase"] == value["toPhase"] and value["fromVersion"] == value["toVersion"],
                "Evidence-only event changed execution phase or version")


def case(value):
    history = value["history"]
    require(len({item["id"] for item in history}) == len(history), "Duplicate exception history identity")
    reports = [item for item in history if item["action"] == "REPORT_EXCEPTION"]
    require(len(reports) == 1 and reports[0]["reason"] == value["reason"]
            and reports[0]["occurredAt"] == value["reportedAt"], "Original exception audit report mismatch")
    for item in history:
        if item["action"] != "REPORT_EXCEPTION":
            require(item["toVersion"] == item["fromVersion"] + 1, "Exception history version mismatch")
        if item["action"] == "SUPPLEMENT_REQUESTED":
            require(item["requestId"] == item["id"], "Supplement request audit identity mismatch")
    require(max(item["toVersion"] for item in history) == value["version"], "Exception history does not attest current case version")
    active = value["activeRequest"]
    if active is not None:
        require(active["caseVersion"] == value["version"], "Active supplement request version mismatch")
        requests = [item for item in history if item["action"] == "SUPPLEMENT_REQUESTED" and item["id"] == active["id"]]
        require(len(requests) == 1 and requests[0]["reason"] == active["reason"]
                and requests[0]["occurredAt"] == active["requestedAt"], "Active supplement request lacks its original audit record")


def identity(value, assignment, task, generation):
    require(value["assignmentId"] == assignment and value["generation"] == generation,
            "Nested assignment or generation mismatch")
    if "taskId" in value:
        require(value["taskId"] == task, "Nested task identity mismatch")


def result(value, operation, assignment, timestamp):
    require(value["assignmentId"] == assignment, "Result assignment does not match response route")
    ev = value["event"]
    execution = value["execution"]
    event(ev)
    require(ev["action"] == operation and ev["toPhase"] == execution["phase"]
            and ev["toVersion"] == execution["version"], "Result action or execution state mismatch")
    require(ev["occurredAt"] == timestamp, "Write envelope does not retain original server event time")
    if operation == "ACK":
        require(execution["acceptedAt"] == timestamp, "Acceptance time differs from original event time")
    if operation == "DEPART":
        require(execution["departedAt"] == timestamp, "Departure time differs from original event time")
    if value["photo"] is not None:
        photo = value["photo"]
        identity(photo, assignment, value["taskId"], value["generation"])
        require(photo["executionVersion"] == execution["version"] and photo["verifiedAt"] == timestamp
                and ev["photoIds"] == [photo["id"]] and ev["exceptionId"] == photo["exceptionId"],
                "Uploaded photo is not bound to its original result event")
    if value["exception"] is not None:
        exception = value["exception"]
        case(exception)
        identity(exception, assignment, value["taskId"], value["generation"])
        require(exception["id"] == ev["exceptionId"] and exception["status"] == "OPEN"
                and exception["reportedExecutionVersion"] <= execution["version"], "Exception result scope or status mismatch")
        audit = [item for item in exception["history"] if item["id"] == ev["id"]]
        require(len(audit) == 1 and audit[0]["action"] == operation and audit[0]["occurredAt"] == timestamp
                and audit[0]["photoIds"] == ev["photoIds"], "Exception result lacks the corresponding immutable event")
        if operation == "REPORT_EXCEPTION":
            require(exception["version"] == 0 and exception["reportedAt"] == timestamp
                    and exception["reportedExecutionVersion"] == execution["version"], "New exception report state mismatch")
    if value["submission"] is not None:
        submission = value["submission"]
        require(submission["submittedAt"] == timestamp == execution["submittedAt"]
                and submission["executionVersion"] == execution["version"], "Pending completion submission witness mismatch")


def detail(value, assignment):
    task = value["task"]
    require(task["assignmentId"] == assignment, "Detail assignment does not match response route")
    for collection in (value["photos"], value["exceptions"]):
        require(len({item["id"] for item in collection}) == len(collection), "Duplicate detail evidence identity")
        for item in collection:
            identity(item, assignment, task["taskId"], task["generation"])
            version = item.get("executionVersion", item.get("reportedExecutionVersion"))
            require(version <= task["execution"]["version"], "Evidence belongs to a future execution version")
    if not value["policy"]["canReadPhotos"]:
        require(not value["photos"], "Photo metadata disclosed despite denied photo-read policy")
    for exception in value["exceptions"]:
        case(exception)
    history = value["history"]
    require(len({item["id"] for item in history}) == len(history), "Duplicate execution event identity")
    for item in history:
        event(item)
        require(item["toVersion"] <= task["execution"]["version"], "Detail history belongs to a future execution version")


def validate_records(paths, validators):
    counts = dict.fromkeys(SCHEMAS, 0)
    actions = set()
    total = 0
    with_headers = 0
    for path in paths:
        records = read_json(path)
        require(isinstance(records, list) and bool(records), "JSON response evidence must be a nonempty record array")
        for record in records:
            require(isinstance(record, dict) and {"schema", "status", "method", "path", "value"} <= set(record)
                    and set(record) <= {"schema", "status", "method", "path", "value", "headers", "deliveredToClient"},
                    "Unexpected response capture fields; request or authentication data is forbidden")
            name = record["schema"]
            require(isinstance(name, str) and name in SCHEMAS, "Unknown response schema identity")
            status = record["status"]
            require(type(status) is int and 100 <= status <= 599, "Invalid captured HTTP status")
            require(record["method"] in METHODS, "Invalid captured HTTP method")
            if "deliveredToClient" in record:
                require(type(record["deliveredToClient"]) is bool, "Invalid delivery provenance flag")
            if "headers" in record:
                headers(record["headers"])
                with_headers += 1
            positive = name != "Driver005ErrorEnvelope"
            operation, assignment, _photo = route(record["path"], positive=positive)
            require((positive and status == 200) or (not positive and 400 <= status <= 599), "Envelope and HTTP status mismatch")
            error = next(validators[name].iter_errors(record["value"]), None)
            require(error is None, "Actual response failed its independent JSON Schema")
            value = record["value"]
            if not positive:
                require(value["code"] == "HARNESS_005_" + value["data"]["reason"], "Error registry code/reason mismatch")
            elif name == "Driver005TaskListEnvelope":
                require(operation == "list" and record["method"] == "GET", "Task-list response route mismatch")
                data = value["data"]
                require(len({item["assignmentId"] for item in data}) == len(data), "Duplicate task-list assignment identity")
            elif name == "Driver005DetailEnvelope":
                require(operation == "detail" and record["method"] == "GET", "Task-detail response route mismatch")
                detail(value["data"], assignment)
            else:
                require(operation in OPERATIONS.values() and record["method"] == "POST", "Write result route mismatch")
                result(value["data"], operation, assignment, value["timestamp"])
                actions.add(operation)
            total += 1
            require(total <= MAX_RECORDS, "Too many actual response records")
            counts[name] += 1
    require(all(counts.values()), "Required response schema bucket is empty; aggregate validation is incomplete")
    return {"responseRecords": total, "responseFiles": len(paths), "schemaCounts": counts,
            "capturedSafeHeaderRecords": with_headers, "observedWriteActions": sorted(actions)}


def validate_binary(paths):
    count = 0
    for path in paths:
        records = read_json(path)
        require(isinstance(records, list) and bool(records), "Binary response proofs must be a nonempty array")
        for record in records:
            require(isinstance(record, dict) and set(record) == {"status", "path", "contentType", "byteSize", "sha256", "cacheControl", "nosniff"},
                    "Binary proof may contain only private response metadata, never file bytes or provider URLs")
            require(type(record["status"]) is int and record["status"] == 200, "Only actual successful binary read proofs are accepted")
            operation, _assignment, _photo = route(record["path"], positive=True)
            require(operation == "content" and record["contentType"] in ("image/jpeg", "image/png"), "Binary proof route or media mismatch")
            require(type(record["byteSize"]) is int and 1 <= record["byteSize"] <= 5242880, "Binary proof byte-size mismatch")
            require(isinstance(record["sha256"], str) and re.fullmatch("[0-9a-f]{64}", record["sha256"]), "Binary proof SHA-256 metadata mismatch")
            require(record["cacheControl"] == "private, no-store, max-age=0" and record["nosniff"] == "nosniff", "Binary private-read protection header mismatch")
            count += 1
            require(count <= MAX_RECORDS, "Too many binary response proofs")
    return count


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--responses", nargs="+", required=True, help="Glob(s) of actual sanitized JSON response record arrays")
    parser.add_argument("--binary-proofs", nargs="+", help="Optional separate metadata arrays from actual private photo reads")
    args = parser.parse_args()
    validators = load_validators()
    summary = validate_records(input_paths(args.responses), validators)
    binary_count = validate_binary(input_paths(args.binary_proofs)) if args.binary_proofs else None
    print(json.dumps({"scope": "NON_FORMAL_005_ISOLATED_ACTUAL_RESPONSE_SCHEMA",
                      "contractSha256": CONTRACT_SHA256, "jsonResponseSchema": "PASS", **summary,
                      "binaryMetadataSchema": "PASS" if binary_count is not None else "NOT RUN",
                      "binaryResponseProofs": binary_count,
                      "productionActivation": "BLOCKED",
                      "proofBoundary": "Counts are HTTP response records, not test cases. Schema and supplied metadata do not prove actual file integrity, permissions, transactions, resource release, or production approval."}, sort_keys=True))


if __name__ == "__main__":
    try:
        main()
    except (EvidenceError, OSError, UnicodeError, ValueError, TypeError, KeyError,
            RecursionError, jsonschema.SchemaError, Unresolvable):
        # Do not print paths, schema error.message, arbitrary property names, input values,
        # requests, cookies, CSRF material, idempotency keys or provider information.
        print("NON_FORMAL_005 contract validation FAILED; inspect the controlled inputs privately.", file=sys.stderr)
        raise SystemExit(1)
