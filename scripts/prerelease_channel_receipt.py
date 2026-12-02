"""Record actual hosted pre-release results; no channel writes or credentials."""
import argparse
import json
import re
from pathlib import Path
from prerelease_pair_guard import release_tag

def build_receipt(*, run_id, candidate_id, verification_id, apk_sha256,
                  acceptance_commit, bind_outcome, github_outcome, notes_only, metadata, pair_outcome=""):
    if not all(isinstance(n, int) and not isinstance(n, bool) and n > 0
               for n in (run_id, candidate_id, verification_id)) or candidate_id == verification_id:
        raise ValueError("invalid run identifiers")
    if not re.fullmatch(r"[0-9a-f]{64}", apk_sha256):
        raise ValueError("invalid APK SHA-256")
    if not re.fullmatch(r"[0-9a-f]{40}", acceptance_commit):
        raise ValueError("invalid acceptance commit")
    if bind_outcome not in ("success", "failure", "cancelled", "skipped", ""):
        raise ValueError("invalid bind outcome")
    if github_outcome not in ("success", "failure", "cancelled", "skipped", ""):
        raise ValueError("invalid GitHub outcome")
    if pair_outcome not in ("success", "failure", "cancelled", "skipped", ""):
        raise ValueError("invalid pair outcome")
    source = None
    tag = None
    if bind_outcome == "success":
        if not isinstance(metadata, dict) or metadata.get("sha256") != apk_sha256:
            raise ValueError("bound candidate metadata mismatch")
        source = metadata.get("source_sha")
        version = metadata.get("versionName")
        if not isinstance(source, str) or not re.fullmatch(r"[0-9a-f]{40}", source):
            raise ValueError("invalid bound source SHA")
        if not isinstance(version, str) or not re.fullmatch(r"[0-9]+(?:[.][0-9]+){2}", version):
            raise ValueError("invalid bound version")
        if metadata.get("candidate_run_id") != candidate_id:
            raise ValueError("candidate run mismatch")
        tag = release_tag(version, apk_sha256, True)
    if notes_only:
        github_status = "NOT RUN"
    elif bind_outcome != "success" or pair_outcome != "success":
        github_status = "BLOCKED"
    elif github_outcome == "success":
        github_status = "PASS"
    elif github_outcome == "failure":
        github_status = "FAIL"
    elif github_outcome == "cancelled":
        github_status = "BLOCKED"
    else:
        github_status = "NOT RUN"
    channels = {"github": {"status": github_status, "tag": tag if github_status == "PASS" else None},
                "onedrive": {"status": "NOT RUN"}, "gdrive": {"status": "NOT RUN"},
                "local": {"status": "NOT RUN"}}
    return {"schema_version": 1, "mode": "notes-only" if notes_only else "pre-release",
            "run_id": run_id, "candidate_run_id": candidate_id,
            "verification_run_id": verification_id, "acceptance_commit": acceptance_commit,
            "source_sha": source, "apk_sha256": apk_sha256, "channels": channels,
            "four_channel_complete": False}

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--run-id", type=int, required=True)
    parser.add_argument("--candidate-id", type=int, required=True)
    parser.add_argument("--verification-id", type=int, required=True)
    parser.add_argument("--apk-sha256", required=True)
    parser.add_argument("--acceptance-commit", required=True)
    parser.add_argument("--bind-outcome", default="")
    parser.add_argument("--github-outcome", default="")
    parser.add_argument("--pair-outcome", default="")
    parser.add_argument("--notes-only", choices=("true", "false"), required=True)
    parser.add_argument("--metadata", required=True)
    parser.add_argument("--output", required=True)
    args = parser.parse_args()
    metadata = None
    if args.bind_outcome == "success":
        metadata = json.loads(Path(args.metadata).read_text(encoding="utf-8"))
    receipt = build_receipt(run_id=args.run_id, candidate_id=args.candidate_id,
        verification_id=args.verification_id, apk_sha256=args.apk_sha256,
        acceptance_commit=args.acceptance_commit, bind_outcome=args.bind_outcome,
        github_outcome=args.github_outcome, notes_only=args.notes_only == "true",
        metadata=metadata, pair_outcome=args.pair_outcome)
    Path(args.output).write_text(json.dumps(receipt, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print("four-channel pre-release receipt: partial; no cloud transfer attempted")

if __name__ == "__main__":
    main()
