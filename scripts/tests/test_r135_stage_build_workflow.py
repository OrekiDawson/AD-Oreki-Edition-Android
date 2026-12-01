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
        self.assertEqual(len(uploads), 1)
        paths = uploads[0]['with']['path']
        self.assertNotIn('.apk', paths)
        self.assertNotIn('player', paths)
        self.assertIn('evidence/candidate-identity.json', paths)
        for text in ('avdmanager', 'emulator', 'gh release', 'environment: android-signing'):
            self.assertNotIn(text, self.text)


if __name__ == '__main__':
    unittest.main()
