"""Use only synthetic bytes and an isolated temporary local rclone backend."""
import hashlib
import tempfile
import unittest
from pathlib import Path
import sys
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import prerelease_pair_storage as p

def digest(data):
    return hashlib.sha256(data).hexdigest()

class FaultStore(p.RcloneStore):
    def __init__(self, directory, fail_target=None, fail_recovery=False):
        super().__init__(directory)
        self.fail_target = fail_target
        self.fail_recovery = fail_recovery
        self.failed = False
    def copy(self, source, target):
        if self.fail_recovery and self.failed and '-old-' in source:
            raise p.StorageError('synthetic recovery failure')
        super().copy(source, target)
        if not self.failed and target == self.fail_target:
            self.failed = True
            raise p.StorageError('synthetic failure after replacement')

class PairStorageTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.remote = self.root / 'isolated'
        self.remote.mkdir()
        self.apk = self.root / 'candidate.apk'
        self.idsig = self.root / 'candidate.apk.idsig'
        self.apk.write_bytes(b'new synthetic apk')
        self.idsig.write_bytes(b'new synthetic idsig')
        self.sha = digest(self.apk.read_bytes())
        self.sigsha = digest(self.idsig.read_bytes())
        self.tx = 'a' * 32
    def run_pair(self, store, sha=None):
        return p.replace_pair(store, self.apk, self.idsig, sha or self.sha, self.sigsha, self.tx)
    def old(self):
        (self.remote / p.APK_NAME).write_bytes(b'old apk')
        (self.remote / p.IDSIG_NAME).write_bytes(b'old idsig')
    def test_fixed_pair_replaced_and_backup_retained(self):
        self.old()
        result = self.run_pair(p.RcloneStore(str(self.remote)))
        self.assertEqual(result['status'], 'PASS')
        self.assertEqual((self.remote / p.APK_NAME).read_bytes(), self.apk.read_bytes())
        self.assertEqual((self.remote / p.IDSIG_NAME).read_bytes(), self.idsig.read_bytes())
        self.assertEqual((self.remote / ('.oreki-' + self.tx + '-old-' + p.APK_NAME)).read_bytes(), b'old apk')
        self.assertEqual((self.remote / ('.oreki-' + self.tx + '-old-' + p.IDSIG_NAME)).read_bytes(), b'old idsig')
        self.assertEqual(self.run_pair(p.RcloneStore(str(self.remote)))['status'], 'FAIL')
    def test_second_replacement_failure_restores_both(self):
        self.old()
        result = self.run_pair(FaultStore(str(self.remote), p.IDSIG_NAME))
        self.assertEqual((result['status'], result['recovery']), ('FAIL', 'RESTORED'))
        self.assertEqual((self.remote / p.APK_NAME).read_bytes(), b'old apk')
        self.assertEqual((self.remote / p.IDSIG_NAME).read_bytes(), b'old idsig')
    def test_first_publish_failure_removes_partial_pair(self):
        result = self.run_pair(FaultStore(str(self.remote), p.APK_NAME))
        self.assertEqual((result['status'], result['recovery']), ('FAIL', 'RESTORED'))
        self.assertFalse((self.remote / p.APK_NAME).exists())
        self.assertFalse((self.remote / p.IDSIG_NAME).exists())
    def test_recovery_failure_is_reported_and_backups_remain(self):
        self.old()
        result = self.run_pair(FaultStore(str(self.remote), p.IDSIG_NAME, True))
        self.assertEqual((result['status'], result['recovery']), ('FAIL', 'FAILED'))
        self.assertEqual((self.remote / ('.oreki-' + self.tx + '-old-' + p.APK_NAME)).read_bytes(), b'old apk')
    def test_later_copy_corrupts_first_file_and_is_detected(self):
        self.old()
        class CorruptFirst(p.RcloneStore):
            def copy(inner, source, target):
                super().copy(source, target)
                if '-new-' in source and target == p.IDSIG_NAME:
                    (self.remote / p.APK_NAME).write_bytes(b'corrupted later')
        result = self.run_pair(CorruptFirst(str(self.remote)))
        self.assertEqual((result['status'], result['recovery']), ('FAIL', 'RESTORED'))
        self.assertEqual((self.remote / p.APK_NAME).read_bytes(), b'old apk')
        self.assertEqual((self.remote / p.IDSIG_NAME).read_bytes(), b'old idsig')

    def test_later_restore_corrupts_first_and_is_reported_failed(self):
        self.old()
        class CorruptRecovery(FaultStore):
            def copy(inner, source, target):
                super().copy(source, target)
                if '-old-' in source and target == p.IDSIG_NAME:
                    (self.remote / p.APK_NAME).write_bytes(b'corrupt recovery')
        result = self.run_pair(CorruptRecovery(str(self.remote), p.IDSIG_NAME))
        self.assertEqual((result['status'], result['recovery']), ('FAIL', 'FAILED'))

    def test_timeout_after_mutation_never_claims_confirmed_recovery(self):
        self.old()
        class TimeoutStore(p.RcloneStore):
            def copy(inner, source, target):
                super().copy(source, target)
                if '-new-' in source and target == p.APK_NAME:
                    raise p.UncertainStorageError('synthetic timeout after mutation')
        result = self.run_pair(TimeoutStore(str(self.remote)))
        self.assertEqual((result['status'], result['recovery']), ('FAIL', 'UNCONFIRMED'))
        self.assertEqual((self.remote / p.APK_NAME).read_bytes(), b'old apk')
        self.assertEqual((self.remote / p.IDSIG_NAME).read_bytes(), b'old idsig')

    def test_reader_returns_only_captured_pair_matching_accepted_digests(self):
        self.old()
        storage = p.RcloneStore(str(self.remote))
        self.assertEqual(p.read_accepted_pair(storage, digest(b'old apk'), digest(b'old idsig')),
                         (b'old apk', b'old idsig'))
        (self.remote / p.IDSIG_NAME).write_bytes(b'new synthetic idsig')
        with self.assertRaises(p.StorageError):
            p.read_accepted_pair(storage, digest(b'old apk'), digest(b'old idsig'))
        with self.assertRaises(p.StorageError):
            p.read_accepted_pair(storage, self.sha, self.sigsha)

    def test_bad_candidate_or_incomplete_old_pair_never_overwrites(self):
        self.old()
        result = self.run_pair(p.RcloneStore(str(self.remote)), '0' * 64)
        self.assertEqual((result['status'], result['phase'], result['recovery']), ('FAIL', 'stage', 'NOT NEEDED'))
        self.assertEqual((self.remote / p.APK_NAME).read_bytes(), b'old apk')
        (self.remote / p.IDSIG_NAME).unlink()
        result = p.replace_pair(p.RcloneStore(str(self.remote)), self.apk, self.idsig, self.sha, self.sigsha, 'b'*32)
        self.assertEqual((result['status'], result['phase']), ('FAIL', 'preflight'))
        self.assertEqual((self.remote / p.APK_NAME).read_bytes(), b'old apk')

if __name__ == '__main__':
    unittest.main()
