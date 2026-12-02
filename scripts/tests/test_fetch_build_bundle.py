"""Synthetic input retrieval only; no private data or network transfer."""
import base64
import hashlib
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import fetch_build_bundle as f

class InputTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.dest = self.root / 'input'
        self.config = base64.b64encode(b'[vault]\ntype = drive\n').decode()
        self.data = b'synthetic input'
        self.sha = hashlib.sha256(self.data).hexdigest()
    def transfer(self, args, **kwargs):
        self.assertEqual(Path(args[2]).stat().st_mode & 0o777, 0o600)
        self.dest.write_bytes(self.data)
    def call(self, obj='vault:path/bundle', config=None, sha=None, execute=None):
        return f.fetch(self.dest, obj, self.config if config is None else config,
                       self.sha if sha is None else sha, execute or self.transfer)
    def test_success_and_secret_cleanup(self):
        self.call()
        self.assertEqual(self.dest.read_bytes(), self.data)
        self.assertEqual(list(self.root.iterdir()), [self.dest])
    def test_unicode_storage_object_is_supported(self):
        self.call(obj='vault:构建输入/bundle.tar.gz')
        self.assertEqual(self.dest.read_bytes(), self.data)
    def test_hash_mismatch_deletes_bundle_and_config(self):
        with self.assertRaises(f.InputError): self.call(sha='a'*64)
        self.assertEqual(list(self.root.iterdir()), [])
    def test_invalid_configuration_never_transfers(self):
        for bad in ({'obj':'vault:../file'}, {'obj':'https://x'}, {'config':''},
                    {'sha':''}, {'config':base64.b64encode(b'[vault]\ntype=local\n').decode()}):
            with self.subTest(bad=list(bad)), self.assertRaises(f.InputError): self.call(**bad)
        self.assertEqual(list(self.root.iterdir()), [])
    def test_failed_transfer_removes_partial(self):
        def fail(args, **kwargs):
            self.dest.write_bytes(b'partial')
            raise subprocess.TimeoutExpired('rclone', 1)
        with self.assertRaises(f.InputError): self.call(execute=fail)
        self.assertEqual(list(self.root.iterdir()), [])

if __name__ == '__main__':
    unittest.main()
