"""Single-channel execution contract for GitHub Actions hosted delivery."""
import argparse
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import publish_four_channels as p


APK_SHA = "a" * 64
SOURCE_SHA = "b" * 40


def manifest_for(apk: Path, report: Path) -> dict:
    return {
        "schema": 1,
        "build": {
            "source_apk": str(apk),
            "verify_report": str(report),
            "source_sha256": APK_SHA,
            "versionName": "3.21.0",
            "versionCode": "30210000",
            "verify_failed": 0,
            "candidate_run_id": 100,
        },
        "release": {"apk": str(apk), "sha256": APK_SHA, "size": 1},
    }


class ChannelComponentTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.apk = self.root / "candidate.apk"
        self.apk.write_bytes(b"apk")
        self.report = self.root / "verify-release.json"
        self.report.write_text(json.dumps({
            "status": "PASS", "failed": 0, "sha256": APK_SHA,
            "candidate_run_id": 100, "verification_run_id": 101,
        }), encoding="utf-8")
        self.manifest = self.root / "release-manifest.json"
        self.manifest.write_text(json.dumps(manifest_for(self.apk, self.report)), encoding="utf-8")
        self.state = self.root / "channel-state.json"
        self.result = self.root / "channel-result.json"
        self.argv = [
            "publish_four_channels.py", "--publish", "--channel", "github",
            "--apk", str(self.apk), "--version", "3.21.0",
            "--manifest", str(self.manifest),
            "--state-file", str(self.state), "--result-json", str(self.result),
            "--candidate-run-id", "100", "--verification-run-id", "101",
            "--source-sha", SOURCE_SHA, "--github-target", SOURCE_SHA,
        ]
        self.info = {"sha256": APK_SHA, "size_bytes": 3}

    def test_single_channel_result_json_and_workflow_identity(self):
        def publish(*args, **kwargs):
            return "created", 2
        with (mock.patch.object(p.sys, "argv", self.argv),
              mock.patch.object(p, "inspect_apk", return_value=self.info),
              mock.patch.object(p, "local_dir", return_value=self.root / "release"),
              mock.patch.object(p, "github_repo", return_value="owner/repo"),
              mock.patch.object(p, "github_publish", side_effect=publish)):
            self.assertEqual(p.main(), 0)
        item = json.loads(self.result.read_text(encoding="utf-8"))
        self.assertEqual(item["schema_version"], 1)
        self.assertEqual(item["apk_sha256"], APK_SHA)
        self.assertEqual(item["channel"], "github")
        self.assertEqual(item["status"], "success")
        self.assertEqual(item["attempts"], 2)
        self.assertEqual(item["verified_workflow"], {
            "candidate_run_id": 100,
            "verification_run_id": 101,
            "source_sha": SOURCE_SHA,
            "manifest_sha256": p.sha256_file(self.manifest),
            "verify_report_sha256": p.sha256_file(self.report),
        })

    def test_success_for_same_apk_is_idempotent_and_does_not_call_channel(self):
        self.state.write_text(json.dumps({
            "schema_version": 1, "version": "3.21.0", "apk_sha256": APK_SHA,
            "channels": {"github": {"status": "success", "apk_sha256": APK_SHA}},
        }), encoding="utf-8")
        with (mock.patch.object(p.sys, "argv", self.argv),
              mock.patch.object(p, "inspect_apk", return_value=self.info),
              mock.patch.object(p, "local_dir", return_value=self.root / "release"),
              mock.patch.object(p, "github_repo", return_value="owner/repo"),
              mock.patch.object(p, "github_publish") as publish):
            self.assertEqual(p.main(), 0)
        publish.assert_not_called()
        item = json.loads(self.result.read_text(encoding="utf-8"))
        self.assertEqual(item["status"], "already-success")
        self.assertEqual(item["attempts"], 0)

    def test_failed_channel_is_persisted_with_kind_and_result(self):
        with (mock.patch.object(p.sys, "argv", self.argv),
              mock.patch.object(p, "inspect_apk", return_value=self.info),
              mock.patch.object(p, "local_dir", return_value=self.root / "release"),
              mock.patch.object(p, "github_repo", return_value="owner/repo"),
              mock.patch.object(p, "read_published_latest_tag", return_value=None),
              mock.patch.object(p, "github_publish", side_effect=RuntimeError("HTTP 401 invalid_grant"))):
            self.assertEqual(p.main(), 2)
        state = json.loads(self.state.read_text(encoding="utf-8"))
        entry = state["channels"]["github"]
        self.assertEqual(entry["status"], "failed")
        self.assertEqual(entry["error_kind"], "credential-expired")
        self.assertEqual(entry["apk_sha256"], APK_SHA)
        item = json.loads(self.result.read_text(encoding="utf-8"))
        self.assertEqual(item["status"], "failed")
        self.assertEqual(item["error_kind"], "credential-expired")

    def test_retry_failed_skips_success_channel(self):
        self.state.write_text(json.dumps({
            "schema_version": 1, "version": "3.21.0", "apk_sha256": APK_SHA,
            "channels": {"github": {"status": "success", "apk_sha256": APK_SHA}},
        }), encoding="utf-8")
        argv = [*self.argv, "--retry-failed"]
        with (mock.patch.object(p.sys, "argv", argv),
              mock.patch.object(p, "inspect_apk", return_value=self.info),
              mock.patch.object(p, "local_dir", return_value=self.root / "release"),
              mock.patch.object(p, "github_repo", return_value="owner/repo"),
              mock.patch.object(p, "github_publish") as publish):
            self.assertEqual(p.main(), 0)
        publish.assert_not_called()
        item = json.loads(self.result.read_text(encoding="utf-8"))
        self.assertEqual(item["status"], "already-success")


class ErrorPolicyTests(unittest.TestCase):
    def test_only_transient_and_rate_limit_are_retryable(self):
        self.assertTrue(p.is_transient_error(RuntimeError("HTTP 503 unavailable")))
        self.assertTrue(p.is_transient_error(RuntimeError("connection reset by peer")))
        self.assertTrue(p.is_transient_error(RuntimeError("Quota exceeded: RATE_LIMIT_EXCEEDED")))
        self.assertFalse(p.is_transient_error(RuntimeError("HTTP 401 Unauthorized")))
        self.assertFalse(p.is_transient_error(RuntimeError("access token expired")))
        self.assertFalse(p.is_transient_error(RuntimeError("APK SHA-256 mismatch")))

    def test_retry_stops_after_transient_budget(self):
        calls = 0
        sleeps = []

        def flaky():
            nonlocal calls
            calls += 1
            raise RuntimeError("HTTP 503")

        with self.assertRaises(p.TransientRetryExhausted) as raised:
            p.run_with_transient_retry(flaky, label="channel", sleeper=sleeps.append,
                                       backoff=(0, 0))
        self.assertEqual(calls, 3)
        self.assertEqual(sleeps, [0, 0])
        self.assertEqual(raised.exception.attempts, 3)

    def test_permanent_error_runs_once(self):
        calls = 0
        sleeps = []

        def forbidden():
            nonlocal calls
            calls += 1
            raise RuntimeError("HTTP 403 forbidden")

        with self.assertRaisesRegex(RuntimeError, "403"):
            p.run_with_transient_retry(forbidden, label="channel", sleeper=sleeps.append,
                                       backoff=(0, 0))
        self.assertEqual(calls, 1)
        self.assertEqual(sleeps, [])

    def test_state_persistence_redacts_nested_credentials(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            state = {
                "apk_sha256": APK_SHA,
                "channels": {"one": {"detail": "Authorization: Bearer abcdef"}},
                "nested": [{"access_token": "secret-value"}],
            }
            p.save_state(root, state)
            persisted = (root / "release-info.json").read_text(encoding="utf-8")
        self.assertNotIn("abcdef", persisted)
        self.assertNotIn("secret-value", persisted)
        self.assertIn("[REDACTED]", persisted)

    def test_redaction_and_classification(self):
        message = "Authorization: Bearer abc access_token=secret password=hunter2"
        redacted = p.redact_sensitive_text(message)
        self.assertNotIn("abc", redacted)
        self.assertNotIn("secret", redacted)
        self.assertNotIn("hunter2", redacted)
        self.assertEqual(p.classify_error(RuntimeError("access token expired")), "credential-expired")
        self.assertEqual(p.classify_error(RuntimeError("HTTP 401 invalid_grant")), "credential-expired")
        self.assertEqual(p.classify_error(RuntimeError("permission denied")), "credential-invalid")


class SshNoninteractiveTests(unittest.TestCase):
    def test_special_identity_is_explicit_batch_only(self):
        with tempfile.TemporaryDirectory() as tmp:
            key = Path(tmp) / "dedicated key"
            key.write_text("private", encoding="utf-8")
            env = p.noninteractive_ssh_environment(key)
        self.assertEqual(env["GIT_TERMINAL_PROMPT"], "0")
        self.assertEqual(env["SSH_ASKPASS_REQUIRE"], "never")
        self.assertIn("BatchMode=yes", env["GIT_SSH_COMMAND"])
        self.assertIn("IdentitiesOnly=yes", env["GIT_SSH_COMMAND"])
        self.assertIn("PasswordAuthentication=no", env["GIT_SSH_COMMAND"])
        self.assertIn("ssh -i", env["GIT_SSH_COMMAND"])

    def test_run_injects_batch_mode_for_ssh(self):
        captured = {}

        def fake_run(cmd, **kwargs):
            captured.update(kwargs)
            return subprocess.CompletedProcess(cmd, 0, "", "")

        with (mock.patch.object(p.subprocess, "run", side_effect=fake_run),
              mock.patch.dict(p.os.environ, {"SSH_IDENTITY_FILE": "/missing/key"}, clear=False)):
            with self.assertRaisesRegex(RuntimeError, "SSH 专用密钥不存在"):
                p.run(["ssh", "example.invalid", "true"])


class OAuthFallbackTests(unittest.TestCase):
    def test_rclone_oauth_refresh_is_noninteractive(self):
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "candidate.apk"
            apk.write_bytes(b"apk")
            info = {"sha256": p.sha256_file(apk), "size_bytes": 3}
            calls = []

            def fake_run(cmd, **kwargs):
                calls.append(cmd)
                if cmd[:2] == ["rclone", "lsjson"]:
                    return subprocess.CompletedProcess(
                        cmd, 0, json.dumps({"Size": 3}), "")
                return subprocess.CompletedProcess(cmd, 0, "", "")

            with (mock.patch.object(p, "run", side_effect=fake_run),
                  mock.patch.object(p, "rclone_onedrive_singlepart_supported", return_value=False)):
                p.rclone_publish("OneDrive", "onedrive", "Apps/AD", apk, info, False)
        rclone_calls = [cmd for cmd in calls if cmd[:1] == ["rclone"]]
        self.assertEqual(len(rclone_calls), 2)
        self.assertTrue(all("--ask-password=false" in cmd for cmd in rclone_calls))

    def test_expired_oauth_gets_single_graph_fallback(self):
        args = argparse.Namespace(
            dry_run=False, no_promote=False, release_notes_file=None,
            release_title=None, github_target="main", state_file=None,
        )
        info = {"sha256": APK_SHA, "size_bytes": 3}
        state = {"apk_sha256": APK_SHA, "channels": {}}
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "candidate.apk"
            apk.write_bytes(b"apk")
            with (mock.patch.object(p, "resolve_remote", return_value=("onedrive", "env")),
                  mock.patch.object(p, "setting", side_effect=lambda _key, default=None: default),
                  mock.patch.object(p, "rclone_publish", side_effect=RuntimeError("access token expired")),
                  mock.patch.object(p, "onedrive_graph_fallback", return_value="graph ok") as fallback):
                detail, attempts = p.execute_channel(
                    "onedrive", root=Path(tmp), apk=apk, version="3.21.0",
                    apk_info=info, state=state, args=args,
                    release_id="3.21.0-aaaaaaaa", channel_apk_name=p.STABLE_APK_NAME,
                )
        self.assertEqual(detail, "graph ok")
        self.assertEqual(attempts, 2)
        fallback.assert_called_once()

    def test_invalid_oauth_is_not_retried_as_graph_fallback(self):
        args = argparse.Namespace(
            dry_run=False, no_promote=False, release_notes_file=None,
            release_title=None, github_target="main", state_file=None,
        )
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "candidate.apk"
            apk.write_bytes(b"apk")
            with (mock.patch.object(p, "resolve_remote", return_value=("onedrive", "env")),
                  mock.patch.object(p, "setting", side_effect=lambda _key, default=None: default),
                  mock.patch.object(p, "rclone_publish", side_effect=RuntimeError("permission denied")),
                  mock.patch.object(p, "onedrive_graph_fallback") as fallback):
                with self.assertRaisesRegex(RuntimeError, "permission denied"):
                    p.execute_channel(
                        "onedrive", root=Path(tmp), apk=apk, version="3.21.0",
                        apk_info={"sha256": APK_SHA, "size_bytes": 3}, state={}, args=args,
                        release_id="3.21.0-aaaaaaaa", channel_apk_name=p.STABLE_APK_NAME,
                    )
        fallback.assert_not_called()


if __name__ == "__main__":
    unittest.main()
