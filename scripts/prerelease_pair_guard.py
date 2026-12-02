"""Validate immutable pre-release signing evidence, without claiming cryptographic verification."""
import argparse
import hashlib
import json
import re
from pathlib import Path

def release_tag(version, sha256, prerelease):
    if not re.fullmatch(r'[0-9]+(?:[.][0-9]+)+', version) or not re.fullmatch(r'[0-9a-f]{64}', sha256):
        raise ValueError('invalid release version or APK digest')
    return f"android-{'prerelease' if prerelease else 'update'}-{version}-{sha256[:8]}"

def require_pair(metadata, receipt, provenance_bytes, apk_bytes, idsig_bytes, expected_sha, candidate_id, verification_id):
    signing = json.loads(provenance_bytes)
    digest = hashlib.sha256(provenance_bytes).hexdigest()
    idsig = signing.get('idsig') or {}
    schemes = signing.get('schemes') or {}
    valid = (candidate_id > 0 and verification_id > 0 and candidate_id != verification_id
        and re.fullmatch(r'[0-9a-f]{64}', expected_sha) is not None
        and hashlib.sha256(apk_bytes).hexdigest() == expected_sha == metadata.get('sha256') == receipt.get('sha256') == signing.get('apk_sha256')
        and metadata.get('candidate_run_id') == candidate_id == receipt.get('candidate_run_id')
        and receipt.get('verification_run_id') == verification_id and receipt.get('status') == 'PASS'
        and (metadata.get('signing') or {}).get('provenance_sha256') == digest
        and (metadata.get('signing') or {}).get('delivery_eligible') is True
        and signing.get('delivery_eligible') is True and signing.get('delivery_status') == 'PASS'
        and all(schemes.get(s) is True for s in ('v3', 'v32', 'v4'))
        and idsig.get('name') == 'antimatter-dimensions.apk.idsig'
        and idsig.get('paired_v4_verified') is True
        and idsig.get('sha256') == hashlib.sha256(idsig_bytes).hexdigest()
        and receipt.get('signing') == signing and receipt.get('delivery_eligible') is True
        and receipt.get('delivery_status') == 'PASS')
    if not valid:
        raise ValueError('candidate and independent verification lack matching formal APK/idsig evidence')
    return idsig['sha256']

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--tag', action='store_true')
    parser.add_argument('--version')
    parser.add_argument('--expected-sha', required=True)
    parser.add_argument('--candidate-id', type=int)
    parser.add_argument('--verification-id', type=int)
    args = parser.parse_args()
    if args.tag:
        print(release_tag(args.version, args.expected_sha, True))
        return
    try:
        candidate = Path('candidate')
        meta = json.loads((candidate / 'candidate-metadata.json').read_bytes())
        receipt = json.loads(Path('verification/verification-record.json').read_bytes())
        digest = require_pair(meta, receipt, (candidate / 'signing-provenance.json').read_bytes(),
                              (candidate / 'antimatter-dimensions.apk').read_bytes(),
                              (candidate / 'antimatter-dimensions.apk.idsig').read_bytes(),
                              args.expected_sha, args.candidate_id, args.verification_id)
    except (OSError, ValueError, TypeError, KeyError) as exc:
        raise SystemExit('BLOCKED: formal APK/idsig pair evidence unavailable or inconsistent') from exc
    print(f'PASS: independent verification binds APK and idsig {digest}')

if __name__ == '__main__':
    main()
