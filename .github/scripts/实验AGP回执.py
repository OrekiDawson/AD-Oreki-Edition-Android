"""Create a scoped receipt from #337's trusted build step, never a release gate."""
import hashlib
import json
import re
import sys
from pathlib import Path

HEX40 = re.compile(r"[0-9a-f]{40}\Z")
HEX64 = re.compile(r"[0-9a-f]{64}\Z")
OVERLAY = "1c2bf8a1d57355f7c462a148c79c78e8ab09b6d22ecfdf661256e52a72f972a8"


def receipt(identity, apk, run_id):
    """Caller must be a reviewed protected workflow; identity alone is not attestation."""
    if not isinstance(identity, dict) or not isinstance(run_id, int) or isinstance(run_id, bool) or run_id < 1:
        raise ValueError("invalid experiment identity")
    source = identity.get("base_source_sha")
    web = identity.get("web_sha")
    apk_hash = identity.get("debug_apk_sha256")
    if not all(isinstance(v, str) and HEX40.fullmatch(v) for v in (source, web)):
        raise ValueError("invalid experiment identity")
    if (not isinstance(apk_hash, str) or not HEX64.fullmatch(apk_hash)
            or identity.get("run_id") != str(run_id)
            or identity.get("experiment") != "m01-original-baseline-overlay"
            or identity.get("overlay_sha256") != OVERLAY
            or identity.get("release_eligible") is not False):
        raise ValueError("invalid experiment identity")
    digest = hashlib.sha256()
    with Path(apk).open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    if digest.hexdigest() != apk_hash:
        raise ValueError("APK digest mismatch")
    return {"schema": 1, "subject": "debug AGP experiment with overlay",
            "source_sha": source, "web_sha": web, "run_id": run_id,
            "apk_sha256": apk_hash, "overlay_sha256": OVERLAY,
            "release_eligible": False}


def main():
    if len(sys.argv) != 5:
        raise SystemExit("expected identity, APK, run ID and new receipt path")
    try:
        identity = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
        result = receipt(identity, sys.argv[2], int(sys.argv[3]))
        with Path(sys.argv[4]).open("x", encoding="utf-8") as out:
            json.dump(result, out, sort_keys=True, separators=(",", ":"))
            out.write("\n")
    except (ValueError, OSError, TypeError):
        raise SystemExit("BLOCKED: experiment identity or APK verification failed") from None


if __name__ == "__main__":
    main()
