# Genera una fotografia coerente delle password MQTT con hash e delle ACL per dispositivo.
"""Publish a complete hash-only Mosquitto snapshot. No shell or Docker socket."""
import hashlib
import os
import shutil
import time
from pathlib import Path
from uuid import UUID
from django.conf import settings
from django.db import transaction
from django.db.models import Q
from django.utils import timezone
from .models import Device, DeviceCredential, DeviceEnrollment


# Compone le ACL MQTT che separano le corsie di lettura e scrittura del dispositivo.
def acl_for(username, device_id):
    prefix='camperok/v1/devices/'+str(device_id)+'/'
    return ['user '+username]+['topic write '+prefix+lane for lane in ('telemetry','events','state','command-results')]+[
        'topic read '+prefix+lane for lane in ('commands','receipts')]+['']


# Costruisce una generazione completa di password con hash e ACL e la rende corrente con un cambio atomico del collegamento.
@transaction.atomic
def publish():
    directory=getattr(settings,'MQTT_AUTH_DIRECTORY','')
    if not directory:return
    root=Path(directory)
    # Lock devices before reading generations, matching enrollment commit order.
    devices={str(d.pk):d for d in Device.objects.select_for_update().order_by('pk')}
    seed={}
    for line in Path(settings.MQTT_AUTH_SEED).read_text().splitlines():
        name,sep,hashed=line.partition(':')
        if not sep or not hashed.startswith(('$6$','$7$')):raise ValueError('Invalid bootstrap password file')
        if name in seed:raise ValueError('Duplicate bootstrap identity')
        seed[name]=hashed
    if 'worker' not in seed:raise ValueError('Missing worker identity')
    passwords=['worker:'+seed['worker']]
    acl=['user worker']+['topic read camperok/v1/devices/+/'+lane for lane in ('telemetry','events','state','command-results')]+[
        'topic write camperok/v1/devices/+/'+lane for lane in ('commands','receipts')]+['']
    for name,hashed in sorted(seed.items()):
        if name=='worker':continue
        try: canonical=str(UUID(name))
        except ValueError:continue
        device=devices.get(canonical)
        if device and device.enabled and not device.legacy_mqtt_revoked:
            passwords.append(name+':'+hashed);acl.extend(acl_for(name,device.pk))
    now=timezone.now()
    active=DeviceCredential.objects.filter(device__enabled=True,revoked_at=None).filter(
        Q(activated_at__isnull=False)|Q(expires_at__gt=now,deviceenrollment__cancelled_at=None,
                                      deviceenrollment__approved_by__is_active=True)).order_by('mqtt_username')
    for credential in active:
        passwords.append(credential.mqtt_username+':'+credential.mqtt_password_hash)
        acl.extend(acl_for(credential.mqtt_username,credential.device_id))
    contents={'passwords':'\n'.join(passwords)+'\n','acl':'\n'.join(acl)+'\n'}
    generation=hashlib.sha256((contents['passwords']+contents['acl']).encode()).hexdigest()
    root.mkdir(parents=True,exist_ok=True)
    target=root/generation
    if not target.exists():
        temporary=root/('tmp-'+generation)
        temporary.mkdir(exist_ok=True,mode=0o755)
        for name,value in contents.items():
            path=temporary/name
            with path.open('w') as stream:stream.write(value);stream.flush();os.fsync(stream.fileno())
            path.chmod(0o644)
        temporary.rename(target)
    link=root/'current'
    if not link.is_symlink() or os.readlink(link)!=generation:
        next_link=root/'current.next'
        next_link.unlink(missing_ok=True);next_link.symlink_to(generation);next_link.replace(link)
    for old in root.iterdir():
        if old.is_dir() and not old.is_symlink() and old.name!=generation and len(old.name)==64 and time.time()-old.stat().st_mtime>120:
            shutil.rmtree(old)
    # Drop recoverable plaintext ciphertext once tickets expire; hashes/audit remain.
    DeviceCredential.objects.filter(activated_at=None,expires_at__lte=now).exclude(config_cipher='').update(config_cipher='')
    DeviceEnrollment.objects.filter(expires_at__lte=now).exclude(code_cipher='').update(code_cipher='')
