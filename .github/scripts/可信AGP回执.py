"""Fail-closed verification of a trusted same-repository AGP receipt.

The caller must obtain policy from a trusted, reviewed workflow and fetch run,
jobs, artifact metadata and archive bytes from GitHub's authenticated API.
This module never fetches credentials, APKs, input bundles or saves.
"""
import hashlib
import io
import json
import re
import zipfile

HEX = re.compile(r"^[0-9a-f]{40}$")
DIGEST = re.compile(r"^[0-9a-f]{64}$")
REQUIRED_STEPS = (
    "Revalidate approved PR and Web identities",
    "Check source identity",
    "Verify pinned Web checkout",
    "Download and authenticate pinned private build resources",
    "Build Debug candidate and record identity",
    "Emit scoped PR-head AGP receipt",
)
OVERLAY_STEP = "Apply identified m01 baseline overlay for AGP experiment"

def verify(policy, run, jobs, artifact, archive, current_head):
    def require(condition):
        if not condition:
            raise ValueError("AGP evidence unavailable or identity mismatch")
    source = policy.get("source_sha")
    web = policy.get("web_sha")
    workflow_sha = policy.get("workflow_sha")
    repo = policy.get("repository")
    workflow_path = policy.get("workflow_path")
    require(all(isinstance(x, str) and HEX.fullmatch(x) for x in
                (source, web, workflow_sha, current_head)))
    require(source == current_head)
    require(isinstance(repo, str) and bool(repo) and
            isinstance(workflow_path, str) and workflow_path.startswith(".github/workflows/"))
    require(run.get("repository", {}).get("full_name") == repo and
            run.get("head_repository", {}).get("full_name") == repo and
            run.get("path") == workflow_path and run.get("head_sha") == workflow_sha and
            run.get("event") == "workflow_dispatch" and run.get("head_branch") == "main" and
            run.get("run_attempt") == 1 and run.get("status") == "completed" and
            run.get("conclusion") == "success" and isinstance(run.get("id"), int))
    matches = [j for j in jobs if j.get("name") == "build-and-avd" and j.get("conclusion") == "success"]
    require(len(matches) == 1)
    require(matches[0].get("run_id") == run["id"] and
            matches[0].get("run_attempt") == run["run_attempt"] and
            matches[0].get("status") == "completed")
    steps = matches[0].get("steps", [])
    for name in REQUIRED_STEPS:
        require(sum(s.get("name") == name and s.get("conclusion") == "success"
                    for s in steps) == 1)
    require(sum(s.get("name") == OVERLAY_STEP and s.get("conclusion") == "skipped"
                for s in steps) == 1)
    require(artifact.get("name") == "sanitized-agp-receipt" and
            artifact.get("expired") is False and
            artifact.get("workflow_run", {}).get("id") == run["id"] and
            isinstance(artifact.get("id"), int))
    require(isinstance(archive, bytes) and len(archive) <= 65536)
    require(artifact.get("digest") == "sha256:" + hashlib.sha256(archive).hexdigest())
    try:
        with zipfile.ZipFile(io.BytesIO(archive)) as z:
            entries = z.infolist()
            require(len(entries) == 1 and entries[0].filename == "agp-receipt.json" and
                    entries[0].file_size <= 16384 and not entries[0].is_dir())
            receipt = json.loads(z.read(entries[0]))
    except (zipfile.BadZipFile, json.JSONDecodeError, UnicodeDecodeError, KeyError):
        raise ValueError("AGP evidence unavailable or identity mismatch") from None
    require(isinstance(receipt, dict))
    require(receipt.get("schema") == 1 and receipt.get("subject") == "debug AGP only" and
            receipt.get("source_sha") == source and receipt.get("web_sha") == web and
            receipt.get("run_id") == run["id"] and receipt.get("release_eligible") is False and
            isinstance(receipt.get("apk_sha256"), str) and DIGEST.fullmatch(receipt["apk_sha256"]))
    return {"source_sha": source, "web_sha": web, "run_id": run["id"],
            "scope": "debug AGP only"}
