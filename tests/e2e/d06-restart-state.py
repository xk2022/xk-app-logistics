#!/usr/bin/env python3
"""Capture only hash/count state for isolated D06 issuance restart acceptance.

This is an explicitly invoked read-only helper, not a production data exporter.
It never prints row values, credentials or PostgreSQL diagnostics.
"""
from __future__ import annotations

import argparse
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]
DATABASE = "xk_logistics_e2e"
FORMAT = "D06_RESTART_ROW_STATE_V1"
PROJECT = re.compile(r"xk-d06-[a-z0-9][a-z0-9_-]{0,40}\Z")
ROLE = re.compile(r"[a-z_][a-z0-9_]{0,62}\Z")
DIGEST = re.compile(r"[0-9a-f]{64}\Z")
TABLES = (
    "logistics.tms_exception_approval",
    "logistics.tms_reassignment_approval_binding",
    "d06_harness.issue_receipt",
)


class ReadFailure(RuntimeError):
    pass


def require(condition, code):
    if not condition:
        raise ReadFailure(code)


def safe_path(path, *, exists):
    absolute = Path(os.path.abspath(path))
    require(not any(item.is_symlink() for item in (absolute, *absolute.parents)), "SYMLINK_PATH_REJECTED")
    if exists:
        require(absolute.is_file(), "INPUT_NOT_REGULAR_FILE")
        require(absolute.stat().st_mode & 0o077 == 0, "INPUT_MUST_BE_PRIVATE")
    else:
        require(absolute.parent.is_dir() and not absolute.exists(), "OUTPUT_ALREADY_EXISTS_OR_PARENT_MISSING")
    return absolute


def source_environment(path):
    require(path.stat().st_size <= 65536, "ENVIRONMENT_FILE_TOO_LARGE")
    values = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        require("=" in line, "ENVIRONMENT_SYNTAX_INVALID")
        key, value = line.split("=", 1)
        key, value = key.strip(), value.strip()
        require(bool(re.fullmatch(r"[A-Z][A-Z0-9_]*", key)) and key not in values, "ENVIRONMENT_KEY_INVALID_OR_DUPLICATED")
        if len(value) >= 2 and value[0] == value[-1] and value[0] in ("'", '"'):
            value = value[1:-1]
        values[key] = value
    project = values.get("COMPOSE_PROJECT_NAME", "")
    require(bool(PROJECT.fullmatch(project)), "NOT_AN_OWNED_D06_PROJECT")
    require(values.get("POSTGRES_DB") == DATABASE, "WRONG_CONFIGURED_DATABASE")
    role = values.get("POSTGRES_USER", "")
    require(bool(ROLE.fullmatch(role)), "UNSAFE_DATABASE_ROLE")
    return project, role


def unique_json(raw):
    def pairs(items):
        result = {}
        for key, value in items:
            require(key not in result, "DUPLICATE_JSON_PROPERTY")
            result[key] = value
        return result
    return json.loads(raw, object_pairs_hook=pairs,
                      parse_constant=lambda _value: (_ for _ in ()).throw(ReadFailure("NONFINITE_JSON_REJECTED")))


def command(argv, environment, *, sql=None):
    try:
        process = subprocess.run(argv, cwd=ROOT, env=environment, capture_output=True,
                                 input=None if sql is None else sql.encode("utf-8"), timeout=60, check=False)
    except (OSError, subprocess.TimeoutExpired):
        raise ReadFailure("READ_TOOL_UNAVAILABLE_OR_TIMED_OUT") from None
    # Do not leak a tool's stderr: PostgreSQL diagnostics can contain source text.
    require(process.returncode == 0, "READ_TOOL_EXIT_NONZERO")
    require(len(process.stdout) <= 1024 * 1024, "READ_TOOL_OUTPUT_TOO_LARGE")
    try:
        return process.stdout.decode("utf-8", errors="strict").strip()
    except UnicodeError:
        raise ReadFailure("READ_TOOL_OUTPUT_NOT_UTF8") from None


def validate_state(state, project):
    require(isinstance(state, dict) and state.get("format") == FORMAT, "COMPARISON_FORMAT_INVALID")
    require(state.get("project") == project and state.get("database") == DATABASE, "COMPARISON_SCOPE_MISMATCH")
    tables = state.get("tables")
    require(isinstance(tables, dict) and set(tables) == set(TABLES), "COMPARISON_TABLE_SET_INVALID")
    for table in TABLES:
        row = tables[table]
        require(isinstance(row, dict) and set(row) == {"count", "sha256"}, "COMPARISON_DIGEST_SHAPE_INVALID")
        require(isinstance(row["count"], int) and not isinstance(row["count"], bool) and row["count"] >= 0,
                "COMPARISON_COUNT_INVALID")
        require(isinstance(row["sha256"], str) and bool(DIGEST.fullmatch(row["sha256"])), "COMPARISON_DIGEST_INVALID")
    backend = state.get("backend")
    require(isinstance(backend, dict) and isinstance(backend.get("containerId"), str)
            and bool(DIGEST.fullmatch(backend["containerId"])) and isinstance(backend.get("startedAt"), str)
            and bool(backend["startedAt"]), "COMPARISON_BACKEND_METADATA_INVALID")


def snapshot(env_path, project, role):
    environment = os.environ.copy()
    # Keep inherited proxy, trust and Docker credential settings. Pin only the
    # owned project rather than letting a shell variable select another stack.
    environment["COMPOSE_PROJECT_NAME"] = project
    compose = ["docker", "compose", "--env-file", str(env_path), "--project-name", project]
    psql = compose + ["exec", "-T", "db", "psql", "-XAt", "-q", "-v", "ON_ERROR_STOP=1",
                      "-U", role, "-d", DATABASE]
    # Establish actual database identity before issuing any allowlisted row read.
    actual = command(psql, environment, sql="SELECT current_database();\n")
    require(actual == DATABASE, "WRONG_ACTUAL_DATABASE")
    queries = []
    for table in TABLES:
        # Table identifiers are the fixed allowlist above, never supplied by a
        # caller. ROW text preserves JSON/NUL escapes without JSONB extraction.
        queries.append(
            "SELECT '" + table + "' AS table_name,count(*) AS row_count,"
            "encode(sha256(convert_to(coalesce(string_agg("
            "encode(sha256(convert_to(row(t.*)::text,'UTF8')),'hex'),'' "
            "ORDER BY (row(t.*)::text) COLLATE \"C\"),''),'UTF8')),'hex') AS row_digest "
            "FROM " + table + " t"
        )
    sql = (
        "BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;\n"
        "SET LOCAL TIME ZONE 'UTC';\n"
        "SET LOCAL DateStyle='ISO,YMD';\n"
        "SET LOCAL IntervalStyle='postgres';\n"
        "WITH table_state AS (" + " UNION ALL ".join(queries) + ") "
        "SELECT json_build_object('database',current_database(),'tables',"
        "json_object_agg(table_name,json_build_object('count',row_count,'sha256',row_digest) ORDER BY table_name))::text "
        "FROM table_state;\nCOMMIT;\n"
    )
    values = unique_json(command(psql, environment, sql=sql))
    require(isinstance(values, dict) and values.get("database") == DATABASE, "DATABASE_IDENTITY_CHANGED")
    backend_id = command(compose + ["ps", "--quiet", "backend"], environment)
    require(bool(DIGEST.fullmatch(backend_id)), "BACKEND_CONTAINER_NOT_UNIQUE")
    template = ('{"containerId":{{json .Id}},"startedAt":{{json .State.StartedAt}},'
                '"running":{{json .State.Running}},"project":{{json (index .Config.Labels "com.docker.compose.project")}},'
                '"service":{{json (index .Config.Labels "com.docker.compose.service")}}}')
    backend = unique_json(command(["docker", "inspect", "--format", template, backend_id], environment))
    require(isinstance(backend, dict) and backend.get("project") == project and backend.get("service") == "backend"
            and backend.get("running") is True and backend.get("containerId") == backend_id,
            "BACKEND_OWNERSHIP_OR_RUNNING_STATE_INVALID")
    state = {"format": FORMAT, "collectedAt": datetime.now(timezone.utc).isoformat(),
             "project": project, "database": DATABASE, "tables": values.get("tables"),
             "backend": {"containerId": backend_id, "startedAt": backend["startedAt"]},
             "scope": "Three allowlisted whole-row count/text-SHA states only; not a full DML audit.",
             "restartProofBoundary": "Docker start metadata is observed; raw restart, readiness and JVM logs are separate orchestration evidence."}
    validate_state(state, project)
    return state


def exclusive_json(path, value):
    flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, "O_NOFOLLOW", 0)
    descriptor = os.open(path, flags, 0o600)
    with os.fdopen(descriptor, "w", encoding="utf-8") as stream:
        json.dump(value, stream, sort_keys=True, separators=(",", ":"))
        stream.write("\n")
        stream.flush()
        os.fsync(stream.fileno())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source-env", required=True, type=Path)
    parser.add_argument("--output", type=Path, help="New private output file; existing files are never overwritten")
    parser.add_argument("--compare", type=Path, help="Previously captured private baseline")
    args = parser.parse_args()
    if args.output is None and args.compare is None:
        parser.error("Supply --output for a baseline or --compare for a comparison")
    try:
        env_path = safe_path(args.source_env, exists=True)
        output = safe_path(args.output, exists=False) if args.output else None
        before_path = safe_path(args.compare, exists=True) if args.compare else None
        project, role = source_environment(env_path)
        before = None
        if before_path:
            require(before_path.stat().st_size <= 1024 * 1024, "COMPARISON_FILE_TOO_LARGE")
            before = unique_json(before_path.read_text(encoding="utf-8"))
            validate_state(before, project)
        after = snapshot(env_path, project, role)
        equal = before is None or before["tables"] == after["tables"]
        after["status"] = "SNAPSHOT_CAPTURED" if before is None else ("PASS" if equal else "FAIL")
        if before is not None:
            after["comparison"] = {
                "rowStateEqual": equal,
                "containerIdChanged": before["backend"]["containerId"] != after["backend"]["containerId"],
                "backendStartMetadataChanged": before["backend"]["startedAt"] != after["backend"]["startedAt"],
                "restartNotInferredFromContainerIdChange": True,
            }
        if output:
            exclusive_json(output, after)
        print(json.dumps({"status": after["status"], "allowlistedTables": len(TABLES),
                          "compared": before is not None, "rowStateEqual": equal if before is not None else None,
                          "scope": "ROW_STATE_ONLY_NOT_FULL_DML_OR_JVM_RESTART_PROOF"}, separators=(",", ":")))
        return 0 if equal else 1
    except (ReadFailure, OSError, ValueError, UnicodeError, RecursionError) as failure:
        code = str(failure) if isinstance(failure, ReadFailure) else "READ_HELPER_INPUT_OR_OUTPUT_INVALID"
        print(json.dumps({"status": "FAIL", "reason": code}, separators=(",", ":")), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
