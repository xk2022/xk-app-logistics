"""Run the unchanged 133-account fixture and create its private complete inventory.

No business rows or D06 accounts are seeded here. The D06 browser creates its
own accounts and business records through real APIs, registering both temporary
and changed synthetic passwords with the existing durable inventory helper.
"""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]


def private(path, *, existing=False):
    path = Path(os.path.abspath(path))
    if path.is_relative_to(ROOT) or any(p.is_symlink() for p in (path, *path.parents)):
        raise ValueError("Private fixture inputs must remain outside the repository")
    if existing:
        if not path.is_file() or path.stat().st_mode & 0o077:
            raise ValueError("Private source environment is unavailable")
    elif path.exists() or not path.parent.is_dir() or path.parent.stat().st_mode & 0o077:
        raise ValueError("Private output must be new in an existing owned 0700 directory")
    return path


def credential_count(value):
    if isinstance(value, dict):
        return int(isinstance(value.get("username"), str) and isinstance(value.get("password"), str)) + sum(credential_count(v) for v in value.values())
    if isinstance(value, list):
        return sum(credential_count(v) for v in value)
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source-env", type=Path, required=True)
    parser.add_argument("--fixture", type=Path, required=True)
    parser.add_argument("--inventory", type=Path, required=True)
    args = parser.parse_args()
    os.umask(0o077)
    try:
        source = private(args.source_env, existing=True)
        fixture = private(args.fixture)
        inventory = private(args.inventory)
        if fixture == inventory:
            raise ValueError("Fixture and inventory must be separate")
        settings = {}
        for line in source.read_text().splitlines():
            if not line.strip() or line.lstrip().startswith("#"):
                continue
            key, separator, value = line.partition("=")
            key, value = key.strip(), value.strip()
            if not separator or key in settings or not re.fullmatch(r"[A-Z][A-Z0-9_]*", key):
                raise ValueError("Source environment syntax is invalid")
            if len(value) > 1 and value[0] == value[-1] and value[0] in "\"'":
                value = value[1:-1]
            settings[key] = value
        if not re.fullmatch(r"xk-d06-[a-z0-9][a-z0-9_-]{0,40}", settings.get("COMPOSE_PROJECT_NAME", "")):
            raise ValueError("Only an owned D06 project can receive this fixture")
        if settings.get("POSTGRES_DB") != "xk_logistics_e2e" or not re.fullmatch(r"[a-z_][a-z0-9_]{0,62}", settings.get("POSTGRES_USER", "")):
            raise ValueError("An isolated database identity is required")
        port = settings.get("POSTGRES_PORT", "")
        if not port.isascii() or not port.isdigit() or not 1024 <= int(port) <= 65535 or not settings.get("POSTGRES_PASSWORD"):
            raise ValueError("An isolated loopback connection is required")
        classpath_file = ROOT / "backend/target/e2e-classpath.txt"
        dependencies = classpath_file.read_text().strip()
        if not dependencies or "\n" in dependencies:
            raise ValueError("Compile the explicit fixture classpath first")
        java_home = os.environ.get("JAVA_HOME")
        java = str(Path(java_home) / "bin/java") if java_home else "java"
        classpath = os.pathsep.join([str(ROOT / "backend/target/test-classes"), str(ROOT / "backend/target/classes"), dependencies])
        environment = os.environ.copy()
        environment.update({"DB_URL": "jdbc:postgresql://127.0.0.1:" + port + "/xk_logistics_e2e",
                            "DB_USER": settings["POSTGRES_USER"], "DB_PASSWORD": settings["POSTGRES_PASSWORD"],
                            "E2E_FIXTURE_PATH": str(fixture)})
        process = subprocess.run([java, "-cp", classpath, "com.xksystem.logistics.support.E2eFixtureMain"],
                                 cwd=ROOT, env=environment, check=False)
        if process.returncode:
            return process.returncode
        document = json.loads(fixture.read_text())
        count = credential_count(document)
        if count != 133:
            raise ValueError("The unchanged base fixture must contain exactly 133 credential records")
        document["_connectionSecrets"] = [{"password": settings["POSTGRES_PASSWORD"]}]
        descriptor = os.open(inventory, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
        with os.fdopen(descriptor, "w") as stream:
            json.dump(document, stream, separators=(",", ":"))
            stream.write("\n"); stream.flush(); os.fsync(stream.fileno())
        print(json.dumps({"status": "CREATED", "baseCredentialRecords": count,
                          "newD06AccountsSeeded": 0, "databaseCredentialIncludedInPrivateInventory": True}))
        return 0
    except (ValueError, OSError, UnicodeError):
        print("D06 fixture preparation failed; preserve the original output and inspect the owned private environment.", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
