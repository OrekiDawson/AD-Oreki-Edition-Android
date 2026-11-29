"""R133 pace candidate hosted non-publish workflow contract."""
import json
from pathlib import Path
import subprocess
import unittest

import yaml

ROOT = Path(__file__).resolve().parents[2]
WORKFLOW = ROOT / ".github/workflows/r133-pace-candidate-nonpublish.yml"
CI_WORKFLOW = ROOT / ".github/workflows/ci.yml"
SOURCE = "53e22137b966d7cbfdc8eec576f738394d817f37"


class PaceCandidateWorkflowTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.text = WORKFLOW.read_text(encoding="utf-8")
        cls.workflow = yaml.safe_load(cls.text)
        cls.ci_text = CI_WORKFLOW.read_text(encoding="utf-8")

    def test_reusable_workflow_cannot_define_concurrency(self):
        self.assertNotIn("\nconcurrency:\n", self.text)
        self.assertIn("workflow_call:", self.text)

    def test_trigger_is_manual_and_branch_scoped(self):
        triggers = self.workflow.get(True, self.workflow.get("on", {}))
        self.assertEqual(set(triggers), {"workflow_call", "workflow_dispatch"})
        self.assertEqual(self.workflow["permissions"], {"contents": "read"})
        self.assertIn("refs/heads/r133/android-pace-candidate", self.text)
        self.assertIn(SOURCE, self.text)
        self.assertIn('github.ref == \'refs/heads/r133/android-pace-candidate\'', self.text)

    def test_requires_exact_source_ci_receipt(self):
        self.assertIn("source_ci_run_id", self.workflow["on"]["workflow_dispatch"]["inputs"])
        self.assertIn('.path == ".github/workflows/ci.yml"', self.text)
        self.assertIn('.event == "workflow_dispatch"', self.text)
        self.assertIn('.name == "Source checks (no proprietary APK baseline)"', self.text)
        self.assertIn('.conclusion == "success"', self.text)
        self.assertNotIn('.conclusion == "success" and', self.text)
        self.assertIn('.head_sha == $sha', self.text)
        self.assertIn('.head_branch == $branch', self.text)
        self.assertIn('[[ "$SOURCE_SHA" == "$EXPECTED_SOURCE_SHA" ]]', self.text)
        self.assertIn('EXPECTED_SOURCE_CI_RUN_ID: "46281313945"', self.text)
        self.assertIn('[[ "$SOURCE_CI_RUN_ID" == "$EXPECTED_SOURCE_CI_RUN_ID" ]]', self.text)
        self.assertNotIn("697435f2baaf8dc9507d0e17f6ca8e82e5b206f8", self.text)

    def test_registered_ci_uses_offline_identity_verifier(self):
        for value in (
            "ref: ${{ github.sha }}",
            "path: orchestration",
            "sparse-checkout: scripts/verify_pace_source_receipt.py",
            "python3 orchestration/scripts/verify_pace_source_receipt.py",
            "--workflow-id 415873832",
            "--run-attempt 1",
            "--run-conclusion failure",
            "--source-sha \"$source_sha\"",
            "--branch r133/android-pace-candidate",
            "--job-name 'Source checks (no proprietary APK baseline)'",
            "name: r133-pace-source-receipt",
            "APK build, short smoke and directed stage remain BLOCKED/NOT RUN",
        ):
            with self.subTest(value=value):
                self.assertIn(value, self.ci_text)
        self.assertNotIn("uses: ./.github/workflows/r133-pace-candidate-nonpublish.yml", self.ci_text)
        self.assertNotIn("environment: android-signing", self.ci_text[self.ci_text.index("  pace-candidate-nonpublish:"):])
        self.assertNotIn("secrets.", self.ci_text[self.ci_text.index("  pace-candidate-nonpublish:"):])

    def test_build_is_explicitly_unsigned_and_not_delivery_eligible(self):
        self.assertIn("environment: android-pace-candidate", self.text)
        self.assertNotIn("environment: android-candidate", self.text)
        self.assertNotIn("environment: android-signing", self.text)
        # The dedicated environment gate may inspect production-secret presence
        # only to reject it; neither value may be passed to a build or signing step.
        self.assertEqual(self.text.count("secrets.OREKI_KEYSTORE_B64"), 1)
        self.assertEqual(self.text.count("secrets.OREKI_KS_PASS"), 1)
        self.assertIn("PRODUCTION_KEYSTORE_PRESENT:", self.text)
        self.assertIn("oreki.allowUnsignedReleaseExperiment=true", self.text)
        self.assertIn('"unsigned-release-experiment-explicit"', self.text)
        self.assertIn("'delivery_eligible': False", self.text)
        self.assertIn("'release_eligible': False", self.text)
        self.assertIn("'distribution_eligible': False", self.text)
        self.assertIn("ephemeral-v3-test-only", self.text)
        self.assertIn("apksigner", self.text)
        self.assertIn("rm -rf evidence", self.text)
        self.assertNotIn("actions/download-artifact", self.text)
        self.assertNotIn("name: r133-pace-candidate-unsigned", self.text)

    def test_dedicated_environment_is_fail_closed_and_has_no_production_signing(self):
        for value in (
            "Require dedicated protected candidate environment",
            "BUNDLE_TOKEN_PRESENT: ${{ secrets.OREKI_BUILD_BUNDLE_TOKEN != '' }}",
            "PRODUCTION_KEYSTORE_PRESENT: ${{ secrets.OREKI_KEYSTORE_B64 != '' || secrets.OREKI_KS_PASS != '' }}",
            "[[ \"$BUNDLE_TOKEN_PRESENT\" == true ]]",
            "[[ \"$PRODUCTION_KEYSTORE_PRESENT\" == false ]]",
            ".type == \"required_reviewers\"",
            ".deployment_branch_policy.custom_branch_policies == true",
            "deployment-branch-policies",
            "(.branch_policies | type == \"array\")",
            "(.branch_policies | length == 1)",
            "(.branch_policies[0].type == \"branch\")",
            "(.branch_policies[0].name == $branch)",
        ):
            with self.subTest(value=value):
                self.assertIn(value, self.text)

    def _branch_policy_jq(self):
        steps = self.workflow["jobs"]["build"]["steps"]
        step = next(step for step in steps
                    if step["name"] == "Require dedicated protected candidate environment")
        script = step["run"]
        marker = 'jq -e --arg branch "$PACE_BRANCH" \''
        start = script.index(marker) + len(marker)
        end = script.index("' <<< \"$branches\"", start)
        return script[start:end]

    def _branch_policy_matches(self, branch_policies):
        result = subprocess.run(
            ["jq", "-e", "--arg", "branch", "r133/android-pace-candidate",
             self._branch_policy_jq()],
            input=json.dumps({"branch_policies": branch_policies}),
            text=True,
            capture_output=True,
        )
        return result.returncode == 0

    def test_branch_policy_requires_entire_list_to_be_exact(self):
        target = {"id": 1, "name": "r133/android-pace-candidate", "type": "branch"}
        self.assertTrue(self._branch_policy_matches([target]))
        self.assertFalse(self._branch_policy_matches([
            target,
            {"id": 2, "name": "main", "type": "branch"},
        ]))
        self.assertFalse(self._branch_policy_matches([
            target,
            {"id": 3, "name": "r133/android-pace-candidate", "type": "tag"},
        ]))
        self.assertFalse(self._branch_policy_matches([
            {"id": 3, "name": "r133/android-pace-candidate", "type": "tag"},
        ]))
        self.assertFalse(self._branch_policy_matches([target, target]))
        self.assertFalse(self._branch_policy_matches([]))

    def test_private_inputs_are_pinned_and_extracted_safely(self):
        for value in (
            "OREKI_BUILD_BUNDLE_URL",
            "OREKI_BUILD_BUNDLE_SHA256",
            "secrets.OREKI_BUILD_BUNDLE_TOKEN",
            "sha256sum --check --status",
            "tar.extractall(root, filter='data')",
            "unsafe bundle entry",
            "gamejar/game-hybrid-sig.jar",
        ):
            with self.subTest(value=value):
                self.assertIn(value, self.text)
        self.assertNotIn("GITHUB_TOKEN cannot", self.text)

    def test_workflow_contains_no_release_or_publish_action(self):
        forbidden = (
            "gh release create",
            "gh release upload",
            "gh release edit",
            "--publish",
            "publish_four_channels.py --publish",
            "pull_stable_release.py",
        )
        for value in forbidden:
            with self.subTest(value=value):
                self.assertNotIn(value, self.text)

    def test_directed_stage_is_separate_from_short_smoke(self):
        inputs = self.workflow["on"]["workflow_dispatch"]["inputs"]
        self.assertEqual(inputs["directed_seconds"]["default"], "2250")
        self.assertIn("(( DIRECTED_SECONDS >= 2100 && DIRECTED_SECONDS <= 2400 ))", self.text)
        self.assertIn("short-smoke.jsonl", self.text)
        self.assertIn("directed.jsonl", self.text)
        self.assertIn("first_break_wall_s", self.text)
        self.assertIn("first_eternity_wall_s", self.text)
        self.assertIn("directed window ended before first Break", self.text)
        self.assertIn("directed window ended before first Eternity", self.text)

    def test_fresh_smoke_clears_only_hosted_app_data_and_checks_real_events(self):
        for value in (
            "system-images;android-37.0;google_apis;x86_64",
            "adb -s \"$ANDROID_SERIAL\" shell pm clear \"$PACKAGE\"",
            "/data/data/$PACKAGE/files/player.json",
            "tutorialActive",
            "tutorialState",
            "short-smoke.jsonl",
            "directed.jsonl",
            "FATAL EXCEPTION",
        ):
            with self.subTest(value=value):
                self.assertIn(value, self.text)
        self.assertNotIn("run-as", self.text)
        self.assertNotIn("savestates/", self.text)

    def test_fresh_smoke_accepts_start_dialog_and_uses_monotonic_infinity(self):
        for value in (
            "uiautomator dump /sdcard/r133-pace-ui.xml",
            "('开始游戏', '确定', 'OK')",
            "shell input tap $tap",
            "(x.get('infinities') or 0) > 0",
        ):
            with self.subTest(value=value):
                self.assertIn(value, self.text)
        directed = self.text[self.text.index("Run directed 35-40 minute"):]
        self.assertNotIn("(x.get('bigCrunches') or 0) > 0", directed)


if __name__ == "__main__":
    unittest.main()
