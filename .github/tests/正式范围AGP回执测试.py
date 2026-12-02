import hashlib
import importlib.util
import io
import json
import tempfile
import unittest
import zipfile
from pathlib import Path

root = Path(__file__).resolve().parents[1]
def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module

producer = load("producer", root / "scripts/正式范围AGP回执.py")
contract = load("contract", root / "scripts/可信AGP回执.py")
fixtures = load("fixtures", root / "tests/可信AGP回执测试.py")


class ReceiptProduction(unittest.TestCase):
    def test_no_overlay_receipt_roundtrip_and_rejection(self):
        with tempfile.TemporaryDirectory(dir=Path(__file__).parent) as directory:
            apk = Path(directory) / "synthetic.apk"
            apk.write_bytes(b"synthetic fixture, not a build")
            identity = {"base_source_sha": fixtures.SOURCE, "web_sha": fixtures.WEB,
                        "run_id": "7", "debug_apk_sha256": hashlib.sha256(apk.read_bytes()).hexdigest(),
                        "experiment": "pr-head-debug-no-overlay", "overlay_sha256": None,
                        "release_eligible": False, "extra_private_data": "omit"}
            result = producer.receipt(identity, apk, 7, fixtures.SOURCE, fixtures.WEB)
            self.assertNotIn("extra_private_data", result)
            args = fixtures.fixture()
            archive = io.BytesIO()
            with zipfile.ZipFile(archive, "w") as bundle:
                bundle.writestr("agp-receipt.json", json.dumps(result))
            args[4] = archive.getvalue()
            args[3]["digest"] = "sha256:" + hashlib.sha256(args[4]).hexdigest()
            self.assertEqual(contract.verify(*args)["source_sha"], fixtures.SOURCE)
            for key, value in (("base_source_sha", "e" * 40), ("web_sha", "e" * 40),
                               ("run_id", "8"), ("overlay_sha256", "f" * 64),
                               ("experiment", "m01-original-baseline-overlay"),
                               ("release_eligible", True)):
                with self.subTest(key=key), self.assertRaises(ValueError):
                    producer.receipt(dict(identity, **{key: value}), apk, 7, fixtures.SOURCE, fixtures.WEB)
            apk.write_bytes(b"changed")
            with self.assertRaises(ValueError):
                producer.receipt(identity, apk, 7, fixtures.SOURCE, fixtures.WEB)


if __name__ == "__main__":
    unittest.main()
