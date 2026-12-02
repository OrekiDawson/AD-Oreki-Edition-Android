import importlib.util
from pathlib import Path

path = Path(__file__).resolve().parents[1] / "scripts" / "可信AGP回执.py"
spec = importlib.util.spec_from_file_location("trusted_agp_receipt", path)
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)
verify = module.verify
REQUIRED_STEPS = module.REQUIRED_STEPS

import copy
import hashlib
import io
import json
import unittest
import zipfile

SOURCE = "a" * 40
WEB = "b" * 40
WORKFLOW = "c" * 40

def fixture():
    policy = {"source_sha": SOURCE, "web_sha": WEB, "workflow_sha": WORKFLOW,
              "repository": "owner/android", "workflow_path": ".github/workflows/agp-evidence.yml"}
    run = {"repository": {"full_name": "owner/android"}, "head_repository": {"full_name": "owner/android"},
           "path": policy["workflow_path"], "head_sha": WORKFLOW, "event": "workflow_dispatch",
           "head_branch": "main", "run_attempt": 1, "status": "completed", "conclusion": "success", "id": 7}
    jobs = [{"name": "build-and-avd", "conclusion": "success", "status": "completed",
             "run_id": 7, "run_attempt": 1,
             "steps": [{"name": name, "conclusion": "success"} for name in REQUIRED_STEPS]
                      + [{"name": module.OVERLAY_STEP, "conclusion": "skipped"}]}]
    receipt = {"schema": 1, "subject": "debug AGP only", "source_sha": SOURCE, "web_sha": WEB,
               "run_id": 7, "release_eligible": False, "apk_sha256": "d" * 64}
    b = io.BytesIO()
    with zipfile.ZipFile(b, "w") as z: z.writestr("agp-receipt.json", json.dumps(receipt))
    archive = b.getvalue()
    artifact = {"id": 9, "name": "sanitized-agp-receipt", "expired": False,
                "workflow_run": {"id": 7}, "digest": "sha256:" + hashlib.sha256(archive).hexdigest()}
    return [policy, run, jobs, artifact, archive, SOURCE]

class Contract(unittest.TestCase):
    def test_valid(self):
        self.assertEqual(verify(*fixture())["source_sha"], SOURCE)
    def test_changed_head_or_unpinned_workflow_fails(self):
        a = fixture(); a[-1] = "e" * 40
        with self.assertRaises(ValueError): verify(*a)
        a = fixture(); a[1]["head_sha"] = "e" * 40
        with self.assertRaises(ValueError): verify(*a)
    def test_wrong_repo_run_job_and_step_fail(self):
        mutations = [
            lambda a: a[1]["repository"].update(full_name="attacker/repo"),
            lambda a: a[1].update(run_attempt=2),
            lambda a: a[1].update(conclusion="failure"),
            lambda a: a[2][0].update(run_id=8),
            lambda a: a[2][0].update(run_attempt=2),
            lambda a: a[2][0].update(status="in_progress"),
            lambda a: a[2][0]["steps"][2].update(conclusion="skipped"),
            lambda a: a[2][0]["steps"][-1].update(conclusion="success"),
            lambda a: a[3]["workflow_run"].update(id=8),
            lambda a: a[3].update(expired=True),
        ]
        for mutate in mutations:
            with self.subTest(mutate=mutate):
                a = fixture(); mutate(a)
                with self.assertRaises(ValueError): verify(*a)
    def test_archive_tampering_fails(self):
        a = fixture(); a[4] += b"tampered"
        with self.assertRaises(ValueError): verify(*a)
    def test_receipt_from_wrong_source_fails_even_with_valid_digest(self):
        a = fixture()
        b = io.BytesIO()
        with zipfile.ZipFile(b, "w") as z:
            z.writestr("agp-receipt.json", json.dumps({"schema": 1, "subject": "debug AGP only",
                "source_sha": "e"*40, "web_sha": WEB, "run_id": 7,
                "release_eligible": False, "apk_sha256": "d"*64}))
        a[4] = b.getvalue(); a[3]["digest"] = "sha256:" + hashlib.sha256(a[4]).hexdigest()
        with self.assertRaises(ValueError): verify(*a)
    def test_extra_archive_content_fails(self):
        a=fixture(); b=io.BytesIO()
        with zipfile.ZipFile(b, "w") as z:
            z.writestr("agp-receipt.json", "{}"); z.writestr("private", "x")
        a[4]=b.getvalue(); a[3]["digest"]="sha256:"+hashlib.sha256(a[4]).hexdigest()
        with self.assertRaises(ValueError): verify(*a)

if __name__ == "__main__":
    unittest.main()
