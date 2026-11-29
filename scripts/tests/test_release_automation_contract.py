"""R133 Stable/Candidate/Verify 自动可信触发与单入口契约。"""
from __future__ import annotations

import pathlib
import unittest

import yaml

ROOT = pathlib.Path(__file__).resolve().parents[2]
RELEASE = ROOT / ".github/workflows/release-unified.yml"
CANDIDATE = ROOT / ".github/workflows/candidate-unified.yml"
VERIFY = ROOT / ".github/workflows/verify-unified.yml"
PRERELEASE = ROOT / ".github/workflows/prerelease-unified.yml"
OLD_ACTIONS_ENTRY = ROOT / ".github/workflows/hosted-cloud-delivery-unified.yml"


class ReleaseAutomationContractTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.release = RELEASE.read_text(encoding="utf-8")
        cls.candidate = CANDIDATE.read_text(encoding="utf-8")
        cls.verify = VERIFY.read_text(encoding="utf-8")
        cls.release_doc = yaml.safe_load(cls.release)
        cls.candidate_doc = yaml.safe_load(cls.candidate)

    def test_release_is_only_automatic_stable_entrypoint(self):
        jobs = self.release_doc["jobs"]
        self.assertEqual([name for name in jobs if "environment" in jobs[name]], ["gate", "publish"])
        self.assertEqual(set(jobs), {"resolve", "gate", "publish"})
        self.assertEqual(jobs["gate"]["environment"], "stable-release")
        self.assertEqual(jobs["publish"]["environment"], "stable-release")
        trigger = self.release_doc["on"]["workflow_run"]
        self.assertEqual(trigger["workflows"], ["Android 源码持续集成"])
        self.assertEqual(trigger["types"], ["completed"])
        self.assertEqual(trigger["branches"], ["main"])
        self.assertIn("WORKFLOW_RUN_CONCLUSION", self.release)
        self.assertIn("WORKFLOW_RUN_EVENT", self.release)
        self.assertIn("WORKFLOW_RUN_BRANCH", self.release)
        self.assertIn("Source CI workflow_run 不是受保护 main 的成功 push", self.release)
        dispatch = self.release.split("workflow_dispatch:", 1)[1].split("permissions:", 1)[0]
        self.assertNotIn("required: true", dispatch)
        self.assertIn("retry_channel", dispatch)
        self.assertIn("retry_from_run_id", dispatch)
        self.assertNotIn("PUBLISH-STABLE", self.release)
        self.assertFalse(OLD_ACTIONS_ENTRY.exists(), "second production workflow must not exist")
        self.assertTrue(PRERELEASE.exists())
        prerelease = PRERELEASE.read_text(encoding="utf-8")
        self.assertIn("environment: android-release-review", prerelease)
        self.assertNotIn("hosted-cloud-delivery-unified", prerelease)

    def test_candidate_auto_trigger_is_only_successful_main_push_ci(self):
        trigger = self.candidate_doc["on"]["workflow_run"]
        self.assertEqual(trigger["workflows"], ["Android 源码持续集成"])
        self.assertEqual(trigger["types"], ["completed"])
        self.assertEqual(trigger["branches"], ["main"])
        self.assertIn("github.event.workflow_run.conclusion == 'success'", self.candidate)
        self.assertIn("github.event.workflow_run.event == 'push'", self.candidate)
        self.assertIn("github.event.workflow_run.head_branch == 'main'", self.candidate)
        self.assertIn("TRIGGER_SHA: ${{ github.event.workflow_run.head_sha }}", self.candidate)

    def test_candidate_builds_truthful_signing_provenance(self):
        for needle in (
            "signing-provenance.json",
            "delivery_eligible",
            "delivery_status",
            "v3.2 scheme",
            "--v4-signature-file",
            "paired_v4_verified",
            "formal V3.0 + V3.2 mixed signature and detached V4 idsig are not both proven",
        ):
            with self.subTest(needle=needle):
                self.assertIn(needle, self.candidate)
        self.assertLess(self.candidate.index("Write AGP provenance, candidate metadata and release manifest"),
                        self.candidate.index("Record signing-scheme provenance without claiming production readiness"))
        self.assertLess(self.candidate.index("Record signing-scheme provenance without claiming production readiness"),
                        self.candidate.index("Upload candidate (not a stable release)"))

    def test_verify_checks_but_does_not_promote_signing_provenance(self):
        for needle in (
            "Candidate artifact is missing signing-provenance.json",
            "Candidate signing provenance does not match candidate metadata",
            "Candidate idsig differs from its signing provenance",
            "'delivery_status': 'PASS' if delivery_eligible else 'BLOCKED'",
        ):
            with self.subTest(needle=needle):
                self.assertIn(needle, self.verify)
        self.assertNotIn("upload-artifact", self.verify.split("Upload receipt", 1)[0])

    def test_release_blocks_before_approval_without_formal_provenance(self):
        gate = self.release_doc["jobs"]["gate"]
        self.assertEqual(gate["needs"], "resolve")
        self.assertTrue(gate["if"].startswith("needs.resolve.outputs.eligible"))
        for needle in (
            "formal V3.0 + V3.2 mixed signature and detached V4 idsig are unavailable",
            "Require formal signing provenance before release authorization",
            "independent verification did not approve formal signing eligibility",
            "signing provenance changed after gate approval",
            "verification receipt candidate Run differs",
            "previous_channels = {}",
        ):
            with self.subTest(needle=needle):
                self.assertIn(needle, self.release)

    def test_single_channel_retry_and_unified_json(self):
        for needle in (
            "channels=(github onedrive gdrive)",
            '--channels "$channel"',
            'AD_RELEASE_DIR="$AD_RELEASE_DIR/$channel"',
            "retry_channel",
            "retry_from_run_id",
            "carried_from_run_id",
            "previous_channels",
            "ad-oreki-unified-release-status",
            "unified-release-status.json",
            "'github': {'status': 'BLOCKED'",
            "'onedrive': {'status': 'BLOCKED'",
            "'gdrive': {'status': 'BLOCKED'",
            "'local': {",
            "'four_channel_complete': False",
        ):
            with self.subTest(needle=needle):
                self.assertIn(needle, self.release)
        self.assertNotIn("--retry-failed", self.release)

    def test_missing_local_receipt_blocks_stable_promotion(self):
        self.assertNotIn("--prerelease=false", self.release)
        steps = self.release_doc["jobs"]["publish"]["steps"]
        self.assertEqual(steps[0]["name"], "Require trusted local delivery before writing stable channels")
        self.assertIn("exit 1", steps[0]["run"])
        finalize = next(step["run"] for step in steps if step["name"] == "Record hosted delivery and the missing local receipt")
        self.assertIn("report['release_status'] = 'BLOCKED'", finalize)
        self.assertIn("if not report['summary']['four_channel_complete']:", finalize)

    def test_candidate_and_verify_do_not_add_long_lived_pats(self):
        for text in (self.candidate, self.verify):
            self.assertIn("${{ github.token }}", text)
            self.assertNotIn("KODY_TRIGGER_PAT", text)
            self.assertNotIn("PERSONAL_ACCESS_TOKEN", text)

    def test_no_secret_or_avd_mutation(self):
        for text in (self.release, self.candidate, self.verify):
            self.assertNotIn("emulator", text.lower())
            self.assertNotIn("avdmanager", text)
            self.assertNotIn("OREKI_KEYSTORE_B64=", text)
            self.assertNotIn("KODY_TRIGGER_PAT", text)


if __name__ == "__main__":
    unittest.main()
