import importlib.util
import json
import tempfile
import unittest
from types import SimpleNamespace
from pathlib import Path
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("observer", Path(__file__).parents[1] / "cloud_long_run_observer.py")
observer = importlib.util.module_from_spec(spec)
spec.loader.exec_module(observer)


class ObserverTest(unittest.TestCase):
    def sample(self):
        return {"device_ms": 12000, "am_log10": 3.0, "ip_log10": None,
                "ep_log10": None, "infinities_log10": None, "realities_log10": None,
                "big_eternities": 0, "scheduler_enabled": True, "scheduler_interval_seconds": 10}

    def test_strict_whitelist_and_missing_data(self):
        sample = self.sample()
        self.assertEqual(observer.parse_sample(json.dumps(sample)), sample)
        sample["player_save"] = "private"
        with self.assertRaises(ValueError):
            observer.parse_sample(json.dumps(sample))
        del sample["player_save"]
        del sample["am_log10"]
        with self.assertRaises(ValueError):
            observer.parse_sample(json.dumps(sample))

    def test_reject_nonfinite_and_invalid_types(self):
        for key, value in (("am_log10", float("nan")), ("device_ms", True),
                           ("scheduler_interval_seconds", 0), ("scheduler_enabled", 1)):
            sample = self.sample()
            sample[key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                observer.parse_sample(json.dumps(sample))

    @patch.object(observer.subprocess, "run")
    def test_issue_update_requires_marked_bot_comment(self, command):
        command.return_value.stdout = json.dumps({"user": {"login": "person"}, "body": "<!-- android-cloud-observation -->"})
        with self.assertRaises(ValueError):
            observer.verify_comment("owner/repo", 1)
        command.return_value.stdout = json.dumps({"user": {"login": "github-actions[bot]"}, "body": "<!-- android-cloud-observation -->\nstatus"})
        observer.verify_comment("owner/repo", 1)

    def test_cadence_and_checkpoint_without_save(self):
        clock = [0.0]
        base = self.sample()

        class Messages:
            def get(self, timeout):
                clock[0] += 10
                return json.dumps(dict(base, device_ms=int(clock[0] * 1000)))

        class Process:
            stdout = []
            def poll(self): return None
            def terminate(self): pass
            def wait(self, timeout=None): return 0

        class Future:
            def done(self): return True
            def result(self): return None

        class Executor:
            def __init__(self, **kwargs): pass
            def submit(self, fn, *args):
                fn(*args)
                return Future()
            def shutdown(self, wait): pass

        calls = []
        uploads = []
        def fake_adb(device, *args):
            if args[:2] == ("shell", "pidof"): return "123"
            if args[:3] == ("shell", "cat", "/proc/uptime"): return "0.0 0.0"
            if args[:3] == ("shell", "getprop", "ro.build.version.sdk"): return "37"
            return ""

        with tempfile.TemporaryDirectory() as tmp, \
             patch.dict(observer.os.environ, {"GH_TOKEN": "test", "GITHUB_ACTIONS": "true", "RUNNER_ENVIRONMENT": "github-hosted", "ANDROID_OBSERVER_ARTIFACT_MODULE": "/tmp/artifact"}), \
             patch.object(observer, "verify_comment"), \
             patch.object(observer, "adb", side_effect=fake_adb), \
             patch.object(observer.subprocess, "Popen", return_value=Process()), \
             patch.object(observer.queue, "Queue", return_value=Messages()), \
             patch.object(observer.threading.Thread, "start"), \
             patch.object(observer.concurrent.futures, "ThreadPoolExecutor", Executor), \
             patch.object(observer.time, "monotonic", side_effect=lambda: clock[0]), \
             patch.object(observer, "upload_checkpoint", side_effect=lambda path, seconds: uploads.append((path.name, seconds))), \
             patch.object(observer, "update_issue", side_effect=lambda repo, comment, status: calls.append(status)):
            observer.run(SimpleNamespace(device="emulator-5554", repo="owner/repo", comment=1, seconds=310, output=tmp))
            out = Path(tmp)
            samples = [json.loads(line) for line in (out / "samples.jsonl").read_text().splitlines()]
            checkpoint = json.loads((out / "checkpoint-00300.json").read_text())
            self.assertEqual(len(samples), 31)
            self.assertEqual(checkpoint["wall_seconds"], 300)
            self.assertEqual(uploads, [("checkpoint-00300.json", 300)])
            self.assertEqual([entry["wall_seconds"] for entry in calls], [60, 120, 180, 240, 300, 310])
            self.assertEqual(calls[-1]["state"], "COMPLETED_OBSERVATION")
            self.assertEqual(set(checkpoint["sample"]), observer.FIELDS)


if __name__ == "__main__":
    unittest.main()
