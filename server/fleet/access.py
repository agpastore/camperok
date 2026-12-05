# Gestisce il ciclo di vita delle concessioni PIN, i codici di attivazione e le revisioni di accesso del telefono.
"""Versioned phone access, independent of arming and telemetry configuration."""
import hashlib
import hmac
import secrets
from datetime import timedelta
from django.conf import settings
from django.core.exceptions import ValidationError
from django.db import transaction
from django.utils import timezone
from .models import AccessAudit, Device, PinGrant, User, PinActivation, WebPushSubscription


# Revoca accessi e sottoscrizioni del profilo, rimuove i dati identificativi e conserva i riferimenti di audit.
@transaction.atomic
def delete_user(user_id, actor):
    """Erase the login/profile, retaining a non-login identity for offline history."""
    users = list(User.objects.select_for_update().order_by("id"))
    current_actor = next((u for u in users if u.pk == actor.pk), None)
    target = next((u for u in users if u.pk == user_id), None)
    if current_actor is None or not current_actor.is_active or current_actor.deleted_at:
        raise ValidationError("L’accesso corrente non è più abilitato.")
    if target is None:
        raise User.DoesNotExist
    if target.pk == current_actor.pk:
        raise ValidationError("Non puoi eliminare il tuo account corrente.")
    if target.deleted_at:
        return
    if target.is_active and sum(u.is_active and not u.deleted_at for u in users) <= 1:
        raise ValidationError("Deve rimanere almeno un gestore attivo.")

    # Lock in the same order as grants/profile changes: users, then devices.
    device_ids = PinGrant.objects.filter(user=target).values_list("device_id", flat=True)
    now = timezone.now()
    for device in Device.objects.select_for_update().filter(pk__in=device_ids).order_by("id"):
        grants = PinGrant.objects.filter(device=device, user=target, revoked_revision=None)
        if grants.exists():
            device.access_revision += 1
            device.save(update_fields=["access_revision"])
            grants.update(revoked_revision=device.access_revision, revoked_at=now)
        AccessAudit.objects.create(actor=current_actor, target_user=target, device=device, action="user_deleted")
    PinActivation.objects.filter(grant__user=target).delete()
    # Subscription credentials are not history; cancel queued pushes and remove them.
    from .webpush import disable
    for subscription in WebPushSubscription.objects.select_for_update().filter(user=target).order_by("pk"):
        disable(subscription)
        subscription.delete()
    target.groups.clear()
    target.user_permissions.clear()
    target.set_unusable_password()
    User.objects.filter(pk=target.pk).update(
        username="deleted-" + secrets.token_hex(24), first_name="", last_name="", email="",
        password=target.password, is_active=False, is_staff=False, is_superuser=False,
        last_login=None, date_joined=now, deleted_at=now,
    )
    AccessAudit.objects.create(actor=current_actor, target_user=target, action="user_deleted")


# Deriva l’impronta confrontabile del token senza salvarne il valore in chiaro.
def token_hash(token):
    return hashlib.sha256(token.encode("ascii")).hexdigest()


# Propaga il cambio di profilo ai telefoni e revoca i PIN quando l’account viene disabilitato.
def user_profile_changed(before, after):
    if all(getattr(before, f) == getattr(after, f) for f in ("is_active", "username", "first_name", "last_name")):
        return
    ids = PinGrant.objects.filter(user=after, revoked_revision=None).values_list("device_id", flat=True)
    for device in Device.objects.select_for_update().filter(id__in=ids).order_by("id"):
        device.access_revision += 1
        device.save(update_fields=["access_revision"])
        if not after.is_active:
            PinGrant.objects.filter(device=device, user=after, revoked_revision=None).update(
                revoked_revision=device.access_revision, revoked_at=timezone.now())
        AccessAudit.objects.create(target_user=after, device=device, action="user_disabled" if not after.is_active else "profile_changed")


# Crea una concessione PIN per l’utente attivo sul dispositivo, con revisione aggiornata.
@transaction.atomic
def grant_pin(device_id, user_id, actor):
    # Same lock order as User.save: user, then device.
    user = User.objects.select_for_update().get(id=user_id, is_active=True)
    device = Device.objects.select_for_update().get(id=device_id, enabled=True)
    if PinGrant.objects.filter(device=device, user=user, revoked_revision=None).exists():
        raise ValidationError("Questo utente ha già un PIN abilitato su questo telefono.")
    if PinGrant.objects.filter(device=device, revoked_revision=None).count() >= 20:
        raise ValidationError("Limite di 20 PIN per telefono raggiunto.")
    device.access_revision += 1
    device.save(update_fields=["access_revision"])
    grant = PinGrant.objects.create(device=device, user=user, created_revision=device.access_revision)
    AccessAudit.objects.create(actor=actor, target_user=user, device=device, grant=grant, action="pin_granted")
    return grant


# Revoca la concessione e aggiorna la revisione che il telefono deve confermare.
@transaction.atomic
def revoke_pin(grant_id, actor):
    hint = PinGrant.objects.get(id=grant_id)
    device = Device.objects.select_for_update().get(id=hint.device_id)
    grant = PinGrant.objects.select_for_update().get(id=grant_id)
    if grant.revoked_revision is None:
        device.access_revision += 1
        device.save(update_fields=["access_revision"])
        grant.revoked_revision, grant.revoked_at = device.access_revision, timezone.now()
        grant.save(update_fields=["revoked_revision", "revoked_at"])
        AccessAudit.objects.create(actor=actor, target_user=grant.user, device=device, grant=grant, action="pin_revoked")
    return grant


# Restituisce la policy corrente con le sole concessioni PIN ancora attive e la relativa revisione.
@transaction.atomic
def policy(device_id):
    device = Device.objects.select_for_update().get(id=device_id, enabled=True)
    grants = device.pin_grants.filter(revoked_revision=None, user__is_active=True).select_related("user").order_by("id")
    return {"schema_version": 1, "device_id": str(device.id), "revision": device.access_revision,
            "offline_mode": "until_sync", "grants": [{"id": str(g.id), "user_id": str(g.user_id),
                "label": g.user.get_full_name() or g.user.username} for g in grants]}


# Conferma la revisione applicata e registra quali PIN risultano installati sul telefono.
@transaction.atomic
def acknowledge(device_id, revision, installed):
    device = Device.objects.select_for_update().get(id=device_id, enabled=True)
    allowed = set(device.pin_grants.filter(revoked_revision=None, user__is_active=True).values_list("id", flat=True))
    if revision != device.access_revision or not set(installed).issubset(allowed):
        raise ValidationError("Policy cambiata: sincronizzare nuovamente.")
    # Record whether the phone has actually installed a PIN, rather than only downloaded an association.
    device.pin_grants.exclude(id__in=installed).update(installed=False)
    device.pin_grants.filter(id__in=installed).update(installed=True)
    device.access_applied_revision, device.access_seen_at = revision, timezone.now()
    device.save(update_fields=["access_applied_revision", "access_seen_at"])


# Verifica se la concessione era valida alla revisione indicata nell’evento offline.
def valid_historical_grant(device_id, user_id, credential_id, revision):
    grant = PinGrant.objects.filter(id=credential_id, device_id=device_id, user_id=user_id,
                                   device__access_revision__gte=revision).first()
    return bool(grant and grant.created_revision <= revision and
                (grant.revoked_revision is None or revision < grant.revoked_revision))


# Calcola l’impronta del codice di attivazione usando una chiave dell’istanza.
def activation_hash(code):
    return hmac.new(settings.SECRET_KEY.encode(), code.encode(), hashlib.sha256).hexdigest()


# Crea un codice temporaneo univoco fra le concessioni attive dello stesso telefono.
@transaction.atomic
def activation_code(grant_id, actor):
    hint = PinGrant.objects.get(id=grant_id)
    Device.objects.select_for_update().get(id=hint.device_id, enabled=True)
    grant = PinGrant.objects.get(id=grant_id, revoked_revision=None, user__is_active=True, installed=False)
    # The device lock serializes issuance: no two users of this phone may share a code.
    for _ in range(10):
        code = ''.join(str(secrets.randbelow(10)) for _ in range(8))
        code_hash = activation_hash(code)
        if not PinActivation.objects.filter(grant__device_id=grant.device_id, code_hash=code_hash).exists():
            break
    else:
        raise ValidationError("Codice non disponibile: riprova.")
    PinActivation.objects.update_or_create(grant=grant, defaults={"code_hash": code_hash,
        "expires_at": timezone.now() + timedelta(minutes=10), "request_id": None, "used_at": None})
    AccessAudit.objects.create(actor=actor, target_user=grant.user, device=grant.device, grant=grant, action="activation_issued")
    return code


# Controlla scadenza, tentativi e identità della richiesta prima di riscattare il codice PIN.
def redeem_activation(device_id, code, request_id):
    # Failures must commit even when authorization is refused.
    with transaction.atomic():
        device = Device.objects.select_for_update().get(id=device_id, enabled=True)
        now = timezone.now()
        if device.access_blocked_until and device.access_blocked_until > now:
            return None
        ticket = PinActivation.objects.filter(grant__device=device, code_hash=activation_hash(code),
            grant__revoked_revision=None, grant__user__is_active=True, expires_at__gt=now).select_related("grant__user").first()
        valid = ticket and (ticket.request_id is None or ticket.request_id == request_id)
        if not valid:
            device.access_failures = min(device.access_failures + 1, 20)
            if device.access_failures >= 5:
                device.access_blocked_until = now + timedelta(seconds=min(300, 30 * (device.access_failures - 4)))
            device.save(update_fields=["access_failures", "access_blocked_until"])
            return None
        if ticket.request_id is None:
            ticket.request_id, ticket.used_at = request_id, now
            ticket.save(update_fields=["request_id", "used_at"])
            AccessAudit.objects.create(target_user=ticket.grant.user, device=device, grant=ticket.grant, action="activation_redeemed")
        device.access_failures, device.access_blocked_until = 0, None
        device.save(update_fields=["access_failures", "access_blocked_until"])
        return {"grant_id": str(ticket.grant_id), "user_id": str(ticket.grant.user_id),
                "label": ticket.grant.user.get_full_name() or ticket.grant.user.username}
