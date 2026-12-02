"""Synthetic API replies only; no GitHub release or cloud writes."""
import copy
import sys
import unittest
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import prerelease_github_readback as readback

class ReadbackTests(unittest.TestCase):
    def setUp(self):
        self.expected = {'app.apk': (10, 'a'*64), 'app.apk.idsig': (20, 'b'*64)}
        self.release = {'id': 123, 'tag_name': 'android-prerelease-3.21.0-aaaaaaaa',
                        'draft': False, 'prerelease': True, 'assets': [
                            {'name': n, 'size': size, 'digest': 'sha256:' + sha, 'state': 'uploaded'}
                            for n, (size, sha) in self.expected.items()]}
        self.tag = self.release['tag_name']
    def test_exact_published_pair(self):
        readback.validate(self.release, 123, self.tag, self.expected)
    def test_missing_changed_or_duplicate_asset_is_rejected(self):
        for change in ('missing', 'digest', 'size', 'state', 'duplicate'):
            release = copy.deepcopy(self.release)
            if change == 'missing': release['assets'].pop()
            elif change == 'digest': release['assets'][1]['digest'] = 'sha256:' + 'c'*64
            elif change == 'size': release['assets'][1]['size'] = 21
            elif change == 'state': release['assets'][1]['state'] = 'new'
            else: release['assets'].append(copy.deepcopy(release['assets'][1]))
            with self.subTest(change=change), self.assertRaises(ValueError):
                readback.validate(release, 123, self.tag, self.expected)
    def test_identity_or_publication_state_mismatch_is_rejected(self):
        for key, value in [('id', 124), ('tag_name', 'other'), ('draft', True), ('prerelease', False)]:
            release = dict(self.release, **{key: value})
            with self.subTest(key=key), self.assertRaises(ValueError):
                readback.validate(release, 123, self.tag, self.expected)

if __name__ == '__main__':
    unittest.main()
