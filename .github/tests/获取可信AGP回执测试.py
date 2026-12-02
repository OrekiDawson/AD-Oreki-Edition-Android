import copy
import importlib.util
import unittest
import urllib.request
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
    def json(self, path):
        if path.endswith("/branches/main"): return copy.deepcopy(self.branch)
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


def verify(api):
    return fetch.verify_from_api(api, "owner/android", 12, 7, fixtures.WORKFLOW, fixtures.WEB)


class APIContract(unittest.TestCase):
    def test_valid_fixture_round_trip(self):
        self.assertEqual(verify(FakeAPI())["source_sha"], fixtures.SOURCE)
    def test_changed_pr_head_after_read_rejected(self):
        api = FakeAPI(); api.after_head = "e" * 40
        with self.assertRaises(ValueError): verify(api)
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


if __name__ == "__main__":
    unittest.main()
