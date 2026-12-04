"""Fetch and verify same-repository AGP evidence from GitHub's API.

Only call from a reviewed main-branch workflow. Success describes a debug build,
not a release or device acceptance.
"""
import importlib.util
import hashlib
import json
import os
import re
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

_spec = importlib.util.spec_from_file_location("trusted_receipt", Path(__file__).with_name("可信AGP回执.py"))
_contract = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(_contract)
_policy_spec = importlib.util.spec_from_file_location("producer_policy", Path(__file__).with_name("可信AGP生产版本.py"))
_producer_policy = importlib.util.module_from_spec(_policy_spec)
_policy_spec.loader.exec_module(_producer_policy)
WORKFLOW = ".github/workflows/r135-protected-cloud-avd.yml"
CHECK_NAME = "Scoped AGP debug receipt (same repository)"
GITHUB_ACTIONS_APP_ID = 15368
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

    def get(self, path, limit=1024 * 1024, timeout=30):
        request = urllib.request.Request("https://api.github.com/" + path, headers={
            "Authorization": "Bearer " + self.token, "Accept": "application/vnd.github+json",
            "X-GitHub-Api-Version": "2022-11-28", "User-Agent": "scoped-agp-receipt-verifier"})
        with self.opener.open(request, timeout=timeout) as response:
            data = response.read(limit + 1)
        if len(data) > limit:
            raise ValueError("API response exceeds limit")
        return data

    def json(self, path, timeout=30):
        return json.loads(self.get(path, timeout=timeout))

    def is_ancestor(self, producer_sha, verifier_sha):
        env = dict(os.environ, GIT_NO_REPLACE_OBJECTS="1")
        result = subprocess.run(["git", "merge-base", "--is-ancestor", producer_sha, verifier_sha],
                                stdout=subprocess.DEVNULL, stderr=subprocess.PIPE,
                                env=env, timeout=30, check=False)
        if result.returncode not in (0, 1):
            raise ValueError("cannot establish producer ancestry")
        return result.returncode == 0

    def receipt_checks(self, repo, head, identity):
        deadline = time.monotonic() + 60
        for attempt in range(3):
            matches = []
            expected_total = None
            for page in range(1, 11):
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise ValueError("check listing deadline exceeded")
                data = self.json("repos/" + repo + "/commits/" + head +
                                 "/check-runs?check_name=" + urllib.parse.quote(CHECK_NAME) +
                                 "&filter=all&per_page=100&page=" + str(page),
                                 timeout=min(30, remaining))
                if time.monotonic() >= deadline:
                    raise ValueError("check listing deadline exceeded")
                checks = data.get("check_runs")
                total = data.get("total_count")
                if not isinstance(checks, list) or type(total) is not int or total < 0:
                    raise ValueError("incomplete check listing")
                if len(checks) != min(100, max(0, total - (page - 1) * 100)):
                    raise ValueError("incomplete check listing")
                if expected_total is None:
                    expected_total = total
                elif total != expected_total:
                    break
                matches.extend(c for c in checks if c.get("external_id") == identity and
                               c.get("name") == CHECK_NAME and
                               c.get("app", {}).get("id") == GITHUB_ACTIONS_APP_ID)
                if page * 100 >= total:
                    if time.monotonic() >= deadline:
                        raise ValueError("check listing deadline exceeded")
                    return matches
            else:
                raise ValueError("check listing exceeds limit")
        raise ValueError("check listing changed during pagination")

    def post_check(self, repo, head, run_id, policy_sha, identity):
        payload = json.dumps({"name": CHECK_NAME, "head_sha": head, "status": "completed",
                              "conclusion": "success", "external_id": identity, "output": {
                                  "title": "Scoped debug AGP receipt verified",
                                  "summary": "Same-repository debug AGP evidence verified for run " + str(run_id) +
                                             "; verifier policy main SHA " + policy_sha +
                                             ". This does not assert release or device acceptance."}}).encode()
        request = urllib.request.Request("https://api.github.com/repos/" + repo + "/check-runs",
            data=payload, method="POST", headers={"Authorization": "Bearer " + self.token,
            "Accept": "application/vnd.github+json", "Content-Type": "application/json",
            "X-GitHub-Api-Version": "2022-11-28", "User-Agent": "scoped-agp-receipt-verifier"})
        # Never redirect a token-bearing write to a different host.
        with urllib.request.build_opener(NoRedirect()).open(request, timeout=30) as response:
            if response.status != 201:
                raise ValueError("check publication failed")


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise ValueError("unexpected check publication redirect")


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


def verify_from_api(api, repo, pr_number, run_id, verifier_sha, web_sha, trusted_producers):
    if (not isinstance(repo, str) or not REPO.fullmatch(repo) or
            type(pr_number) is not int or pr_number < 1 or
            type(run_id) is not int or run_id < 1 or
            not all(isinstance(s, str) and SHA.fullmatch(s) for s in (verifier_sha, web_sha)) or
            not isinstance(trusted_producers, list) or
            not all(isinstance(s, str) and SHA.fullmatch(s) for s in trusted_producers)):
        raise ValueError("invalid verification policy")
    root = "repos/" + repo
    branch = root + "/branches/main"
    pr = root + "/pulls/" + str(pr_number)
    if api.json(branch).get("commit", {}).get("sha") != verifier_sha:
        raise ValueError("trusted main changed")
    head = checked_pr(api.json(pr), repo, pr_number)
    run = api.json(root + "/actions/runs/" + str(run_id))
    producer_sha = run.get("head_sha")
    if producer_sha not in trusted_producers:
        raise ValueError("producer version not approved")
    if not api.is_ancestor(producer_sha, verifier_sha):
        raise ValueError("producer is not an ancestor of trusted main")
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
    policy = {"repository": repo, "workflow_path": WORKFLOW, "workflow_sha": producer_sha,
              "source_sha": head, "web_sha": web_sha}
    result = _contract.verify(policy, run, jobs, artifact, archive, head)
    if (run.get("id") != run_id or checked_pr(api.json(pr), repo, pr_number) != head or
            api.json(branch).get("commit", {}).get("sha") != verifier_sha):
        raise ValueError("identity changed during verification")
    return result


def check_identity(repo, pr_number, head, run_id, verifier_sha):
    data = json.dumps([repo, pr_number, head, run_id, verifier_sha], separators=(",", ":"))
    return "scoped-agp-v1-" + hashlib.sha256(data.encode()).hexdigest()


def verify_and_publish(api, repo, pr_number, run_id, verifier_sha, web_sha, trusted_producers, consume=False):
    result = verify_from_api(api, repo, pr_number, run_id, verifier_sha, web_sha, trusted_producers)
    identity = check_identity(repo, pr_number, result["source_sha"], run_id, verifier_sha)
    checks = api.receipt_checks(repo, result["source_sha"], identity)
    if len(checks) > 1 or any(c.get("head_sha") != result["source_sha"] or
                              c.get("status") != "completed" or c.get("conclusion") != "success"
                              for c in checks):
        raise ValueError("receipt check ambiguous or incomplete")
    if consume and not checks:
        raise ValueError("verified receipt check missing")
    # Publication always targets the verified SHA, never a newly fetched head.
    if checked_pr(api.json("repos/" + repo + "/pulls/" + str(pr_number)), repo, pr_number) != result["source_sha"]:
        raise ValueError("PR head changed before publication")
    if api.json("repos/" + repo + "/branches/main").get("commit", {}).get("sha") != verifier_sha:
        raise ValueError("trusted main changed before publication")
    if not checks:
        api.post_check(repo, result["source_sha"], run_id, verifier_sha, identity)
    return result


def positive_id(value):
    if not isinstance(value, str) or not re.fullmatch(r"[1-9][0-9]{0,19}", value):
        raise ValueError("invalid canonical identifier")
    return int(value)


def main():
    try:
        if os.environ.get("VERIFY_MODE") not in ("publish", "consume"):
            raise ValueError("invalid verification mode")
        result = verify_and_publish(GitHub(os.environ.get("GH_TOKEN")), os.environ["GITHUB_REPOSITORY"],
                                    positive_id(os.environ["PR_NUMBER"]), positive_id(os.environ["BUILD_RUN_ID"]),
                                    os.environ["GITHUB_SHA"], os.environ["WEB_SHA"], _producer_policy.PRODUCER_COMMITS,
                                    consume=os.environ.get("VERIFY_MODE") == "consume")
        print(json.dumps(result, sort_keys=True))
    except (ValueError, TypeError, KeyError, OSError, urllib.error.URLError, subprocess.TimeoutExpired):
        raise SystemExit("BLOCKED: trusted AGP evidence unavailable or identity mismatch") from None


if __name__ == "__main__":
    main()
