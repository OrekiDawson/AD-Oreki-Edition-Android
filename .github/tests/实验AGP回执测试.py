import hashlib
import importlib.util
import io
import json
import tempfile
import unittest
import zipfile
from pathlib import Path

root = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location("experiment_receipt", root / "scripts/实验AGP回执.py")
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)
spec = importlib.util.spec_from_file_location("trusted_receipt", root / "scripts/可信AGP回执.py")
trusted = importlib.util.module_from_spec(spec)
spec.loader.exec_module(trusted)
spec = importlib.util.spec_from_file_location("contract_fixtures", root / "tests/可信AGP回执测试.py")
fixtures = importlib.util.module_from_spec(spec)
spec.loader.exec_module(fixtures)


class ExperimentReceipt(unittest.TestCase):
    def test_real_apk_digest_and_identity_fail_closed(self):
        with tempfile.TemporaryDirectory(dir=Path(__file__).parent) as directory:
            apk = Path(directory) / "test.apk"
            apk.write_bytes(b"synthetic test APK, not a build")
            identity = {"base_source_sha": "a" * 40, "web_sha": "b" * 40,
                        "run_id": "7", "debug_apk_sha256": hashlib.sha256(apk.read_bytes()).hexdigest(),
                        "experiment": "m01-original-baseline-overlay", "overlay_sha256": module.OVERLAY,
                        "release_eligible": False, "private_unused": "not copied"}
            result = module.receipt(identity, apk, 7)
            self.assertEqual(result["subject"], "debug AGP experiment with overlay")
            self.assertNotIn("private_unused", result)
            arguments = fixtures.fixture()
            archive = io.BytesIO()
            with zipfile.ZipFile(archive, "w") as bundle:
                bundle.writestr("agp-receipt.json", json.dumps(result))
            arguments[4] = archive.getvalue()
            arguments[3]["digest"] = "sha256:" + hashlib.sha256(arguments[4]).hexdigest()
            with self.assertRaises(ValueError):
                trusted.verify(*arguments)
            for key, wrong in (("run_id", "8"), ("overlay_sha256", "0" * 64),
                               ("release_eligible", True), ("experiment", "other")):
                changed = dict(identity, **{key: wrong})
                with self.subTest(key=key), self.assertRaises(ValueError):
                    module.receipt(changed, apk, 7)
            apk.write_bytes(b"modified")
            with self.assertRaises(ValueError):
                module.receipt(identity, apk, 7)


if __name__ == "__main__":
    unittest.main()
