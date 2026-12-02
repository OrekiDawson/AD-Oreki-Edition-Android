"""Pre-release pair replacement primitive. Call only with an exclusive channel lease.

The current production workflow does not invoke this primitive. Two fixed names cannot
be atomically switched together on rclone backends; readers may observe a mixed pair.
Staged objects and verified backups are deliberately retained for recovery.
"""
import hashlib
import json
import re
import subprocess

APK_NAME = 'AD-Oreki-Edition-PreRelease.apk'
IDSIG_NAME = APK_NAME + '.idsig'

class StorageError(RuntimeError):
    pass

class UncertainStorageError(StorageError):
    """A timed-out mutation may still complete remotely after local recovery."""
    pass

class RcloneStore:
    def __init__(self, directory):
        self.directory = directory.rstrip('/')
        if not self.directory:
            raise ValueError('missing isolated destination')

    def path(self, name):
        if not re.fullmatch(r'[A-Za-z0-9._-]+', name) or name in ('.', '..'):
            raise ValueError('invalid object name')
        return self.directory + '/' + name

    def _run(self, *args):
        try:
            return subprocess.run(['rclone', *args], stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL, check=True, timeout=300).stdout
        except subprocess.TimeoutExpired as exc:
            raise UncertainStorageError('rclone operation timed out') from exc
        except (OSError, subprocess.SubprocessError) as exc:
            raise StorageError('rclone operation failed') from exc

    def names(self):
        entries = json.loads(self._run('lsjson', self.directory, '--files-only'))
        names = [entry['Name'] for entry in entries]
        if len(names) != len(set(names)):
            raise StorageError('duplicate destination names')
        return set(names)

    def read(self, name):
        return self._run('cat', self.path(name))

    def digest(self, name):
        # Full readback: metadata size alone cannot prove object content.
        return hashlib.sha256(self.read(name)).hexdigest()

    def put(self, source, name):
        self._run('copyto', str(source), self.path(name), '--retries', '1', '--low-level-retries', '1')

    def copy(self, source, target):
        self._run('copyto', self.path(source), self.path(target), '--retries', '1', '--low-level-retries', '1')

    def remove(self, name):
        self._run('deletefile', self.path(name), '--retries', '1', '--low-level-retries', '1')

def read_accepted_pair(store, apk_sha, idsig_sha):
    """Return captured bytes only when both match independently accepted digests.

    Consumers must obtain expected digests from an independently verified receipt.
    This is a fail-closed reader, not a cross-process or cross-host writer lock.
    """
    if not all(re.fullmatch(r'[a-f0-9]{64}', x) for x in (apk_sha, idsig_sha)):
        raise ValueError('invalid accepted digests')
    apk, idsig = (store.read(APK_NAME), store.read(IDSIG_NAME))
    if (hashlib.sha256(apk).hexdigest(), hashlib.sha256(idsig).hexdigest()) != (apk_sha, idsig_sha):
        raise StorageError('fixed pair does not match accepted receipt')
    return apk, idsig

def replace_pair(store, apk, idsig, apk_sha, idsig_sha, transaction):
    """Stage/read back, preserve old pair, replace, and verify or attempt recovery.

    Caller must independently validate the signing pair and hold an exclusive lease
    shared by every writer. This function does not establish either condition.
    """
    if not re.fullmatch(r'[a-f0-9]{32}', transaction):
        raise ValueError('transaction must be a unique 128-bit hex identifier')
    if not all(re.fullmatch(r'[a-f0-9]{64}', x) for x in (apk_sha, idsig_sha)):
        raise ValueError('invalid digests')
    targets = (APK_NAME, IDSIG_NAME)
    staged = tuple('.oreki-' + transaction + '-new-' + n for n in targets)
    backups = tuple('.oreki-' + transaction + '-old-' + n for n in targets)
    expected = (apk_sha, idsig_sha)
    result = {'status': 'BLOCKED', 'phase': 'preflight', 'recovery': 'NOT NEEDED',
              'transaction': transaction, 'apk_sha256': apk_sha, 'idsig_sha256': idsig_sha}
    old = None
    replacing = False
    try:
        names = store.names()
        if any(n in names for n in staged + backups):
            raise StorageError('transaction objects already exist')
        present = tuple(n in names for n in targets)
        if present not in ((False, False), (True, True)):
            raise StorageError('existing fixed pair is incomplete')
        if present[0]:
            old = tuple(store.digest(n) for n in targets)
        result['phase'] = 'stage'
        for source, dest, digest in zip((apk, idsig), staged, expected):
            store.put(source, dest)
            if store.digest(dest) != digest:
                raise StorageError('staged readback mismatch')
        if old:
            result['phase'] = 'backup'
            for source, dest, digest in zip(targets, backups, old):
                store.copy(source, dest)
                if store.digest(dest) != digest:
                    raise StorageError('backup readback mismatch')
        result['phase'] = 'replace'
        replacing = True
        for source, dest, digest in zip(staged, targets, expected):
            store.copy(source, dest)
            if store.digest(dest) != digest:
                raise StorageError('fixed path readback mismatch')
        if tuple(store.digest(name) for name in targets) != expected:
            raise StorageError('final pair readback mismatch')
        result.update(status='PASS', phase='complete')
    except (StorageError, OSError, ValueError, KeyError, TypeError) as exc:
        result['status'] = 'FAIL'
        uncertain = isinstance(exc, UncertainStorageError)
        if replacing:
            try:
                if old:
                    for source, dest, digest in zip(backups, targets, old):
                        store.copy(source, dest)
                        if store.digest(dest) != digest:
                            raise StorageError('recovery readback mismatch')
                else:
                    names = store.names()
                    for name in targets:
                        if name in names:
                            store.remove(name)
                    if any(name in store.names() for name in targets):
                        raise StorageError('recovery deletion failed')
                if old and tuple(store.digest(name) for name in targets) != old:
                    raise StorageError('final recovery pair readback mismatch')
                result['recovery'] = 'UNCONFIRMED' if uncertain else 'RESTORED'
            except (StorageError, OSError, ValueError, KeyError, TypeError):
                result['recovery'] = 'FAILED'
    return result
