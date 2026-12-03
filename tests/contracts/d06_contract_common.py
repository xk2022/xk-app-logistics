"""Offline, body-only validation helpers for isolated D06 acceptance evidence."""
from __future__ import annotations

import datetime as dt
from decimal import Decimal, DecimalException
import glob
import json
from pathlib import Path
import re

import jsonschema
from jsonschema import validators
from referencing import Registry, Resource
from referencing.exceptions import NoSuchResource
from referencing.jsonschema import DRAFT202012

ROOT = Path(__file__).resolve().parents[2]
MAX_EVIDENCE_BYTES = 16 * 1024 * 1024
CHECKER = jsonschema.FormatChecker()


def fail(message):
    raise SystemExit(message)


@CHECKER.checks("date-time")
def valid_date_time(value):
    if not isinstance(value, str):
        return True
    match = re.fullmatch(
        r"([0-9]{4}-[0-9]{2}-[0-9]{2})[Tt]([01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9]"
        r"(?:\.[0-9]+)?(?:[Zz]|[+-]([01][0-9]|2[0-3]):[0-5][0-9])", value,
    )
    try:
        return bool(match and dt.date.fromisoformat(match[1]))
    except ValueError:
        return False


def exact_integer(checker, value):
    if isinstance(value, Decimal):
        return value.is_finite() and value == value.to_integral_value()
    return jsonschema.Draft202012Validator.TYPE_CHECKER.is_type(value, "integer")


ExactValidator = validators.extend(
    jsonschema.Draft202012Validator,
    type_checker=jsonschema.Draft202012Validator.TYPE_CHECKER.redefine("integer", exact_integer),
)


def reject_duplicates(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("Duplicate JSON property")
        result[key] = value
    return result


def reject_constant(_value):
    raise ValueError("Non-finite JSON constant")


def require_unicode(value):
    if isinstance(value, str):
        value.encode("utf-8", errors="strict")
    elif isinstance(value, dict):
        for key, child in value.items():
            require_unicode(key)
            require_unicode(child)
    elif isinstance(value, list):
        for child in value:
            require_unicode(child)


def load_json(path):
    try:
        if path.is_symlink() or not path.is_file() or path.stat().st_size > MAX_EVIDENCE_BYTES:
            fail("D06 JSON evidence must be a bounded regular file")
        value = json.loads(path.read_text(encoding="utf-8"), parse_float=Decimal,
                           parse_constant=reject_constant, object_pairs_hook=reject_duplicates)
        require_unicode(value)
        return value
    except (OSError, ValueError, UnicodeError, RecursionError, DecimalException):
        fail("D06 evidence is not valid unique-property UTF-8 JSON")


def local_references_only(document, *, root_id=None):
    def visit(value, at_root=False):
        if isinstance(value, dict):
            if "$id" in value and (not at_root or value["$id"] != root_id):
                fail("D06 schema must not redefine its offline resource identity")
            for keyword in ("$ref", "$dynamicRef"):
                if keyword not in value:
                    continue
                reference = value[keyword]
                if not isinstance(reference, str) or not reference.startswith("#/"):
                    fail("D06 schema contains a forbidden reference; retrieval is disabled")
                target = document
                for part in reference[2:].split("/"):
                    part = part.replace("~1", "/").replace("~0", "~")
                    if not isinstance(target, dict) or part not in target:
                        fail("D06 schema contains an unresolved local reference")
                    target = target[part]
            for child in value.values():
                visit(child)
        elif isinstance(value, list):
            for child in value:
                visit(child)
    visit(document, True)


def deny_remote(uri):
    raise NoSuchResource(ref=uri)


def schema_validators(document, uri, schemas):
    registry = Registry(retrieve=deny_remote).with_resource(
        uri, Resource.from_contents(document, default_specification=DRAFT202012),
    )
    result = {}
    for name, schema in schemas.items():
        try:
            jsonschema.Draft202012Validator.check_schema(schema)
        except jsonschema.SchemaError:
            fail("D06 schema metadata is invalid")
        prefix = "#/$defs/" if "$defs" in document else "#/components/schemas/"
        result[name] = ExactValidator({"$ref": f"{uri}{prefix}{name}"},
                                      registry=registry, format_checker=CHECKER)
    return result


def validate_responses(patterns, known_schemas, validators_by_name, *, label, required_schemas=()):
    paths = sorted({Path(value) for pattern in patterns
                    for value in glob.glob(str(ROOT / pattern), recursive=True)})
    if not paths:
        fail(f"No {label} response evidence matched; HTTP validation was NOT RUN")
    count = 0
    observed = set()
    for path in paths:
        records = load_json(path)
        if not isinstance(records, list) or not records:
            fail(f"{label} response evidence must be a nonempty array")
        for index, record in enumerate(records):
            if (not isinstance(record, dict) or set(record) != {"schema", "value"}
                    or not isinstance(record["schema"], str) or record["schema"] not in known_schemas):
                fail(f"{label} record must contain only an allowed schema and its original response body")
            name = record["schema"]
            error = next(validators_by_name[name].iter_errors(record["value"]), None)
            if error:
                # Never expose error.message or submitted values, headers, credentials,
                # keys, arbitrary field names or a full request/response in diagnostics.
                fail(f"{path.name}[{index}]: {name} failed {error.validator} at depth {len(error.path)}")
            count += 1
            observed.add(name)
    if not set(required_schemas).issubset(observed):
        fail(f"{label} evidence omits a required response schema")
    print(json.dumps({"scope": label, "HTTP": "PASS", "responses": count,
                      "files": len(paths), "schemas": sorted(observed),
                      "proofBoundary": "Response-body schema checks do not prove authorization, database atomicity, or production activation."}))
