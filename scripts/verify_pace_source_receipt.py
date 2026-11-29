#!/usr/bin/env python3
"""Validate the exact source CI receipt used by the R133 pace candidate.

The source Run can be red while its public-source check passes, because the
proprietary full-game job is intentionally NOT RUN on a hosted public runner.
This verifier therefore requires the immutable Run/job identity and the named
Source checks job, without treating the overall Run conclusion as gameplay or
APK evidence.
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path
from typing import Any


class ReceiptError(ValueError):
    """Raised when a receipt is not an object of the required shape."""


def load_object(path: Path, label: str) -> dict[str, Any]:
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
    except OSError as exc:
        raise ReceiptError(f"{label}: cannot read {path}: {exc}") from exc
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise ReceiptError(f"{label}: invalid UTF-8 JSON: {exc}") from exc
    if not isinstance(value, dict):
        raise ReceiptError(f"{label}: top-level value must be an object")
    return value


def nested(value: dict[str, Any], *keys: str) -> Any:
    current: Any = value
    for key in keys:
        if not isinstance(current, dict):
            return None
        current = current.get(key)
    return current


def expect(errors: list[str], label: str, actual: Any, expected: Any) -> None:
    if actual != expected:
        errors.append(f"{label}: expected {expected!r}, got {actual!r}")


def verify_receipt(
    run: dict[str, Any],
    jobs: dict[str, Any],
    *,
    repository: str,
    workflow_id: int,
    workflow_path: str,
    run_id: int,
    run_attempt: int,
    run_conclusion: str,
    source_sha: str,
    branch: str,
    job_name: str,
) -> dict[str, Any]:
    errors: list[str] = []

    expect(errors, "run.id", run.get("id"), run_id)
    expect(errors, "run.repository.full_name", nested(run, "repository", "full_name"), repository)
    expect(errors, "run.head_repository.full_name", nested(run, "head_repository", "full_name"), repository)
    expect(errors, "run.workflow_id", run.get("workflow_id"), workflow_id)
    expect(errors, "run.path", run.get("path"), workflow_path)
    expect(errors, "run.event", run.get("event"), "workflow_dispatch")
    expect(errors, "run.status", run.get("status"), "completed")
    expect(errors, "run.conclusion", run.get("conclusion"), run_conclusion)
    expect(errors, "run.run_attempt", run.get("run_attempt"), run_attempt)
    expect(errors, "run.head_sha", run.get("head_sha"), source_sha)
    expect(errors, "run.head_branch", run.get("head_branch"), branch)

    entries = jobs.get("jobs")
    total_count = jobs.get("total_count")
    if not isinstance(entries, list):
        errors.append("jobs.jobs: expected a list")
        entries = []
    if not isinstance(total_count, int) or isinstance(total_count, bool):
        errors.append(f"jobs.total_count: expected an integer, got {total_count!r}")
    else:
        expect(errors, "jobs.total_count", total_count, len(entries))

    matching: list[dict[str, Any]] = []
    for index, job in enumerate(entries):
        if not isinstance(job, dict):
            errors.append(f"jobs.jobs[{index}]: expected an object")
            continue
        for label, actual, expected in (
            ("run_id", job.get("run_id"), run_id),
            ("run_attempt", job.get("run_attempt"), run_attempt),
            ("head_sha", job.get("head_sha"), source_sha),
            ("head_branch", job.get("head_branch"), branch),
        ):
            expect(errors, f"jobs.jobs[{index}].{label}", actual, expected)
        if job.get("name") == job_name:
            matching.append(job)

    if len(matching) != 1:
        errors.append(f"source checks job: expected exactly one {job_name!r}, got {len(matching)}")
        source_job: dict[str, Any] | None = None
    else:
        source_job = matching[0]
        expect(errors, "source checks job.status", source_job.get("status"), "completed")
        expect(errors, "source checks job.conclusion", source_job.get("conclusion"), "success")
        expect(errors, "source checks job.workflow_name", source_job.get("workflow_name"), "Android 源码持续集成")

    result = {
        "schema": 1,
        "status": "PASS" if not errors else "FAIL",
        "source_checks_receipt": {
            "repository": repository,
            "workflow_id": workflow_id,
            "workflow_path": workflow_path,
            "run_id": run_id,
            "run_attempt": run_attempt,
            "run_conclusion": run_conclusion,
            "source_sha": source_sha,
            "branch": branch,
            "job_name": job_name,
            "job_id": source_job.get("id") if source_job else None,
            "job_conclusion": source_job.get("conclusion") if source_job else None,
        },
        "execution": {
            "apk_build": {
                "status": "BLOCKED",
                "reason": "requires an isolated protected runner with authorized proprietary inputs",
            },
            "apk_sha256": None,
            "short_smoke": {"status": "NOT RUN", "events": []},
            "directed_stage": {"status": "NOT RUN", "events": []},
            "distribution_eligible": False,
        },
        "errors": errors,
    }
    return result


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser()
    parser.add_argument("--run-json", required=True, type=Path)
    parser.add_argument("--jobs-json", required=True, type=Path)
    parser.add_argument("--result-file", required=True, type=Path)
    parser.add_argument("--repository", required=True)
    parser.add_argument("--workflow-id", required=True, type=int)
    parser.add_argument("--workflow-path", required=True)
    parser.add_argument("--run-id", required=True, type=int)
    parser.add_argument("--run-attempt", required=True, type=int)
    parser.add_argument("--run-conclusion", required=True, choices=("success", "failure"))
    parser.add_argument("--source-sha", required=True)
    parser.add_argument("--branch", required=True)
    parser.add_argument("--job-name", required=True)
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    try:
        run = load_object(args.run_json, "source Run")
        jobs = load_object(args.jobs_json, "source jobs")
    except ReceiptError as exc:
        result = {
            "schema": 1,
            "status": "FAIL",
            "source_checks_receipt": None,
            "execution": {
                "apk_build": {"status": "BLOCKED"},
                "apk_sha256": None,
                "short_smoke": {"status": "NOT RUN", "events": []},
                "directed_stage": {"status": "NOT RUN", "events": []},
                "distribution_eligible": False,
            },
            "errors": [str(exc)],
        }
    else:
        result = verify_receipt(
            run,
            jobs,
            repository=args.repository,
            workflow_id=args.workflow_id,
            workflow_path=args.workflow_path,
            run_id=args.run_id,
            run_attempt=args.run_attempt,
            run_conclusion=args.run_conclusion,
            source_sha=args.source_sha,
            branch=args.branch,
            job_name=args.job_name,
        )
    args.result_file.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0 if result["status"] == "PASS" else 1


if __name__ == "__main__":
    raise SystemExit(main())
