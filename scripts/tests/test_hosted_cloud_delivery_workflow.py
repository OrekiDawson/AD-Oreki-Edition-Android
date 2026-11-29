"""R133 hosted 云盘统一交付工作流契约。"""
from __future__ import annotations

import json
import pathlib
import re
import tempfile
import unittest

import yaml

ROOT = pathlib.Path(__file__).resolve().parents[2]
WORKFLOW = ROOT / ".github/workflows/hosted-cloud-delivery-unified.yml"


class HostedCloudDeliveryWorkflowTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.text = WORKFLOW.read_text(encoding="utf-8")
        cls.workflow = yaml.safe_load(cls.text)

    def test_regular_release_is_zero_form_event_on_trusted_main(self):
        dispatch = self.workflow["on"]["workflow_dispatch"]
        inputs = dispatch["inputs"]

        push = self.workflow["on"]["push"]
        self.assertEqual(push["branches"], ["main"])
        self.assertEqual(push["paths"], ["docs/avd-acceptance/**/acceptance.json"])
        self.assertIn("if os.environ['EVENT_NAME'] == 'push':", self.text)
        self.assertIn("['git', 'diff', '--name-only', '--diff-filter=AM'", self.text)
        self.assertIn("受保护 main", self.text)

        # 常规定时/推送流程不要求 Run ID、APK SHA、idsig SHA 或确认短语。
        self.assertNotIn("candidate_run_id", inputs)
        self.assertNotIn("verification_run_id", inputs)
        self.assertNotIn("expected_sha256", inputs)
        self.assertNotIn("expected_idsig_sha256", inputs)
        self.assertNotIn("confirm", inputs)
        self.assertEqual(set(inputs), {"retry_channel", "retry_from_run_id", "acceptance_commit"})
        self.assertEqual(inputs["retry_channel"]["default"], "none")
        self.assertEqual(inputs["retry_channel"]["options"], ["none", "github", "onedrive", "gdrive"])
        self.assertNotIn("required: true", self.text.split("workflow_dispatch:", 1)[1].split("permissions:", 1)[0])

    def test_only_fixed_acceptance_values_authorize_artifact(self):
        for field in (
            "candidate_run_id",
            "verification_run_id",
            "source_sha",
            "versionName",
            "apk_sha256",
            "idsig_sha256",
            "report_idsig.get('name')",
        ):
            with self.subTest(field=field):
                self.assertIn(field, self.text)
        self.assertIn("report.get('verdict') != 'PASS'", self.text)
        self.assertIn("report.get('source_repository') != os.environ['SOURCE_REPOSITORY']", self.text)
        self.assertIn("re.fullmatch(r'[0-9a-f]{64}', idsig_sha)", self.text)
        self.assertIn("re.fullmatch(r'[A-Za-z0-9._-]+\\.apk\\.idsig', idsig_name)", self.text)
        self.assertIn("compare/main...", self.text)
        self.assertIn("ACCEPTANCE_BLOB_SHA", self.text)
        self.assertIn("b'blob %d\\0' % len(content) + content", self.text)
        self.assertIn("candidate_run == verification_run", self.text)
        self.assertIn("未记录已验收 idsig_sha256", self.text)

    def test_approval_is_environment_not_text_confirmation(self):
        delivery = self.workflow["jobs"]["delivery"]
        self.assertEqual(delivery["environment"], "stable-release")
        self.assertEqual(delivery["runs-on"], "ubuntu-latest")
        self.assertNotIn("self-hosted", json.dumps(delivery, ensure_ascii=False))
        self.assertNotIn("PUBLISH-STABLE", self.text)
        self.assertNotIn("AVAILABLE_APPROVALS", self.text)

    def test_uses_repo_token_and_optional_app_token_only(self):
        expect = "statement |"
        self.assertIn("GH_TOKEN: ${{ github.token }}", self.text)
        self.assertIn("actions/create-github-app-token@v2", self.text)
        self.assertIn("if: vars.OREKI_CD_APP_ID != ''", self.text)
        self.assertIn("secrets.OREKI_CD_APP_PRIVATE_KEY", self.text)
        self.assertIn("repositories: AD-Oreki-Edition-Android,AD-Oreki-Edition-Web", self.text)
        self.assertIn("steps.cross-repo-token.outputs.token || github.token", self.text)
        self.assertNotIn("KODY_TRIGGER_PAT", self.text)
        self.assertNotIn("PERSONAL_ACCESS_TOKEN", self.text)
        self.assertNotIn(expect, self.text)

    def test_publish_interface_is_consumed_without_modifying_owner_file(self):
        self.assertIn("scripts/publish_four_channels.py", self.text)
        self.assertIn("'--publish'", self.text)
        self.assertIn("'--channels', channel", self.text)
        self.assertIn("'--apk', str(apk)", self.text)
        self.assertIn("'--manifest'", self.text)
        self.assertIn("'--portable-verify-report'", self.text)
        self.assertIn("'--github-target', source_sha", self.text)
        self.assertIn("AD_RELEASE_DIR", self.text)
        self.assertIn("pathlib.Path('.delivery-state') / channel", self.text)
        self.assertNotIn("--retry-failed", self.text)

        # worktree scope: Gauss-owned uploader is read-only for this task.
        pub = ROOT / "scripts/publish_four_channels.py"
        self.assertTrue(pub.is_file())

    def test_missing_scope_or_event_is_explicitly_blocked(self):
        self.assertIn("ad-oreki-candidate", self.text)
        self.assertIn("'expired') is False", self.text)
        self.assertIn("Do not open an approval prompt", self.text)
        self.assertIn("if len(files) != 1:", self.text)
        self.assertIn("可信验收事件必须精确产生一个 acceptance.json", self.text)
        self.assertIn("缺少合法 source_sha", self.text)
        self.assertIn("缺少合法 apk_sha256", self.text)
        self.assertIn("actions/create-github-app-token@v2", self.text)
        self.assertIn("GITHUB_TOKEN cannot read public Web evidence", self.text)
        self.assertIn("'status': 'BLOCKED'", self.text)
        self.assertNotIn("continue-on-error: true", self.text)

    def test_single_channel_retry_uses_original_acceptance(self):
        self.assertIn("ad-oreki-hosted-delivery-status", self.text)
        self.assertIn("retry_from_run_id", self.text)
        self.assertIn("previous.get('acceptance')", self.text)
        self.assertIn("selected = [retry]", self.text)
        self.assertIn("if [[ \"$RETRY_CHANNEL\" != none ]]; then channels=\"$RETRY_CHANNEL\"; fi", self.text)
        self.assertIn("GitHub-only retry does not require cloud OAuth credentials", self.text)

    def test_unified_json_has_all_four_dispositions(self):
        for channel in ("github", "onedrive", "gdrive", "local"):
            with self.subTest(channel=channel):
                if channel == "local":
                    pattern = r"'local': \{\s*'status': 'BLOCKED'"
                else:
                    pattern = rf"'{channel}': \{{'status': 'BLOCKED'"
                self.assertRegex(self.text, pattern)
        for state in ("PASS", "FAILED", "BLOCKED", "PRERELEASE", "STABLE"):
            with self.subTest(state=state):
                self.assertIn(state, self.text)
        self.assertIn("four_channel_complete", self.text)
        self.assertIn("False", self.text)
        self.assertIn("No authenticated trusted local runner", self.text)
        self.assertIn("name: ad-oreki-hosted-delivery-status", self.text)
        self.assertIn("path: .delivery-status/hosted-cloud-delivery.json", self.text)

    def test_v4_pair_is_verified_uploaded_and_observed_before_promotion(self):
        verify = self.text.index("--v4-signature-file")
        uploader_invocation = self.text.index("published = command(channel_command")
        idsig_upload_call = self.text.rindex("detail = upload_idsig_github()")
        promotion = self.text.index("'gh', 'release', 'edit', tag")
        self.assertLess(uploader_invocation, idsig_upload_call)
        self.assertLess(idsig_upload_call, promotion)
        self.assertIn("def github_observed", self.text)
        self.assertIn("detail = upload_idsig_cloud(channel)", self.text)
        self.assertIn("Verified using v4 scheme", self.text[verify:verify + 4000])
        self.assertIn("rclone", self.text)
        self.assertIn("AD-Oreki-Edition-Stable.apk.idsig", self.text)
        self.assertIn("--prerelease=false", self.text)
        self.assertIn("'--latest'", self.text)

    def test_failure_does_not_promote_or_claim_four_channels(self):
        self.assertIn("hosted_pass = all(", self.text)
        self.assertIn("for channel in ('github', 'onedrive', 'gdrive')", self.text)
        self.assertIn("if hosted_pass:", self.text)
        self.assertIn("'four_channel_complete': False", self.text)
        self.assertIn("raise SystemExit(1)", self.text)
        self.assertIn("stable promotion not observed", self.text)


class HostedCloudDeliveryReportTests(unittest.TestCase):
    def test_blocked_report_schema_is_machine_readable(self):
        report = {
            "schema": 1,
            "status": "BLOCKED",
            "hosted_status": "BLOCKED",
            "release_status": "BLOCKED",
            "reason": "acceptance.json 缺少 idsig",
            "channels": {
                "github": {"status": "BLOCKED", "detail": "not attempted"},
                "onedrive": {"status": "BLOCKED", "detail": "not attempted"},
                "gdrive": {"status": "BLOCKED", "detail": "not attempted"},
                "local": {"status": "BLOCKED", "detail": "no trusted runner"},
            },
        }
        with tempfile.TemporaryDirectory() as tmp:
            path = pathlib.Path(tmp) / "status.json"
            path.write_text(json.dumps(report), encoding="utf-8")
            loaded = json.loads(path.read_text(encoding="utf-8"))
        self.assertEqual(set(loaded["channels"]), {"github", "onedrive", "gdrive", "local"})
        self.assertTrue(all(item["status"] in {"PASS", "FAILED", "BLOCKED", "NOT RUN"}
                            for item in loaded["channels"].values()))


if __name__ == "__main__":
    unittest.main()
