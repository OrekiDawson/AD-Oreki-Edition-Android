import copy
import importlib.util
import os
import subprocess
import tempfile
import unittest
import urllib.request
from unittest import mock
from pathlib import Path

root = Path(__file__).resolve().parents[1]
def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod

fetch = load("fetch", root / "scripts/获取可信AGP回执.py")
fixtures = load("fixtures", root / "tests/可信AGP回执测试.py")


class FakeAPI:
    def __init__(self):
        policy, self.run, self.jobs, self.artifact, self.archive, self.head = fixtures.fixture()
        self.run["path"] = fetch.WORKFLOW
        self.pr = {"number": 12, "state": "open", "base": {"ref": "main", "repo": {"full_name": "owner/android"}},
                   "head": {"sha": self.head, "repo": {"full_name": "owner/android"}}}
        self.branch = {"commit": {"sha": fixtures.WORKFLOW}}
        self.artifacts = [copy.deepcopy(self.artifact)]
        self.after_head = None
        self.pr_calls = 0
        self.partial = False
        self.published = []
        self.checks = []
        self.producer_ancestor = True
        self.ancestry_calls = []
        self.branch_calls = 0
        self.branch_change_after = None
    def json(self, path):
        if path.endswith("/branches/main"):
            self.branch_calls += 1
            branch = copy.deepcopy(self.branch)
            if self.branch_change_after and self.branch_calls >= self.branch_change_after:
                branch["commit"]["sha"] = "e" * 40
            return branch
        if path.endswith("/pulls/12"):
            self.pr_calls += 1
            result = copy.deepcopy(self.pr)
            if self.pr_calls > 1 and self.after_head: result["head"]["sha"] = self.after_head
            return result
        if path.endswith("/actions/runs/7"): return copy.deepcopy(self.run)
        if "/jobs?" in path: return {"total_count": len(self.jobs) + self.partial, "jobs": copy.deepcopy(self.jobs)}
        if "/artifacts?" in path: return {"total_count": len(self.artifacts), "artifacts": copy.deepcopy(self.artifacts)}
        if path.endswith("/actions/artifacts/9"): return copy.deepcopy(self.artifact)
        raise AssertionError(path)
    def get(self, path, limit):
        assert path.endswith("/actions/artifacts/9/zip") and limit == 65536
        return self.archive
    def is_ancestor(self, producer, verifier):
        self.ancestry_calls.append((producer, verifier))
        return self.producer_ancestor
    def receipt_checks(self, repo, head, identity):
        return [c for c in self.checks if c["external_id"] == identity]
    def post_check(self, repo, head, run_id, policy_sha, identity):
        self.published.append((repo, head, run_id, policy_sha, identity))
        self.checks.append({"external_id": identity, "head_sha": head, "status": "completed", "conclusion": "success"})


def verify(api):
    return fetch.verify_from_api(api, "owner/android", 12, 7, fixtures.WORKFLOW, fixtures.WEB, [fixtures.WORKFLOW])


class APIContract(unittest.TestCase):
    def test_dispatch_identifiers_are_canonical_before_publication(self):
        self.assertEqual(fetch.positive_id("12"), 12)
        for value in ("0", "012", "+12", " 12", "12 ", "1e1", "１２", "1" * 21):
            with self.subTest(value=value):
                with self.assertRaises(ValueError): fetch.positive_id(value)

    def test_valid_fixture_round_trip(self):
        self.assertEqual(verify(FakeAPI())["source_sha"], fixtures.SOURCE)
    def test_changed_pr_head_after_read_rejected(self):
        api = FakeAPI(); api.after_head = "e" * 40
        with self.assertRaises(ValueError): verify(api)
    def test_pinned_producer_survives_unrelated_main_update(self):
        api = FakeAPI(); new_main = "f" * 40
        api.branch["commit"]["sha"] = new_main
        result = fetch.verify_from_api(api, "owner/android", 12, 7, new_main, fixtures.WEB, [fixtures.WORKFLOW])
        self.assertEqual(result["source_sha"], fixtures.SOURCE)
        self.assertEqual(api.ancestry_calls, [(fixtures.WORKFLOW, new_main)])
        api.producer_ancestor = False
        with self.assertRaises(ValueError):
            fetch.verify_from_api(api, "owner/android", 12, 7, new_main, fixtures.WEB, [fixtures.WORKFLOW])
        with self.assertRaises(ValueError):
            fetch.verify_from_api(FakeAPI(), "owner/android", 12, 7, fixtures.WORKFLOW, fixtures.WEB, [])
    def test_publish_only_verified_head_and_reject_race(self):
        api = FakeAPI()
        fetch.verify_and_publish(api, "owner/android", 12, 7, fixtures.WORKFLOW, fixtures.WEB, [fixtures.WORKFLOW])
        identity = fetch.check_identity("owner/android", 12, fixtures.SOURCE, 7, fixtures.WORKFLOW)
        self.assertEqual(api.published, [("owner/android", fixtures.SOURCE, 7, fixtures.WORKFLOW, identity)])
        api = FakeAPI(); original = api.json
        def changed_before_publish(path):
            result = original(path)
            if path.endswith("/pulls/12") and api.pr_calls == 3:
                result["head"]["sha"] = "e" * 40
            return result
        api.json = changed_before_publish
        with self.assertRaises(ValueError):
            fetch.verify_and_publish(api, "owner/android", 12, 7, fixtures.WORKFLOW, fixtures.WEB, [fixtures.WORKFLOW])
        self.assertEqual(api.published, [])
        api = FakeAPI(); api.branch_change_after = 3
        with self.assertRaises(ValueError):
            fetch.verify_and_publish(api, "owner/android", 12, 7, fixtures.WORKFLOW, fixtures.WEB, [fixtures.WORKFLOW])
        self.assertEqual(api.published, [])
    def test_untrusted_and_incomplete_sources_rejected(self):
        mutations = [
            lambda a: a.pr["head"]["repo"].update(full_name="attacker/repo"),
            lambda a: a.pr.update(state="closed"),
            lambda a: a.branch["commit"].update(sha="e" * 40),
            lambda a: a.run.update(id=8),
            lambda a: a.run.update(conclusion="failure"),
            lambda a: a.jobs[0].update(conclusion="skipped"),
            lambda a: setattr(a, "partial", True),
            lambda a: a.artifacts.append(copy.deepcopy(a.artifacts[0])),
            lambda a: a.artifact.update(digest="sha256:" + "0" * 64),
        ]
        for mutate in mutations:
            with self.subTest(mutate=mutate):
                api = FakeAPI(); mutate(api)
                with self.assertRaises(ValueError): verify(api)
    def test_redirect_never_forwards_token(self):
        handler = fetch.SafeRedirect()
        req = urllib.request.Request("https://api.github.com/example", headers={"Authorization": "Bearer secret"})
        redirected = handler.redirect_request(req, None, 302, "", {}, "https://storage.example/object")
        self.assertIsNone(redirected.get_header("Authorization"))
        with self.assertRaises(ValueError):
            handler.redirect_request(req, None, 302, "", {}, "http://storage.example/object")
    def test_check_api_request_binds_verified_sha(self):
        class Response:
            status = 201
            def __enter__(self): return self
            def __exit__(self, *args): return False
        client = fetch.GitHub("test-token")
        opener = mock.Mock()
        opener.open.return_value = Response()
        with mock.patch.object(fetch.urllib.request, "build_opener", return_value=opener):
            client.post_check("owner/android", fixtures.SOURCE, 7, fixtures.WORKFLOW, "test-id")
        request = opener.open.call_args.args[0]
        import json
        data = json.loads(request.data)
        self.assertEqual(request.full_url, "https://api.github.com/repos/owner/android/check-runs")
        self.assertEqual(data["head_sha"], fixtures.SOURCE)
        self.assertEqual(data["name"], fetch.CHECK_NAME)
        self.assertEqual(data["conclusion"], "success")
        self.assertEqual(data["external_id"], "test-id")
        self.assertIn(fixtures.WORKFLOW, data["output"]["summary"])

    def test_repeat_and_lost_response_reuse_published_check(self):
        api = FakeAPI()
        args = (api, "owner/android", 12, 7, fixtures.WORKFLOW, fixtures.WEB, [fixtures.WORKFLOW])
        original = api.post_check
        def accepted_then_lost(*args):
            original(*args)
            raise OSError("response lost")
        api.post_check = accepted_then_lost
        with self.assertRaises(OSError): fetch.verify_and_publish(*args)
        api.post_check = original
        fetch.verify_and_publish(*args)
        fetch.verify_and_publish(*args)
        self.assertEqual(len(api.published), 1)

    def test_consume_revalidates_policy_and_never_publishes(self):
        api = FakeAPI()
        args = (api, "owner/android", 12, 7, fixtures.WORKFLOW, fixtures.WEB, [fixtures.WORKFLOW])
        with self.assertRaises(ValueError): fetch.verify_and_publish(*args, consume=True)
        self.assertEqual(api.published, [])
        fetch.verify_and_publish(*args)
        fetch.verify_and_publish(*args, consume=True)
        self.assertEqual(len(api.published), 1)
        api.branch["commit"]["sha"] = "f" * 40
        with self.assertRaises(ValueError): fetch.verify_and_publish(*args, consume=True)
        new_args = (api, "owner/android", 12, 7, "f" * 40, fixtures.WEB, [])
        with self.assertRaises(ValueError): fetch.verify_and_publish(*new_args, consume=True)
        self.assertEqual(len(api.published), 1)

    def test_ambiguous_existing_checks_fail_closed(self):
        api = FakeAPI()
        args = (api, "owner/android", 12, 7, fixtures.WORKFLOW, fixtures.WEB, [fixtures.WORKFLOW])
        fetch.verify_and_publish(*args)
        api.checks.append(copy.deepcopy(api.checks[0]))
        with self.assertRaises(ValueError): fetch.verify_and_publish(*args)
        self.assertEqual(len(api.published), 1)

    def test_check_lookup_filters_identity_and_app_and_rejects_partial_page(self):
        client = fetch.GitHub("synthetic-token")
        wanted = {"name": fetch.CHECK_NAME, "external_id": "identity", "app": {"id": 15368}}
        wrong_app = dict(wanted, app={"id": 1})
        with mock.patch.object(client, "json", return_value={"total_count": 2, "check_runs": [wanted, wrong_app]}) as lookup:
            self.assertEqual(client.receipt_checks("owner/android", fixtures.SOURCE, "identity"), [wanted])
            self.assertIn("filter=all", lookup.call_args.args[0])
        with mock.patch.object(client, "json", return_value={"total_count": 2, "check_runs": [wanted]}):
            with self.assertRaises(ValueError): client.receipt_checks("owner/android", fixtures.SOURCE, "identity")

    def test_check_lookup_restarts_after_concurrent_append(self):
        client = fetch.GitHub("synthetic-token")
        wanted = {"name": fetch.CHECK_NAME, "external_id": "identity", "app": {"id": 15368}}
        other = dict(wanted, external_id="other")
        pages = [
            {"total_count": 101, "check_runs": [wanted] + [other] * 99},
            {"total_count": 102, "check_runs": [other, other]},
            {"total_count": 102, "check_runs": [other] * 100},
            {"total_count": 102, "check_runs": [wanted, other]},
        ]
        with mock.patch.object(client, "json", side_effect=pages) as lookup:
            self.assertEqual(client.receipt_checks("owner/android", fixtures.SOURCE, "identity"), [wanted])
        self.assertEqual([call.args[0].rsplit("page=", 1)[1] for call in lookup.call_args_list],
                         ["1", "2", "1", "2"])

    def test_check_lookup_persistent_pagination_changes_fail_closed(self):
        client = fetch.GitHub("synthetic-token")
        wanted = {"name": fetch.CHECK_NAME, "external_id": "identity", "app": {"id": 15368}}
        pages = [
            {"total_count": 101, "check_runs": [wanted] * 100},
            {"total_count": 102, "check_runs": [wanted] * 2},
        ] * 3
        with mock.patch.object(client, "json", side_effect=pages) as lookup:
            with self.assertRaisesRegex(ValueError, "changed during pagination"):
                client.receipt_checks("owner/android", fixtures.SOURCE, "identity")
        self.assertEqual(lookup.call_count, 6)
        self.assertEqual([call.args[0].rsplit("page=", 1)[1] for call in lookup.call_args_list],
                         ["1", "2", "1", "2", "1", "2"])

    def test_check_lookup_deadline_spans_pages_and_retries(self):
        client = fetch.GitHub("synthetic-token")
        check = {"name": fetch.CHECK_NAME, "external_id": "identity", "app": {"id": 15368}}
        pages = [
            {"total_count": 101, "check_runs": [check] * 100},
            {"total_count": 102, "check_runs": [check] * 2},
            {"total_count": 102, "check_runs": [check] * 100},
        ]
        clock = mock.Mock(side_effect=[0, 0, 10, 10, 20, 45, 60, 60])
        with mock.patch.object(fetch.time, "monotonic", clock), \
             mock.patch.object(client, "json", side_effect=pages) as lookup:
            with self.assertRaisesRegex(ValueError, "deadline exceeded"):
                client.receipt_checks("owner/android", fixtures.SOURCE, "identity")
        self.assertEqual([call.kwargs["timeout"] for call in lookup.call_args_list], [30, 30, 15])
        self.assertEqual([call.args[0].rsplit("page=", 1)[1] for call in lookup.call_args_list],
                         ["1", "2", "1"])

    def test_check_lookup_does_not_request_or_return_after_deadline(self):
        client = fetch.GitHub("synthetic-token")
        check = {"name": fetch.CHECK_NAME, "external_id": "identity", "app": {"id": 15368}}
        with mock.patch.object(fetch.time, "monotonic", side_effect=[0, 60]), \
             mock.patch.object(client, "json") as lookup:
            with self.assertRaisesRegex(ValueError, "deadline exceeded"):
                client.receipt_checks("owner/android", fixtures.SOURCE, "identity")
            lookup.assert_not_called()
        with mock.patch.object(fetch.time, "monotonic", side_effect=[0, 0, 59, 60]), \
             mock.patch.object(client, "json", return_value={"total_count": 1, "check_runs": [check]}) as lookup:
            with self.assertRaisesRegex(ValueError, "deadline exceeded"):
                client.receipt_checks("owner/android", fixtures.SOURCE, "identity")
            self.assertEqual(lookup.call_count, 1)

    def test_get_uses_requested_socket_timeout_and_default(self):
        client = fetch.GitHub("synthetic-token")
        response = mock.MagicMock()
        response.__enter__.return_value.read.return_value = b"{}"
        client.opener.open = mock.Mock(return_value=response)
        client.json("example", timeout=7)
        self.assertEqual(client.opener.open.call_args.kwargs["timeout"], 7)
        client.json("example")
        self.assertEqual(client.opener.open.call_args.kwargs["timeout"], 30)

    def test_real_git_ancestry_with_large_unrelated_diff(self):
        with tempfile.TemporaryDirectory(dir=Path(__file__).parent) as directory:
            def git(*args):
                return subprocess.check_output(["git", "-C", directory, *args], stderr=subprocess.DEVNULL, text=True).strip()
            git("init", "-q")
            path = Path(directory) / "无关样本.txt"
            path.write_text("base\n")
            git("add", path.name)
            git("-c", "user.name=Test", "-c", "user.email=test@example.invalid", "commit", "-qm", "base")
            old = git("rev-parse", "HEAD")
            path.write_text("large unrelated change\n" * 70000)
            git("add", path.name)
            git("-c", "user.name=Test", "-c", "user.email=test@example.invalid", "commit", "-qm", "new")
            new = git("rev-parse", "HEAD")
            cwd = os.getcwd()
            try:
                os.chdir(directory)
                api = fetch.GitHub("synthetic-token")
                self.assertTrue(api.is_ancestor(old, new))
                self.assertFalse(api.is_ancestor(new, old))
                with self.assertRaises(ValueError): api.is_ancestor("f" * 40, new)
            finally:
                os.chdir(cwd)


if __name__ == "__main__":
    unittest.main()
