"""Download SHA-pinned build inputs from configured protected cloud storage."""
import base64
import binascii
import configparser
import hashlib
import os
from pathlib import Path, PurePosixPath
import re
import subprocess
import tempfile

class InputError(RuntimeError):
    pass

def fetch(destination, object_spec, config_b64, expected_sha, execute=subprocess.run):
    if not re.fullmatch(r'[0-9a-f]{64}', expected_sha or ''):
        raise InputError('missing pinned input digest')
    if not isinstance(object_spec, str) or not re.fullmatch(r'[A-Za-z0-9_-]+:[^\x00-\x1f\x7f]+', object_spec):
        raise InputError('invalid protected storage object')
    remote, relative = object_spec.split(':', 1)
    if not relative or relative.startswith('/') or '..' in PurePosixPath(relative).parts:
        raise InputError('invalid protected storage object')
    try:
        config = base64.b64decode(config_b64 or '', validate=True)
        parsed = configparser.ConfigParser(interpolation=None)
        parsed.read_string(config.decode('utf-8'))
        if parsed.get(remote, 'type', fallback='') not in ('onedrive', 'drive'):
            raise InputError('unapproved storage backend')
    except (binascii.Error, ValueError, TypeError, UnicodeDecodeError, configparser.Error) as exc:
        raise InputError('invalid protected storage configuration') from exc
    destination = Path(destination)
    if destination.exists():
        raise InputError('destination already exists')
    config_path = None
    success = False
    try:
        with tempfile.NamedTemporaryFile(mode='wb', prefix='oreki-input-', dir=destination.parent, delete=False) as stream:
            config_path = Path(stream.name)
            os.chmod(config_path, 0o600)
            stream.write(config)
        try:
            execute(['rclone', '--config', str(config_path), 'copyto', object_spec, str(destination),
                     '--retries', '2', '--low-level-retries', '3'], check=True, timeout=1800,
                    stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        except (OSError, subprocess.SubprocessError) as exc:
            raise InputError('protected input download failed') from exc
        digest = hashlib.sha256()
        with destination.open('rb') as stream:
            for block in iter(lambda: stream.read(1024 * 1024), b''):
                digest.update(block)
        if digest.hexdigest() != expected_sha:
            raise InputError('protected input digest mismatch')
        success = True
    finally:
        if config_path is not None:
            config_path.unlink(missing_ok=True)
        if not success:
            destination.unlink(missing_ok=True)

def main():
    destination = Path(os.environ['RUNNER_TEMP']) / 'oreki-build-inputs.tar.gz'
    try:
        fetch(destination, os.environ.get('OREKI_BUILD_INPUT_OBJECT'),
              os.environ.get('OREKI_BUILD_INPUT_CONFIG_B64'), os.environ.get('OREKI_BUILD_BUNDLE_SHA256'))
    except (InputError, OSError):
        raise SystemExit('BLOCKED: pinned protected build input unavailable or invalid')
    print('PASS: protected build input downloaded and digest verified')

if __name__ == '__main__':
    main()
