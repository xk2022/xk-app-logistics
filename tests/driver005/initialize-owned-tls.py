#!/usr/bin/env python3
"""Generate fresh loopback-only005 TLS inputs without publishing the private key."""
from __future__ import annotations
import hashlib
import json
import os
from pathlib import Path
import socket
import subprocess
import sys

ROOT = Path('/tmp/xk-lg-prd-005-owned')
TLS = ROOT/'tls'


def main():
    if os.environ.get('CI') or os.environ.get('GITHUB_ACTIONS'):
        raise ValueError('Owned005 TLS initialization is forbidden in CI')
    os.umask(0o077)
    if not ROOT.is_dir() or ROOT.stat().st_mode & 0o077 or any(p.is_symlink() for p in (ROOT, *ROOT.parents)):
        raise ValueError('The explicit005 owned input directory is required')
    if TLS.exists():
        raise ValueError('Existing005 TLS inputs must never be overwritten')
    with socket.socket() as probe:
        probe.bind(('127.0.0.1', 8444))
    TLS.mkdir(mode=0o700)
    cert, key = TLS/'cert.pem', TLS/'key.pem'
    commands = [
        ['openssl', 'version'],
        ['openssl', 'req', '-new', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '3', '-subj', '/CN=localhost',
         '-addext', 'subjectAltName=DNS:localhost,IP:127.0.0.1', '-keyout', str(key), '-out', str(cert)],
        ['openssl', 'x509', '-in', str(cert), '-noout', '-checkhost', 'localhost'],
        ['openssl', 'x509', '-in', str(cert), '-noout', '-checkip', '127.0.0.1'],
        ['openssl', 'x509', '-in', str(cert), '-noout', '-dates', '-fingerprint', '-sha256'],
        ['openssl', 'pkey', '-in', str(key), '-check', '-noout'],
    ]
    for argv in commands:
        # Key material is written only by openssl to the explicit private keyout.
        # These commands never print, export or copy private key bytes.
        print(json.dumps({'argv': argv}), flush=True)
        actual = subprocess.run(argv, check=False, stdout=sys.stdout, stderr=sys.stderr)
        print(json.dumps({'exitCode': actual.returncode}), flush=True)
        if actual.returncode:
            return actual.returncode
    os.chmod(cert, 0o600)
    os.chmod(key, 0o600)
    print(json.dumps({'result': 'PASS', 'purpose': 'isolated005 loopback HTTPS only', 'origin': 'https://localhost:8444',
                      'certificate': str(cert), 'publicCertificateSha256': hashlib.sha256(cert.read_bytes()).hexdigest(),
                      'privateKeyLocation': str(key), 'privateKeyBytesPublished': False,
                      'subjectAlternativeNames': ['DNS:localhost', 'IP:127.0.0.1'], 'rsaBits': 2048, 'validDays': 3}))
    return 0


if __name__ == '__main__':
    try:
        sys.exit(main())
    except (ValueError, OSError, subprocess.SubprocessError) as error:
        print(json.dumps({'result': 'FAIL', 'errorType': type(error).__name__, 'errno': getattr(error, 'errno', None)}), file=sys.stderr)
        print('Owned005 TLS initialization failed; preserve existing inputs and do not replace another service.', file=sys.stderr)
        sys.exit(1)
