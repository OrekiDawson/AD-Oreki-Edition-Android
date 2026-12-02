"""Synthetic evidence only: pre-release tags, signature binding and failure receipts."""
import copy
import hashlib
import json
import unittest
from unittest import mock
from pathlib import Path
import sys
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import prerelease_pair_guard as guard
import prerelease_channel_receipt as receipt
import publish_four_channels as publisher

class PairTests(unittest.TestCase):
    def setUp(self):
        self.apk, self.idsig = b'synthetic apk', b'synthetic idsig'
        self.sha = hashlib.sha256(self.apk).hexdigest()
        self.signing = {'apk_sha256': self.sha, 'delivery_eligible': True, 'delivery_status': 'PASS',
            'schemes': {'v3': True, 'v32': True, 'v4': True},
            'idsig': {'name': 'antimatter-dimensions.apk.idsig',
                      'sha256': hashlib.sha256(self.idsig).hexdigest(), 'paired_v4_verified': True}}
        self.raw = json.dumps(self.signing).encode()
        self.meta = {'sha256': self.sha, 'candidate_run_id': 11,
                     'signing': {'delivery_eligible': True, 'provenance_sha256': hashlib.sha256(self.raw).hexdigest()}}
        self.verify = {'status': 'PASS', 'candidate_run_id': 11, 'verification_run_id': 12,
                       'sha256': self.sha, 'signing': copy.deepcopy(self.signing),
                       'delivery_eligible': True, 'delivery_status': 'PASS'}
    def check_pair(self):
        return guard.require_pair(self.meta, self.verify, self.raw, self.apk, self.idsig, self.sha, 11, 12)
    def test_exact_pair(self):
        self.assertEqual(self.check_pair(), self.signing['idsig']['sha256'])
    def test_changed_apk_idsig_and_run_blocked(self):
        for field, value in [('apk', b'changed apk'), ('idsig', b'changed idsig')]:
            old = getattr(self, field)
            setattr(self, field, value)
            with self.assertRaises(ValueError): self.check_pair()
            setattr(self, field, old)
        self.verify['verification_run_id'] = 13
        with self.assertRaises(ValueError): self.check_pair()
    def test_independent_receipt_must_attest_exact_pair(self):
        self.verify['signing']['idsig']['paired_v4_verified'] = False
        with self.assertRaises(ValueError): self.check_pair()
        self.verify.pop('signing')
        with self.assertRaises(ValueError): self.check_pair()
    def test_tags_and_fixed_paths(self):
        self.assertEqual(guard.release_tag('3.21.0', self.sha, True), 'android-prerelease-3.21.0-' + self.sha[:8])
        self.assertEqual(guard.release_tag('3.21.0', self.sha, False), 'android-update-3.21.0-' + self.sha[:8])
        self.assertEqual(publisher.prerelease_directory('Apps/AD', 'first'), publisher.prerelease_directory('Apps/AD', 'second'))
        self.assertEqual(publisher.prerelease_directory('Apps/AD', 'first'), 'Apps/AD/Pre-release')
        self.assertNotEqual(publisher.PRE_RELEASE_APK_NAME, publisher.STABLE_APK_NAME)
    def test_legacy_fixed_path_publish_blocks_before_any_write(self):
        argv = ['publish_four_channels.py', '--publish', '--no-promote', '--apk', '/synthetic.apk',
                '--version', '3.21.0', '--only', 'onedrive']
        with mock.patch.object(sys, 'argv', argv), mock.patch.object(publisher, 'inspect_apk') as inspect, \
             mock.patch.object(publisher, 'rclone_publish') as upload:
            with self.assertRaisesRegex(RuntimeError, 'BLOCKED'):
                publisher.main()
            inspect.assert_not_called()
            upload.assert_not_called()

    def test_archive_only_is_not_blocked_by_delivery_gate(self):
        argv = ['publish_four_channels.py', '--archive-only', '--no-promote', '--apk', '/synthetic.apk',
                '--version', '3.21.0', '--only', 'gdrive', '--manifest', '/synthetic.json',
                '--github-target', 'a' * 40]
        with mock.patch.object(sys, 'argv', argv), \
             mock.patch.object(publisher, 'inspect_apk', return_value={'sha256': self.sha}), \
             mock.patch.object(publisher, 'verify_manifest', return_value={}), \
             mock.patch.object(publisher, 'archive_only', return_value=0) as archive:
            self.assertEqual(publisher.main(), 0)
            archive.assert_called_once()

    def test_failure_receipt_never_claims_delivery(self):
        metadata = {'sha256': self.sha, 'candidate_run_id': 11, 'source_sha': 'a'*40, 'versionName': '3.21.0'}
        args = dict(run_id=13, candidate_id=11, verification_id=12, apk_sha256=self.sha,
                    acceptance_commit='b'*40, bind_outcome='success', github_outcome='success',
                    notes_only=False, metadata=metadata)
        for outcome in ('failure', 'skipped', 'cancelled', ''):
            r = receipt.build_receipt(**args, pair_outcome=outcome)
            self.assertEqual(r['channels']['github']['status'], 'BLOCKED')
            self.assertFalse(r['four_channel_complete'])
        args['github_outcome'] = 'failure'
        r = receipt.build_receipt(**args, pair_outcome='success')
        self.assertEqual(r['channels']['github']['status'], 'FAIL')
        self.assertTrue(all(r['channels'][c]['status'] == 'NOT RUN' for c in ('onedrive', 'gdrive', 'local')))
        args['notes_only'] = True
        self.assertEqual(receipt.build_receipt(**args, pair_outcome='skipped')['channels']['github']['status'], 'NOT RUN')

if __name__ == '__main__':
    unittest.main()
