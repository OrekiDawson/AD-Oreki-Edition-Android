"""Produce a debug-only PR receipt from a reviewed, protected build workflow.

The caller must establish workflow/source trust, build success and current PR
identity; this helper alone cannot attest to those facts.
"""
import hashlib
import json
import re
import sys
from pathlib import Path

SHA = re.compile(r"[0-9a-f]{40}\Z")
DIGEST = re.compile(r"[0-9a-f]{64}\Z")


def receipt(identity, apk, run_id, expected_source, expected_web):
    if (not isinstance(identity, dict) or not isinstance(run_id, int)
            or isinstance(run_id, bool) or run_id < 1
            or not all(isinstance(v, str) and SHA.fullmatch(v)
                       for v in (expected_source, expected_web))):
        raise ValueError("invalid input identity")
    apk_hash = identity.get("debug_apk_sha256")
    if (identity.get("base_source_sha") != expected_source
            or identity.get("web_sha") != expected_web
            or identity.get("run_id") != str(run_id)
            or identity.get("experiment") != "pr-head-debug-no-overlay"
            or "overlay_sha256" not in identity or identity["overlay_sha256"] is not None
            or identity.get("release_eligible") is not False
            or not isinstance(apk_hash, str) or not DIGEST.fullmatch(apk_hash)):
        raise ValueError("invalid input identity")
    digest = hashlib.sha256()
    with Path(apk).open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    if digest.hexdigest() != apk_hash:
        raise ValueError("APK digest mismatch")
    return {"schema": 1, "subject": "debug AGP only", "source_sha": expected_source,
            "web_sha": expected_web, "run_id": run_id, "apk_sha256": apk_hash,
            "release_eligible": False}


def main():
    if len(sys.argv) != 7:
        raise SystemExit("expected identity, APK, run ID, source SHA, Web SHA and new receipt path")
    try:
        identity = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
        result = receipt(identity, sys.argv[2], int(sys.argv[3]), sys.argv[4], sys.argv[5])
        with Path(sys.argv[6]).open("x", encoding="utf-8") as out:
            json.dump(result, out, sort_keys=True, separators=(",", ":"))
            out.write("\n")
    except (ValueError, OSError, TypeError):
        raise SystemExit("BLOCKED: debug build identity or APK verification failed") from None


if __name__ == "__main__":
    main()
