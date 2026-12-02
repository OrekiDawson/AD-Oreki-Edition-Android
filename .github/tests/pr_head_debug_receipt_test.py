import hashlib
import importlib.util
from pathlib import Path
import tempfile
import unittest

spec = importlib.util.spec_from_file_location(
    "receipt", Path(__file__).resolve().parents[1] / "scripts/pr_head_debug_receipt.py")
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class ReceiptTest(unittest.TestCase):
    def test_receipt_is_scoped_and_rejects_inconsistent_identity(self):
        with tempfile.TemporaryDirectory() as directory:
            apk = Path(directory) / "fixture.apk"
            apk.write_bytes(b"synthetic, not a build")
            source, web = "a" * 40, "b" * 40
            identity = {"base_source_sha": source, "web_sha": web, "run_id": "7",
                        "debug_apk_sha256": hashlib.sha256(apk.read_bytes()).hexdigest(),
                        "experiment": "pr-head-debug-no-overlay", "overlay_sha256": None,
                        "release_eligible": False, "private_extra": "must not appear"}
            result = module.receipt(identity, apk, 7, source, web)
            self.assertEqual(set(result), {"schema", "subject", "source_sha", "web_sha",
                                          "run_id", "apk_sha256", "release_eligible"})
            self.assertEqual(result["subject"], "debug AGP only")
            for key, value in (("base_source_sha", "c" * 40), ("web_sha", "c" * 40),
                               ("run_id", "8"), ("overlay_sha256", "c" * 64),
                               ("experiment", "m01-original-baseline-overlay"),
                               ("release_eligible", True)):
                with self.subTest(key=key), self.assertRaises(ValueError):
                    module.receipt(dict(identity, **{key: value}), apk, 7, source, web)
            missing_overlay = dict(identity)
            del missing_overlay["overlay_sha256"]
            with self.assertRaises(ValueError):
                module.receipt(missing_overlay, apk, 7, source, web)
            apk.write_bytes(b"changed")
            with self.assertRaises(ValueError):
                module.receipt(identity, apk, 7, source, web)


if __name__ == "__main__":
    unittest.main()
