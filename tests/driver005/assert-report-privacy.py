#!/usr/bin/env python3
"""Reject005 browser artifacts containing any actual temporary credential/token."""
from __future__ import annotations
import argparse
import base64
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shlex
import sys
import zipfile

OWNED = Path('/tmp/xk-lg-prd-005-owned')
ARTIFACTS = Path('/workspace/artifacts/lg-prd-005-private')


def private(path: Path):
    value = Path(os.path.abspath(path))
    if not value.is_relative_to(OWNED) or any(p.is_symlink() for p in (value, *value.parents)):
        raise ValueError('Unexpected private005 inventory path')
    if not value.is_file() or value.stat().st_mode & 0o077:
        raise ValueError('Private005 inventory is unavailable')
    return value


def values(item):
    if isinstance(item, dict):
        for key, value in item.items():
            if key == 'password' and isinstance(value, str) and value:
                yield value.encode()
            else:
                yield from values(value)
    elif isinstance(item, list):
        for value in item:
            yield from values(value)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--batch', type=Path, required=True)
    parser.add_argument('--fixture', type=Path, default=OWNED/'browser-fixture.json')
    parser.add_argument('--generated-credentials', type=Path, default=OWNED/'generated-it-credentials.jsonl')
    parser.add_argument('--browser-secrets', type=Path, default=OWNED/'browser-secret-inventory.jsonl')
    parser.add_argument('--source-env', type=Path, default=OWNED/'source.env')
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    os.umask(0o077)
    batch = Path(os.path.abspath(args.batch))
    if not batch.is_relative_to(ARTIFACTS) or not batch.is_dir() or any(p.is_symlink() for p in (batch, *batch.parents)):
        raise ValueError('Unexpected005 browser batch path')
    output = Path(os.path.abspath(args.output))
    if not output.is_relative_to(ARTIFACTS) or output.is_relative_to(batch) or output.exists() \
            or any(p.is_symlink() for p in (output, *output.parents)):
        raise ValueError('New privacy receipt must stay outside the frozen batch')
    fixture = private(args.fixture)
    secrets = set(values(json.loads(fixture.read_bytes())))
    if not secrets:
        raise ValueError('Actual005 fixture credentials are unavailable')
    inventories = []
    for name, path in [('generated-test-credentials', args.generated_credentials), ('browser-session-csrf-and-keys', args.browser_secrets)]:
        file = private(path)
        rows = [json.loads(line) for line in file.read_text().splitlines() if line.strip()]
        found = set(values(rows))
        if not found:
            raise ValueError('A required005 private inventory contains no values')
        secrets |= found
        inventories.append({'kind': name, 'records': len(rows), 'uniqueValues': len(found), 'inputSha256': hashlib.sha256(file.read_bytes()).hexdigest()})
    database_credential_found = False
    for line in private(args.source_env).read_text().splitlines():
        if line.startswith('export '):
            line = line[7:]
        key, separator, value = line.partition('=')
        if separator and key == 'LG_005_DB_PASSWORD':
            parsed = shlex.split(value, comments=False)
            if len(parsed) != 1 or not parsed[0]:
                raise ValueError('Private005 database credential is unavailable')
            secrets.add(parsed[0].encode())
            database_credential_found = True
    if not database_credential_found:
        raise ValueError('Actual005 database credential coverage is unavailable')
    if not secrets:
        raise ValueError('No private005 values are available for artifact verification')
    report = batch/'playwright-report/index.html'
    raw = report.read_bytes()
    embedded = re.findall(rb'application/zip;base64,([^"\s<]+)', raw)
    if len(embedded) != 1:
        raise ValueError('Exactly one original Playwright embedded report archive is required')
    files = []
    for file in sorted(batch.rglob('*')):
        if file.is_symlink():
            raise ValueError('Symbolic-link browser evidence is refused')
        if not file.is_file():
            continue
        if file.name == 'trace.zip' or 'trace' in file.parts and file.suffix == '.zip':
            raise ValueError('Authentication traces must remain disabled')
        data = file.read_bytes()
        if any(value in data for value in secrets):
            raise ValueError('Temporary credential/token bytes found; publication refused')
        files.append({'path': file.relative_to(batch).as_posix(), 'bytes': len(data), 'sha256': hashlib.sha256(data).hexdigest()})
    decoded = []
    with zipfile.ZipFile(io.BytesIO(base64.b64decode(embedded[0], validate=True))) as archive:
        names = archive.namelist()
        if len(names) != len(set(names)):
            raise ValueError('Duplicate embedded report entries')
        for name in names:
            data = archive.read(name)
            if any(value in data for value in secrets):
                raise ValueError('Temporary credential/token bytes found in embedded report; publication refused')
            decoded.append({'path': name, 'bytes': len(data), 'sha256': hashlib.sha256(data).hexdigest()})
    result = {'result': 'PASS', 'scope': 'Every original browser artifact byte plus every decoded embedded report member; no redaction, evidence mutation or scanner exclusion.',
              'batch': str(batch), 'actualPrivateValuesChecked': len(secrets), 'fixtureInputSha256': hashlib.sha256(fixture.read_bytes()).hexdigest(), 'privateInventories': inventories,
              'files': files, 'embeddedReportMembers': decoded, 'allTemporaryCredentialTokenBytesAbsent': True,
              'traceCapture': 'DISABLED', 'phoneScope': 'Pixel7 browser emulation, not physical-device/customer UAT'}
    output.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    if any(p.is_symlink() for p in (output, *output.parents)):
        raise ValueError('Symbolic-link privacy receipt paths are refused')
    fd = os.open(output, os.O_CREAT | os.O_EXCL | os.O_WRONLY | os.O_NOFOLLOW, 0o600)
    with os.fdopen(fd, 'w') as receipt:
        receipt.write(json.dumps(result, indent=2) + '\n')
        receipt.flush()
        os.fsync(receipt.fileno())
    print(json.dumps({'result': result['result'], 'filesChecked': len(files), 'embeddedMembersChecked': len(decoded),
                      'actualPrivateValuesChecked': len(secrets), 'redactionOrOriginalEvidenceMutation': False}))


if __name__ == '__main__':
    try:
        main()
    except (ValueError, OSError, zipfile.BadZipFile):
        print('005 browser privacy verification refused publication; preserve original private evidence and inspect owned inputs.', file=sys.stderr)
        sys.exit(1)
