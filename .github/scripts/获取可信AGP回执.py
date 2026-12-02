"""Fetch and verify same-repository AGP evidence from GitHub's API.

Only call from a reviewed main-branch workflow. Success describes a debug build,
not a release or device acceptance.
"""
import importlib.util
import json
import os
import re
import urllib.error
import urllib.request
from pathlib import Path

_spec = importlib.util.spec_from_file_location("trusted_receipt", Path(__file__).with_name("可信AGP回执.py"))
_contract = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(_contract)
WORKFLOW = ".github/workflows/r135-protected-cloud-avd.yml"
REPO = re.compile(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+\Z")
SHA = re.compile(r"[0-9a-f]{40}\Z")


class SafeRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if not newurl.startswith("https://"):
            raise ValueError("insecure artifact redirect")
        new = super().redirect_request(req, fp, code, msg, headers, newurl)
        if new is not None:
            new.remove_header("Authorization")
            new.remove_header("authorization")
        return new


class GitHub:
    def __init__(self, token):
        if not token:
            raise ValueError("missing GitHub token")
        self.token = token
        self.opener = urllib.request.build_opener(SafeRedirect())

    def get(self, path, limit=1024 * 1024):
        request = urllib.request.Request("https://api.github.com/" + path, headers={
            "Authorization": "Bearer " + self.token, "Accept": "application/vnd.github+json",
            "X-GitHub-Api-Version": "2022-11-28", "User-Agent": "scoped-agp-receipt-verifier"})
        with self.opener.open(request, timeout=30) as response:
            data = response.read(limit + 1)
        if len(data) > limit:
            raise ValueError("API response exceeds limit")
        return data

    def json(self, path):
        return json.loads(self.get(path))


def checked_pr(data, repo, number):
    if (data.get("number") != number or data.get("state") != "open" or
            data.get("base", {}).get("ref") != "main" or
            data.get("base", {}).get("repo", {}).get("full_name") != repo or
            data.get("head", {}).get("repo", {}).get("full_name") != repo):
        raise ValueError("PR identity mismatch")
    head = data.get("head", {}).get("sha")
    if not isinstance(head, str) or not SHA.fullmatch(head):
        raise ValueError("invalid PR head")
    return head


def verify_from_api(api, repo, pr_number, run_id, workflow_sha, web_sha):
    if (not isinstance(repo, str) or not REPO.fullmatch(repo) or
            type(pr_number) is not int or pr_number < 1 or
            type(run_id) is not int or run_id < 1 or
            not all(isinstance(s, str) and SHA.fullmatch(s) for s in (workflow_sha, web_sha))):
        raise ValueError("invalid verification policy")
    root = "repos/" + repo
    branch = root + "/branches/main"
    pr = root + "/pulls/" + str(pr_number)
    if api.json(branch).get("commit", {}).get("sha") != workflow_sha:
        raise ValueError("trusted main changed")
    head = checked_pr(api.json(pr), repo, pr_number)
    run = api.json(root + "/actions/runs/" + str(run_id))
    jobs_data = api.json(root + "/actions/runs/" + str(run_id) + "/jobs?per_page=100")
    artifacts = api.json(root + "/actions/runs/" + str(run_id) + "/artifacts?per_page=100")
    jobs = jobs_data.get("jobs")
    items = artifacts.get("artifacts")
    if (not isinstance(jobs, list) or jobs_data.get("total_count") != len(jobs) or
            not isinstance(items, list) or artifacts.get("total_count") != len(items)):
        raise ValueError("incomplete API listing")
    matches = [a for a in items if a.get("name") == "sanitized-agp-receipt"]
    if len(matches) != 1 or type(matches[0].get("id")) is not int or matches[0]["id"] < 1:
        raise ValueError("receipt unavailable or ambiguous")
    artifact_id = matches[0]["id"]
    artifact = api.json(root + "/actions/artifacts/" + str(artifact_id))
    if artifact.get("id") != artifact_id:
        raise ValueError("artifact identity mismatch")
    archive = api.get(root + "/actions/artifacts/" + str(artifact_id) + "/zip", limit=65536)
    policy = {"repository": repo, "workflow_path": WORKFLOW, "workflow_sha": workflow_sha,
              "source_sha": head, "web_sha": web_sha}
    result = _contract.verify(policy, run, jobs, artifact, archive, head)
    if (run.get("id") != run_id or checked_pr(api.json(pr), repo, pr_number) != head or
            api.json(branch).get("commit", {}).get("sha") != workflow_sha):
        raise ValueError("identity changed during verification")
    return result


def main():
    try:
        result = verify_from_api(GitHub(os.environ.get("GH_TOKEN")), os.environ["GITHUB_REPOSITORY"],
                                 int(os.environ["PR_NUMBER"]), int(os.environ["BUILD_RUN_ID"]),
                                 os.environ["GITHUB_SHA"], os.environ["WEB_SHA"])
        print(json.dumps(result, sort_keys=True))
    except (ValueError, TypeError, KeyError, OSError, urllib.error.URLError):
        raise SystemExit("BLOCKED: trusted AGP evidence unavailable or identity mismatch") from None


if __name__ == "__main__":
    main()
