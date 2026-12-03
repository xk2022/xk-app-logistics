#!/usr/bin/env python3
"""Publication-guard tool tests with declared synthetic inputs, never HTTP credentials."""
from __future__ import annotations
import base64
import hashlib
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import zipfile

OWNED = Path('/tmp/xk-lg-prd-005-owned')
ARTIFACTS = Path('/workspace/artifacts/lg-prd-005-private')
GUARD = Path(__file__).with_name('assert-report-privacy.py')


class PublicationGuardTests(unittest.TestCase):
    def setUp(self):
        self.previous_umask = os.umask(0o077)
        self.input_temp = tempfile.TemporaryDirectory(prefix='publication-guard-unit-', dir=OWNED)
        self.artifact_temp = tempfile.TemporaryDirectory(prefix='publication-guard-unit-', dir=ARTIFACTS)
        self.private = Path(self.input_temp.name)
        self.artifact = Path(self.artifact_temp.name)
        self.batch = self.artifact/'batch'
        (self.batch/'playwright-report').mkdir(parents=True, mode=0o700)
        # These are deliberately non-operational, public test strings; no server uses them.
        self.synthetic = 'unit-only-no-account-fixture-value-4a97'
        self.fixture = self.write('fixture.json', json.dumps({'password': self.synthetic}))
        self.generated = self.write('generated.jsonl', json.dumps({'password': 'unit-only-no-account-generated-value-8432'}) + '\n')
        self.browser = self.write('browser.jsonl', json.dumps({'password': 'unit-only-no-session-inventory-value-2c59'}) + '\n')
        self.environment = self.write('source.env', "LG_005_DB_PASSWORD='unit-only-no-database-value-7e61'\n")
        self.output = self.artifact/'receipt.json'
        self.report()

    def tearDown(self):
        self.artifact_temp.cleanup()
        self.input_temp.cleanup()
        os.umask(self.previous_umask)

    def write(self, name, content):
        target = self.private/name
        target.write_text(content)
        target.chmod(0o600)
        return target

    def report(self, member=b'{"declaredScope":"synthetic guard unit fixture"}'):
        archive = io.BytesIO()
        with zipfile.ZipFile(archive, 'w', compression=zipfile.ZIP_DEFLATED) as output:
            output.writestr('report.json', member)
        html = b'<script>window.syntheticReport="data:application/zip;base64,' + base64.b64encode(archive.getvalue()) + b'";</script>'
        (self.batch/'playwright-report/index.html').write_bytes(html)

    def original_hashes(self):
        return {str(file.relative_to(self.batch)): hashlib.sha256(file.read_bytes()).hexdigest()
                for file in self.batch.rglob('*') if file.is_file() and not file.is_symlink()}

    def invoke(self, expected):
        originals = self.original_hashes()
        argv = [sys.executable, str(GUARD), '--batch', str(self.batch), '--fixture', str(self.fixture),
                '--generated-credentials', str(self.generated), '--browser-secrets', str(self.browser),
                '--source-env', str(self.environment), '--output', str(self.output)]
        print(json.dumps({'scope': 'PUBLICATION_GUARD_UNIT_SYNTHETIC_INPUTS_NOT_HTTP', 'argv': argv}), flush=True)
        # Preserve each actual child stdout/stderr directly in the parent command's raw streams.
        actual = subprocess.run(argv, stdout=sys.stdout, stderr=sys.stderr, check=False)
        print(json.dumps({'toolExitCode': actual.returncode, 'expectedExitCode': expected}), flush=True)
        self.assertEqual(actual.returncode, expected)
        self.assertTrue(self.original_hashes() == originals, 'The original synthetic report must remain unchanged')

    def test_accepts_clean_original_and_decoded_report(self):
        self.invoke(0)
        result = json.loads(self.output.read_text())
        self.assertEqual(result['result'], 'PASS')
        self.assertEqual(result['actualPrivateValuesChecked'], 4)
        self.assertEqual(len(result['embeddedReportMembers']), 1)
        self.assertEqual(self.output.stat().st_mode & 0o077, 0)

    def test_refuses_plaintext_inventory_value_without_redaction(self):
        (self.batch/'original.txt').write_text(self.synthetic)
        self.invoke(1)
        self.assertFalse(self.output.exists())

    def test_refuses_value_only_inside_decoded_embedded_zip(self):
        self.report(json.dumps({'declaredSyntheticValue': self.synthetic}).encode())
        self.assertFalse(self.synthetic.encode() in (self.batch/'playwright-report/index.html').read_bytes())
        self.invoke(1)
        self.assertFalse(self.output.exists())

    def test_refuses_ambiguous_multiple_embedded_report_archives(self):
        report = self.batch/'playwright-report/index.html'
        report.write_bytes(report.read_bytes() + report.read_bytes())
        self.invoke(1)
        self.assertFalse(self.output.exists())

    def test_refuses_missing_required_private_inventory(self):
        self.generated.unlink()
        self.invoke(1)
        self.assertFalse(self.output.exists())

    def test_refuses_trace_capture(self):
        (self.batch/'trace.zip').write_bytes(b'declared synthetic trace marker; no authentication data')
        self.invoke(1)
        self.assertFalse(self.output.exists())

    def test_refuses_artifact_symlink(self):
        (self.batch/'forbidden.txt').symlink_to(self.fixture)
        self.invoke(1)
        self.assertFalse(self.output.exists())

    def test_refuses_dangling_receipt_symlink_outside_artifact_root(self):
        target = self.private/'must-not-create.json'
        self.output.symlink_to(target)
        self.invoke(1)
        self.assertFalse(target.exists())
        self.assertTrue(self.output.is_symlink())

    def test_refuses_receipt_parent_symlink_outside_artifact_root(self):
        parent = self.artifact/'forbidden-parent'
        parent.symlink_to(self.private, target_is_directory=True)
        self.output = parent/'must-not-create.json'
        self.invoke(1)
        self.assertFalse((self.private/'must-not-create.json').exists())


if __name__ == '__main__':
    unittest.main(verbosity=2)
