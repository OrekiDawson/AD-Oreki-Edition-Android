#!/usr/bin/env python3
"""Observe an already running, isolated debug game. Never read or upload its save."""
import argparse
import concurrent.futures
import datetime
import json
import math
import os
import queue
import re
import subprocess
import sys
import threading
import time
from pathlib import Path

PACKAGE = "net.oreki.antimatterdimensions.debug"
FIELDS = {"device_ms", "am_log10", "ip_log10", "ep_log10", "infinities_log10",
          "realities_log10", "big_eternities", "scheduler_enabled", "scheduler_interval_seconds"}


def parse_sample(line):
    value = json.loads(line, parse_constant=lambda _: (_ for _ in ()).throw(ValueError("nonfinite")))
    if not isinstance(value, dict) or set(value) != FIELDS:
        raise ValueError("unexpected sample fields")
    if type(value["device_ms"]) is not int or value["device_ms"] < 0:
        raise ValueError("invalid device clock")
    if type(value["scheduler_enabled"]) is not bool:
        raise ValueError("invalid scheduler state")
    if type(value["scheduler_interval_seconds"]) is not int or not 1 <= value["scheduler_interval_seconds"] <= 60:
        raise ValueError("invalid scheduler interval")
    for key in FIELDS - {"device_ms", "scheduler_enabled", "scheduler_interval_seconds"}:
        v = value[key]
        if v is not None and (type(v) not in (int, float) or not math.isfinite(v)):
            raise ValueError("invalid numeric field")
    return value


def adb(serial, *args):
    return subprocess.run(["adb", "-s", serial, *args], check=True, capture_output=True,
                          text=True, timeout=15).stdout.strip()


def write_json(path, value):
    temp = path.with_suffix(".tmp")
    temp.write_text(json.dumps(value, ensure_ascii=True, allow_nan=False, indent=2) + "\n")
    temp.replace(path)


def update_issue(repo, comment, status):
    body = "<!-- android-cloud-observation -->\n```json\n" + json.dumps(status, indent=2) + "\n```"
    subprocess.run(["gh", "api", "--method", "PATCH", f"repos/{repo}/issues/comments/{comment}",
                    "--input", "-"], input=json.dumps({"body": body}), text=True,
                   capture_output=True, check=True, timeout=20)


def verify_comment(repo, comment):
    result = subprocess.run(["gh", "api", f"repos/{repo}/issues/comments/{comment}"],
                            capture_output=True, text=True, check=True, timeout=20)
    data = json.loads(result.stdout)
    if data.get("user", {}).get("login") != "github-actions[bot]" or not data.get("body", "").startswith("<!-- android-cloud-observation -->"):
        raise ValueError("comment must be an existing bot-owned Android observation comment")


def upload_checkpoint(path, seconds):
    attempt = os.environ.get("GITHUB_RUN_ATTEMPT", "")
    if not re.fullmatch(r"[0-9]+", attempt):
        raise ValueError("GITHUB_RUN_ATTEMPT required")
    subprocess.run(["node", str(Path(__file__).with_name("cloud_checkpoint_upload.mjs")),
                    str(path), f"android-observation-{attempt}-{seconds:05d}"],
                   check=True, timeout=120)


def run(args):
    if not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", args.repo):
        raise ValueError("invalid repository")
    if args.comment < 1 or args.seconds < 20:
        raise ValueError("invalid comment ID or duration")
    if not os.environ.get("GH_TOKEN"):
        raise ValueError("GH_TOKEN required for Issue updates")
    if os.environ.get("GITHUB_ACTIONS") != "true" or os.environ.get("RUNNER_ENVIRONMENT") != "github-hosted":
        raise ValueError("requires an isolated GitHub-hosted runner")
    verify_comment(args.repo, args.comment)
    if not os.environ.get("ANDROID_OBSERVER_ARTIFACT_MODULE"):
        raise ValueError("ANDROID_OBSERVER_ARTIFACT_MODULE required")
    if not re.fullmatch(r"emulator-[0-9]+", args.device):
        raise ValueError("device must be an emulator")
    if adb(args.device, "shell", "getprop", "ro.build.version.sdk") != "37":
        raise ValueError("device must run API 37")
    out = Path(args.output)
    out.mkdir(parents=True, exist_ok=True)
    pid = adb(args.device, "shell", "pidof", PACKAGE)
    if not re.fullmatch(r"[0-9]+", pid):
        raise RuntimeError("debug game must already be running with one process")
    uptime_ms = int(float(adb(args.device, "shell", "cat", "/proc/uptime").split()[0]) * 1000)
    adb(args.device, "shell", "run-as", PACKAGE, "touch", "files/cloud-observation-enabled")
    proc = subprocess.Popen(["adb", "-s", args.device, "logcat", "-v", "raw", "--pid", pid,
                             "-T", "1", "OREKI_CLOUD_SAMPLE:I", "*:S"],
                            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, bufsize=1)
    messages = queue.Queue()
    def read_lines():
        for line in proc.stdout:
            messages.put(line)
    threading.Thread(target=read_lines, daemon=True).start()
    start = time.monotonic()
    next_issue, next_checkpoint = 60, 300
    last_sample, last_received, last_device = None, start, None
    count = 0
    pending = None
    pending_upload = None
    status = {"state": "STARTING", "run_id": os.environ.get("GITHUB_RUN_ID"), "samples": 0}
    pool = concurrent.futures.ThreadPoolExecutor(max_workers=2)
    try:
        with (out / "samples.jsonl").open("w", encoding="utf-8") as samples:
            while time.monotonic() - start < args.seconds:
                now = time.monotonic()
                elapsed = now - start
                if pending and pending.done():
                    pending.result()
                    pending = None
                if pending_upload and pending_upload.done():
                    pending_upload.result()
                    pending_upload = None
                if proc.poll() is not None:
                    raise RuntimeError("logcat exited")
                if now - last_received > 25:
                    raise RuntimeError("live sample timeout")
                try:
                    line = messages.get(timeout=min(0.5, max(0.01, args.seconds - elapsed)))
                except queue.Empty:
                    line = None
                if line:
                    sample = parse_sample(line)
                    if sample["device_ms"] < uptime_ms:
                        continue
                    if last_device is not None and not 10_000 <= sample["device_ms"] - last_device <= 15_000:
                        raise RuntimeError("device sample gap outside 10-15 seconds")
                    last_device = sample["device_ms"]
                    last_received = time.monotonic()
                    count += 1
                    last_sample = sample
                    status = {"state": "RUNNING", "run_id": os.environ.get("GITHUB_RUN_ID"),
                              "wall_seconds": round(last_received - start, 3), "samples": count,
                              "sample": sample, "observed_at": datetime.datetime.now(datetime.timezone.utc).isoformat()}
                    samples.write(json.dumps(status, allow_nan=False) + "\n")
                    samples.flush()
                elapsed = time.monotonic() - start
                if elapsed >= next_checkpoint:
                    if last_sample is None or time.monotonic() - last_received > 15:
                        raise RuntimeError("no fresh observation for checkpoint")
                    if pending_upload is not None:
                        raise RuntimeError("previous checkpoint upload still pending")
                    checkpoint = out / f"checkpoint-{next_checkpoint:05d}.json"
                    write_json(checkpoint, status)
                    pending_upload = pool.submit(upload_checkpoint, checkpoint, next_checkpoint)
                    next_checkpoint += 300
                if elapsed >= next_issue:
                    if pending is not None:
                        raise RuntimeError("previous Issue update still pending")
                    pending = pool.submit(update_issue, args.repo, args.comment, dict(status))
                    next_issue += 60
        if count < 2:
            raise RuntimeError("fewer than two live observations")
        if pending:
            pending.result()
            pending = None
        if pending_upload:
            pending_upload.result()
            pending_upload = None
        status["state"] = "COMPLETED_OBSERVATION"
    except BaseException:
        status["state"] = "INCOMPLETE"
        raise
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()
        try:
            if pending:
                pending.result()
            if pending_upload:
                pending_upload.result()
            update_issue(args.repo, args.comment, status)
        finally:
            write_json(out / "status.json", status)
            pool.shutdown(wait=True)
            adb(args.device, "shell", "run-as", PACKAGE, "rm", "-f", "files/cloud-observation-enabled")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--device", required=True)
    parser.add_argument("--repo", required=True, help="owner/repository containing the existing Issue comment")
    parser.add_argument("--comment", required=True, type=int)
    parser.add_argument("--seconds", required=True, type=int)
    parser.add_argument("--output", required=True)
    run(parser.parse_args())


if __name__ == "__main__":
    try:
        main()
    except (ValueError, RuntimeError, OSError, subprocess.SubprocessError) as exc:
        print(f"observation incomplete: {exc}", file=sys.stderr)
        sys.exit(1)
