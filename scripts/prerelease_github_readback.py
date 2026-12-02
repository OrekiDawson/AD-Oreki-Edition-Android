"""Validate a published pre-release's exact APK and idsig asset metadata."""
import argparse
import hashlib
import json
import re
from pathlib import Path


def validate(release, release_id, tag, expected):
    if (not isinstance(release, dict) or type(release_id) is not int or release_id <= 0
        or release.get('id') != release_id or release.get('tag_name') != tag
        or release.get('draft') is not False or release.get('prerelease') is not True):
        raise ValueError('published pre-release identity differs')
    assets = release.get('assets')
    if not isinstance(assets, list):
        raise ValueError('release assets unavailable')
    for name, (size, digest) in expected.items():
        matches = [a for a in assets if isinstance(a, dict) and a.get('name') == name]
        if (len(matches) != 1 or matches[0].get('state') != 'uploaded'
            or type(matches[0].get('size')) is not int or matches[0]['size'] != size
            or matches[0].get('digest') != 'sha256:' + digest):
            raise ValueError('release pair asset is missing, ambiguous or differs')


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--release', required=True)
    parser.add_argument('--release-id', type=int, required=True)
    parser.add_argument('--tag', required=True)
    parser.add_argument('--apk', required=True)
    parser.add_argument('--apk-sha256', required=True)
    parser.add_argument('--idsig', required=True)
    parser.add_argument('--idsig-sha256', required=True)
    args = parser.parse_args()
    expected = {}
    for filename, sha in ((args.apk, args.apk_sha256), (args.idsig, args.idsig_sha256)):
        path = Path(filename)
        if not re.fullmatch(r'[0-9a-f]{64}', sha):
            raise SystemExit('BLOCKED: invalid accepted asset digest')
        data = path.read_bytes()
        if hashlib.sha256(data).hexdigest() != sha:
            raise SystemExit('BLOCKED: local staged asset differs from accepted digest')
        expected[path.name] = (len(data), sha)
    if len(expected) != 2 or Path(args.idsig).name != Path(args.apk).name + '.idsig':
        raise SystemExit('BLOCKED: invalid APK/idsig filenames')
    try:
        validate(json.loads(Path(args.release).read_text(encoding='utf-8')), args.release_id, args.tag, expected)
    except (OSError, ValueError, TypeError):
        raise SystemExit('BLOCKED: published pre-release pair readback mismatch')
    print('PASS: published GitHub APK and idsig assets match accepted pair metadata')

if __name__ == '__main__':
    main()
