# Gestisce l’associazione con codice a scadenza, approvazione web e attivazione dopo una prova dal telefono.
"""Phone-initiated enrollment, approved by a logged-in global manager.

No password is embedded in an APK. Codes authorize only an explicit web approval;
public polling requires an independent 256-bit secret held by the requesting phone.
"""
import base64
import hashlib
import hmac
import json
import secrets
from datetime import timedelta
from urllib.parse import urlsplit
from cryptography.fernet import Fernet
from django.conf import settings
from django.core.exceptions import ValidationError
from django.db import IntegrityError, transaction
from django.utils import timezone
from .models import Device, User, DeviceEnrollment, DeviceCredential, AccessAudit
from .access import token_hash


# Calcola un riferimento stabile per il codice o l’origine di una richiesta senza memorizzarne il valore in chiaro.
def fingerprint(value):
    return hmac.new(settings.SECRET_KEY.encode(), value.encode(), hashlib.sha256).hexdigest()


# Costruisce il cifrario che protegge i dati recuperabili finché la richiesta di associazione è valida.
def cipher():
    return Fernet(base64.urlsafe_b64encode(hashlib.sha256(('camperok-enrollment:'+settings.SECRET_KEY).encode()).digest()))


# Genera il verificatore della password MQTT nel formato riconosciuto da Mosquitto.
def password_hash(password):
    salt = secrets.token_bytes(12)
    result = hashlib.pbkdf2_hmac('sha512', password.encode(), salt, 101000, 64)
    return '$7$101000$'+base64.b64encode(salt).decode()+'$'+base64.b64encode(result).decode()


# Crea o recupera in modo idempotente un ticket temporaneo di associazione, limitando frequenza e collisioni.
def start(request_id, device_id, request_secret, source):
    now = timezone.now()
    existing = DeviceEnrollment.objects.filter(pk=request_id).first()
    if existing:
        if existing.device_id != device_id or not hmac.compare_digest(existing.secret_hash, token_hash(request_secret)):
            raise ValidationError('Richiesta non valida.')
        if existing.expires_at <= now or existing.cancelled_at or existing.committed_at:
            raise ValidationError('Richiesta terminata: genera un nuovo codice.')
        return {'code': cipher().decrypt(existing.code_cipher.encode()).decode(), 'expires_at': existing.expires_at.isoformat()}
    recent = DeviceEnrollment.objects.filter(created_at__gte=now-timedelta(minutes=15))
    if recent.filter(source_hash=fingerprint(source)).count() >= 30 or recent.count() >= 300:
        raise ValidationError('Troppe richieste: attendi 15 minuti.')
    for _ in range(10):
        code = ''.join(str(secrets.randbelow(10)) for _ in range(8))
        code_hash = fingerprint(code)
        try:
            # Keep uniqueness even if simultaneous requests generate the same code.
            with transaction.atomic():
                ticket = DeviceEnrollment.objects.create(id=request_id, device_id=device_id,
                    secret_hash=token_hash(request_secret), code_hash=code_hash,
                    code_cipher=cipher().encrypt(code.encode()).decode(), source_hash=fingerprint(source),
                    expires_at=now+timedelta(minutes=15))
        except IntegrityError:
            if DeviceEnrollment.objects.filter(pk=request_id).exists():
                return start(request_id, device_id, request_secret, source)
            if DeviceEnrollment.objects.filter(code_hash=code_hash).exists():
                continue
            raise
        return {'code': code, 'expires_at': ticket.expires_at.isoformat()}
    raise ValidationError('Codice non disponibile: riprova.')


# Cerca il ticket o il dato richiesto fra gli elementi ancora validi per l’operazione.
def lookup(code):
    return DeviceEnrollment.objects.filter(code_hash=fingerprint(code), expires_at__gt=timezone.now(),
                                           cancelled_at=None, committed_at=None).first()


# Autorizza il telefono, prepara credenziali provvisorie e le collega al ticket senza revocare subito quelle precedenti.
@transaction.atomic
def approve(request_id, actor, name, phone_name):
    manager = User.objects.select_for_update().get(pk=actor.pk, is_active=True, deleted_at=None)
    hint = DeviceEnrollment.objects.get(pk=request_id)
    device, created = Device.objects.get_or_create(pk=hint.device_id, defaults={'name':name, 'phone_name':phone_name})
    device = Device.objects.select_for_update().get(pk=device.pk, enabled=True)
    ticket = DeviceEnrollment.objects.select_for_update().get(pk=request_id)
    now = timezone.now()
    if ticket.cancelled_at or ticket.committed_at or ticket.expires_at <= now:
        raise ValidationError('Codice scaduto o richiesta terminata.')
    if ticket.credential_id:
        return ticket
    if DeviceEnrollment.objects.filter(device_id=device.pk, cancelled_at=None, committed_at=None,
            credential__isnull=False, expires_at__gt=now).exclude(pk=ticket.pk).exists():
        raise ValidationError('Esiste già un rinnovo autorizzato: completalo o annullalo prima.')
    base = settings.PUBLIC_BASE_URL.rstrip('/')
    uri = urlsplit(base)
    if uri.scheme != 'https' or not uri.netloc or uri.username or uri.query or uri.fragment or uri.path:
        raise ValidationError('Il server deve avere un indirizzo pubblico HTTPS valido.')
    credential = DeviceCredential(device=device, expires_at=ticket.expires_at)
    password, token = secrets.token_urlsafe(36), secrets.token_urlsafe(48)
    credential.mqtt_username = 'phone-'+credential.id.hex
    credential.mqtt_password_hash = password_hash(password)
    credential.access_token_hash = token_hash(token)
    config = {'device_id':str(device.pk), 'url':'wss://'+uri.netloc+'/mqtt',
              'username':credential.mqtt_username, 'password':password,
              'access_url':base+'/api/v1/device-access', 'access_token':token,
              'credential_id':str(credential.pk)}
    credential.config_cipher = cipher().encrypt(json.dumps(config).encode()).decode()
    credential.save()
    ticket.credential, ticket.approved_by = credential, manager
    ticket.save(update_fields=['credential', 'approved_by'])
    AccessAudit.objects.create(actor=manager, device=device, action='device_enrollment_approved')
    return ticket


# Confronta il segreto del telefono con l’impronta del ticket e controlla lo stato della richiesta.
def authenticate_ticket(request_id, secret):
    ticket = DeviceEnrollment.objects.select_related('credential', 'approved_by').filter(pk=request_id).first()
    if not ticket or not hmac.compare_digest(ticket.secret_hash, token_hash(secret)):
        raise ValidationError('Richiesta non valida.')
    return ticket


# Restituisce al titolare del ticket lo stato e, dopo l’approvazione, la configurazione necessaria per la prova MQTT.
def status(request_id, secret):
    ticket = authenticate_ticket(request_id, secret)
    if ticket.credential_id and ticket.credential.revoked_at:
        return {'status':'expired'}
    if ticket.committed_at:
        return {'status':'completed'}
    if ticket.cancelled_at or ticket.expires_at <= timezone.now():
        return {'status':'expired'}
    if not ticket.credential_id:
        return {'status':'waiting'}
    if not ticket.approved_by or not ticket.approved_by.is_active or not Device.objects.filter(pk=ticket.device_id, enabled=True).exists():
        return {'status':'expired'}
    return {'status':'approved', 'config':json.loads(cipher().decrypt(ticket.credential.config_cipher.encode()))}


# Rende definitive le credenziali provate dal telefono e revoca le precedenti con una transizione idempotente.
@transaction.atomic
def complete(request_id, secret, token):
    hint = authenticate_ticket(request_id, secret)
    device = Device.objects.select_for_update().get(pk=hint.device_id, enabled=True)
    ticket = DeviceEnrollment.objects.select_for_update().select_related('credential','approved_by').get(pk=request_id)
    credential = ticket.credential
    if not credential or not hmac.compare_digest(credential.access_token_hash, token_hash(token)):
        raise ValidationError('Credenziale non valida.')
    if ticket.committed_at:
        if credential.revoked_at:
            raise ValidationError('Credenziale già sostituita.')
        # Il telefono può aver perso la risposta della prima conferma, quindi lo stesso ticket torna completato.
        return {'status':'completed'}
    now=timezone.now()
    if ticket.cancelled_at or ticket.expires_at <= now or not ticket.approved_by.is_active:
        raise ValidationError('Autorizzazione scaduta: genera un nuovo codice.')
    # Revoca le credenziali precedenti soltanto dopo aver autenticato la conferma con il token appena provato.
    DeviceCredential.objects.filter(device=device, revoked_at=None).exclude(pk=credential.pk).update(revoked_at=now, config_cipher='')
    credential.activated_at=now; credential.config_cipher=''
    credential.save(update_fields=['activated_at','config_cipher'])
    device.access_token_hash=credential.access_token_hash;device.legacy_mqtt_revoked=True
    device.save(update_fields=['access_token_hash','legacy_mqtt_revoked'])
    ticket.committed_at=now;ticket.code_cipher=''
    ticket.save(update_fields=['committed_at','code_cipher'])
    AccessAudit.objects.create(actor=ticket.approved_by, device=device, action='device_credentials_renewed')
    return {'status':'completed'}


# Annulla il ticket autorizzato e impedisce l’uso delle credenziali provvisorie.
@transaction.atomic
def cancel(request_id, actor):
    User.objects.select_for_update().get(pk=actor.pk, is_active=True, deleted_at=None)
    hint=DeviceEnrollment.objects.get(pk=request_id)
    Device.objects.select_for_update().filter(pk=hint.device_id).first()
    ticket=DeviceEnrollment.objects.select_for_update().get(pk=request_id)
    if ticket.committed_at:
        raise ValidationError('Rinnovo già completato.')
    ticket.cancelled_at=timezone.now();ticket.code_cipher=''
    ticket.save(update_fields=['cancelled_at','code_cipher'])
    if ticket.credential_id:
        DeviceCredential.objects.filter(pk=ticket.credential_id).update(revoked_at=ticket.cancelled_at,config_cipher='')
