# Analizza l’APK firmato, lo salva per impronta e prepara il manifest di un candidato OTA.
"""Stage a signed universal APK; --activate atomically offers it in the OTA catalog.
No network, signing keys, or production writes unless the chosen destination is production.
"""
import argparse, hashlib, json, os, re, shutil, subprocess, sys, tempfile
from pathlib import Path
ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'server'))
from fleet.update_manifest import AndroidUpdateManifest

# Ricava il valore da usare nel passaggio successivo del flusso per aggiornamento Android.
def stage(apk, destination, base_url, notes, aapt, apksigner, activate=False):
    if apk.stat().st_size > 150 * 1024 * 1024: raise ValueError('APK too large')
    signature = subprocess.check_output([str(apksigner), 'verify', '--print-certs', str(apk)], text=True)
    signers = re.findall(r'Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})', signature)
    if len(signers) != 1: raise ValueError('A single verified APK signer is required')
    badging = subprocess.check_output([str(aapt), 'dump', 'badging', str(apk)], text=True)
    package = re.search(r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']*)'", badging)
    sdk = re.search(r"sdkVersion:'(\d+)'", badging)
    if not package or not sdk: raise ValueError('APK metadata unavailable')
    checksum = hashlib.sha256(apk.read_bytes()).hexdigest()
    update = AndroidUpdateManifest(schema_version=1, package_name=package[1], version_code=int(package[2]),
        version_name=package[3], min_sdk=int(sdk[1]), size_bytes=apk.stat().st_size, sha256=checksum,
        signer_sha256=signers[0].lower(), download_url=base_url.rstrip('/')+'/updates/android/apks/'+checksum+'.apk',
        release_notes=notes).validate_origin(base_url)
    destination.mkdir(parents=True, exist_ok=True)
    files = destination/'apks'; files.mkdir(exist_ok=True)
    target = files/(checksum+'.apk')
    with tempfile.NamedTemporaryFile(dir=files, delete=False) as output:
        temporary = Path(output.name)
        with apk.open('rb') as source: shutil.copyfileobj(source, output)
        output.flush(); os.fsync(output.fileno())
    try:
        if hashlib.sha256(temporary.read_bytes()).hexdigest() != checksum: raise ValueError('Source APK changed during staging')
        temporary.chmod(0o644)
        try: os.link(temporary, target)
        except FileExistsError:
            if target.is_symlink() or hashlib.sha256(target.read_bytes()).hexdigest() != checksum: raise ValueError('Existing APK does not match')
    finally: temporary.unlink(missing_ok=True)
    catalog = destination/'candidate.json'
    active_catalog = destination/'latest.json'
    if activate and active_catalog.exists():
        old = AndroidUpdateManifest.model_validate_json(active_catalog.read_bytes())
        if update.version_code <= old.version_code: raise ValueError('Catalog versions must increase')
        if update.signer_sha256 != old.signer_sha256: raise ValueError('Signing certificate changed')
    with tempfile.NamedTemporaryFile(mode='w', dir=destination, delete=False) as stream:
        pending = Path(stream.name); stream.write(update.model_dump_json(indent=2)+'\n'); stream.flush(); os.fsync(stream.fileno())
    pending.chmod(0o644); pending.replace(catalog)
    if activate:
        from publish_android_update import publish
        publish(destination, catalog, base_url=base_url)
    print(json.dumps({'version':update.version_code,'size':update.size_bytes,'activated':activate,'catalog':str(catalog)}))

if __name__ == '__main__':
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--apk',type=Path,required=True);p.add_argument('--destination',type=Path,required=True)
    p.add_argument('--base-url',required=True);p.add_argument('--notes-file',type=Path,required=True)
    p.add_argument('--aapt',type=Path,required=True);p.add_argument('--apksigner',type=Path,required=True)
    p.add_argument('--activate',action='store_true')
    a=p.parse_args();stage(a.apk,a.destination,a.base_url,a.notes_file.read_text(),a.aapt,a.apksigner,a.activate)
