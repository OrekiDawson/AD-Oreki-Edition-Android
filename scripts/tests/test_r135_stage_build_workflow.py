"""Safety and identity contracts for the non-publish stage build."""
from pathlib import Path
import unittest
import yaml

ROOT = Path(__file__).resolve().parents[2]


class StageBuildWorkflowTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.text = (ROOT / '.github/workflows/r135-stage-build.yml').read_text()
        cls.workflow = yaml.safe_load(cls.text)
        cls.ci = yaml.safe_load((ROOT / '.github/workflows/ci.yml').read_text())

    def test_caller_requires_explicit_branch_and_receipt(self):
        job = self.ci['jobs']['r135-stage-build']
        self.assertIn('r135/android-stage-speed-cloud', job['if'])
        self.assertIn("inputs.r135_source_sha != ''", job['if'])
        self.assertIn("inputs.r135_source_ci_run_id != ''", job['if'])
        self.assertEqual(job['uses'], './.github/workflows/r135-stage-build.yml')
        for text in ('.head_sha == $sha', '.head_branch == $branch',
                     '.conclusion == "success"', 'branches/$branch',
                     'git -C source rev-parse HEAD'):
            self.assertIn(text, self.text)

    def test_isolated_environment_and_no_private_artifacts(self):
        build = self.workflow['jobs']['build']
        self.assertEqual(build['environment'], 'android-r135-stage-candidate')
        for text in ('required_reviewers', 'custom_branch_policies == true',
                     '(.branch_policies | length == 1)',
                     '[[ "$BUNDLE_TOKEN_PRESENT" == true && "$PRODUCTION_KEYSTORE_PRESENT" == false ]]',
                     "'delivery_eligible': False", "'release_eligible': False"):
            self.assertIn(text, self.text)
        uploads = [s for s in build['steps'] if s.get('uses', '').startswith('actions/upload-artifact@')]
        self.assertEqual(len(uploads), 2)
        paths = [line.strip() for step in uploads for line in step['with']['path'].splitlines()]
        self.assertEqual(set(paths), {
            'evidence/candidate-identity.json', 'evidence/jar-fixes.json',
            'evidence/release-signing-disposition.json', 'evidence/test-signature.txt',
            'evidence/debug-signature.txt', 'evidence/fresh-launch.png',
            '${{ runner.temp }}/android-observation/samples.jsonl',
            '${{ runner.temp }}/android-observation/status.json',
        })
        for text in ('gh release', 'environment: android-signing'):
            self.assertNotIn(text, self.text)
        for text in ('-accel on', 'ro.build.version.sdk', 'pm clear',
                     'exec-out sha256sum', 'r135-stage-candidate-test-signed.apk',
                     ':app:assembleDebug', 'net.oreki.antimatterdimensions.debug',
                     '.debug_apk_sha256', 'cloud_long_run_observer.py',
                     'OREKI_OBSERVATION_COMMENT_ID', 'ACTIONS_RUNTIME_TOKEN',
                     '@actions/artifact@6.3.1', "'10800'"):
            self.assertIn(text, self.text)
        self.assertEqual(build['permissions']['issues'], 'write')
        self.assertEqual(self.ci['jobs']['r135-stage-build']['permissions']['issues'], 'write')


if __name__ == '__main__':
    unittest.main()
