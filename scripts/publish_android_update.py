# Attiva il candidato OTA sotto lock dopo aver verificato file, versione e firmatario.
"""Activate a verified OTA candidate and retain only the APK referenced by latest.json.
Run on the server after uploading the signed/hash-verified candidate and APK.
Without --candidate, validate the active APK and prune old APKs only. Never touch backups.
"""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import tempfile
from urllib.parse import urlsplit


# Convalida manifest, percorso, dimensione e hash dell’APK candidato prima di usarlo.
def verified(root, manifest, base_url):
    if manifest.is_symlink() or manifest.stat().st_size > 16384:
        raise ValueError('Unsafe manifest')
    data = json.loads(manifest.read_text())
    digest = data['sha256']
    if not re.fullmatch(r'[0-9a-f]{64}', digest):
        raise ValueError('Invalid digest')
    if data['package_name'] != 'cc.pastore.camperok' or type(data['version_code']) is not int:
        raise ValueError('Invalid package/version')
    if not re.fullmatch(r'[0-9a-f]{64}', data['signer_sha256']):
        raise ValueError('Invalid signer')
    if data['download_url'] != f'{base_url}/updates/android/apks/{digest}.apk':
        raise ValueError('Invalid download URL')
    folder = root / 'apks'
    if folder.is_symlink():
        raise ValueError('Unsafe APK directory')
    apk = folder / (digest + '.apk')
    if apk.is_symlink() or not apk.is_file() or apk.stat().st_size != data['size_bytes']:
        raise ValueError('Missing or invalid active APK')
    with apk.open('rb') as stream:
        if hashlib.file_digest(stream, 'sha256').hexdigest() != digest:
            raise ValueError('APK checksum mismatch')
    return data, apk


# Attiva il manifest sotto lock, mantenendo la progressione della versione e rimuovendo gli APK non più serviti.
def publish(root, candidate=None, *, base_url):
    base_url = base_url.rstrip('/')
    origin = urlsplit(base_url)
    if origin.scheme != 'https' or not origin.hostname or origin.username is not None or base_url != f'https://{origin.netloc}':
        raise ValueError('Invalid update origin')
    root = Path(root)
    with (root / '.publish.lock').open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        latest = root / 'latest.json'
        data, keep = verified(root, Path(candidate) if candidate else latest, base_url)
        if candidate:
            if latest.exists():
                old, _ = verified(root, latest, base_url)
                if data['version_code'] <= old['version_code'] or data['signer_sha256'] != old['signer_sha256']:
                    raise ValueError('Version must increase and signer must remain unchanged')
            with tempfile.NamedTemporaryFile(mode='w', dir=root, delete=False) as stream:
                temporary = Path(stream.name)
                stream.write(json.dumps(data, indent=2)+'\n')
                stream.flush(); os.fsync(stream.fileno())
            temporary.chmod(0o644); temporary.replace(latest)
            # Persist the catalog rename before removing its predecessor's APK.
            fd = os.open(root, os.O_RDONLY)
            try: os.fsync(fd)
            finally: os.close(fd)
        removed = []
        for path in sorted((root / 'apks').iterdir()):
            if path != keep and re.fullmatch(r'[0-9a-f]{64}\.apk', path.name) and path.is_file() and not path.is_symlink():
                size = path.stat().st_size
                path.unlink()
                removed.append(size)
        return {'version': data['version_code'], 'retained_apks': 1,
                'removed_apks': len(removed), 'freed_bytes': sum(removed)}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--directory', type=Path, required=True)
    parser.add_argument('--base-url', required=True)
    parser.add_argument('--candidate', type=Path)
    args = parser.parse_args()
    print(json.dumps(publish(args.directory, args.candidate, base_url=args.base_url)))
