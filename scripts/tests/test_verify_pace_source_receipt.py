import copy
import json
import unittest

from scripts.verify_pace_source_receipt import verify_receipt

SOURCE = "53e22137b966d7cbfdc8eec576f738394d817f37"
BRANCH = "r133/android-pace-candidate"
REPOSITORY = "OrekiDawson/AD-Oreki-Edition-Android"
JOB_NAME = "Source checks (no proprietary APK baseline)"


def fixtures():
    run = {
        "id": 46281313945,
        "workflow_id": 415873832,
        "path": ".github/workflows/ci.yml",
        "event": "workflow_dispatch",
        "status": "completed",
        "conclusion": "failure",
        "run_attempt": 1,
        "head_sha": SOURCE,
        "head_branch": BRANCH,
        "repository": {"full_name": REPOSITORY},
        "head_repository": {"full_name": REPOSITORY},
    }
    jobs = {
        "total_count": 4,
        "jobs": [
            {
                "id": 10,
                "run_id": run["id"],
                "run_attempt": 1,
                "head_sha": SOURCE,
                "head_branch": BRANCH,
                "workflow_name": "Android 源码持续集成",
                "name": JOB_NAME,
                "status": "completed",
                "conclusion": "success",
            },
            {
                "id": 11,
                "run_id": run["id"],
                "run_attempt": 1,
                "head_sha": SOURCE,
                "head_branch": BRANCH,
                "workflow_name": "Android 源码持续集成",
                "name": "AGP 专有输入构建（缺输入时明确 NOT RUN）",
                "status": "completed",
                "conclusion": "failure",
            },
            {
                "id": 12,
                "run_id": run["id"],
                "run_attempt": 1,
                "head_sha": SOURCE,
                "head_branch": BRANCH,
                "workflow_name": "Android 源码持续集成",
                "name": "源码规范与回归检查",
                "status": "completed",
                "conclusion": "success",
            },
            {
                "id": 13,
                "run_id": run["id"],
                "run_attempt": 1,
                "head_sha": SOURCE,
                "head_branch": BRANCH,
                "workflow_name": "Android 源码持续集成",
                "name": "判定纯 AGENTS.md 变更",
                "status": "completed",
                "conclusion": "success",
            },
        ],
    }
    return run, jobs


def verify(run, jobs):
    return verify_receipt(
        run,
        jobs,
        repository=REPOSITORY,
        workflow_id=415873832,
        workflow_path=".github/workflows/ci.yml",
        run_id=46281313945,
        run_attempt=1,
        run_conclusion="failure",
        source_sha=SOURCE,
        branch=BRANCH,
        job_name=JOB_NAME,
    )


class PaceSourceReceiptTests(unittest.TestCase):
    def test_exact_receipt_passes_without_claiming_apk_execution(self):
        run, jobs = fixtures()
        result = verify(run, jobs)
        self.assertEqual(result["status"], "PASS")
        self.assertEqual(result["source_checks_receipt"]["job_id"], 10)
        self.assertEqual(result["source_checks_receipt"]["job_conclusion"], "success")
        self.assertEqual(result["source_checks_receipt"]["run_conclusion"], "failure")
        self.assertEqual(result["execution"]["apk_build"]["status"], "BLOCKED")
        self.assertIsNone(result["execution"]["apk_sha256"])
        self.assertEqual(result["execution"]["short_smoke"]["status"], "NOT RUN")
        self.assertEqual(result["execution"]["directed_stage"]["status"], "NOT RUN")
        self.assertFalse(result["execution"]["distribution_eligible"])

    def test_rejects_wrong_repository_workflow_and_attempt(self):
        run, jobs = fixtures()
        run["repository"]["full_name"] = "attacker/fork"
        run["workflow_id"] = 1
        run["run_attempt"] = 2
        result = verify(run, jobs)
        self.assertEqual(result["status"], "FAIL")
        joined = "\n".join(result["errors"])
        self.assertIn("run.repository.full_name", joined)
        self.assertIn("run.workflow_id", joined)
        self.assertIn("run.run_attempt", joined)

    def test_rejects_wrong_source_branch_path_and_conclusion(self):
        run, jobs = fixtures()
        run["head_sha"] = "697435f2baaf8dc9507d0e17f6ca8e82e5b206f8"
        run["head_branch"] = "main"
        run["path"] = ".github/workflows/other.yml"
        run["conclusion"] = "success"
        result = verify(run, jobs)
        self.assertEqual(result["status"], "FAIL")
        joined = "\n".join(result["errors"])
        for label in ("run.head_sha", "run.head_branch", "run.path", "run.conclusion"):
            self.assertIn(label, joined)

    def test_rejects_duplicate_or_failed_source_job(self):
        run, jobs = fixtures()
        jobs["jobs"].append(copy.deepcopy(jobs["jobs"][0]))
        jobs["total_count"] = len(jobs["jobs"])
        result = verify(run, jobs)
        self.assertEqual(result["status"], "FAIL")
        self.assertIn("expected exactly one", "\n".join(result["errors"]))

        run, jobs = fixtures()
        jobs["jobs"][0]["conclusion"] = "failure"
        result = verify(run, jobs)
        self.assertEqual(result["status"], "FAIL")
        self.assertIn("source checks job.conclusion", "\n".join(result["errors"]))

    def test_rejects_any_job_bound_to_another_run_or_sha(self):
        run, jobs = fixtures()
        jobs["jobs"][1]["run_id"] = 1
        jobs["jobs"][2]["head_sha"] = "0" * 40
        result = verify(run, jobs)
        self.assertEqual(result["status"], "FAIL")
        joined = "\n".join(result["errors"])
        self.assertIn("jobs.jobs[1].run_id", joined)
        self.assertIn("jobs.jobs[2].head_sha", joined)

    def test_rejects_truncated_job_list(self):
        run, jobs = fixtures()
        jobs["total_count"] = 5
        result = verify(run, jobs)
        self.assertEqual(result["status"], "FAIL")
        self.assertIn("jobs.total_count", "\n".join(result["errors"]))

    def test_result_contains_no_credential_names(self):
        run, jobs = fixtures()
        result = verify(run, jobs)
        keys = set()
        def collect_keys(value):
            if isinstance(value, dict):
                for key, child in value.items():
                    keys.add(key.lower())
                    collect_keys(child)
            elif isinstance(value, list):
                for child in value:
                    collect_keys(child)
        collect_keys(result)
        for forbidden in ("token", "secret", "password", "authorization"):
            self.assertNotIn(forbidden, keys)


if __name__ == "__main__":
    unittest.main()
