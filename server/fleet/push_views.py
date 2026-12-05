# Espone le sottoscrizioni Web Push e le risorse PWA necessarie al browser.
"""Same-origin, CSRF-protected subscription management, scoped to the logged-in user."""
import json
import uuid
from datetime import timedelta
from django.conf import settings
from django.contrib.auth.decorators import login_required
from django.db import transaction, IntegrityError
from django.http import JsonResponse, HttpResponse
from django.shortcuts import get_object_or_404
from django.utils import timezone
from django.views.decorators.cache import never_cache
from django.views.decorators.http import require_http_methods, require_POST
from .models import Device, User, NotificationPolicy, NotificationTarget, NotificationJob, WebPushSubscription
from .webpush import validate_subscription


# Costruisce una risposta JSON privata alla richiesta di gestione delle sottoscrizioni.
def response(data, status=200):
    result = JsonResponse(data, status=status)
    result['Cache-Control'] = 'private, no-store'
    return result


# Legge o registra le sottoscrizioni del browser limitandole a utente e dispositivo.
@login_required
@require_http_methods(['GET', 'POST'])
def subscriptions(request, device_id):
    device = get_object_or_404(Device, pk=device_id, enabled=True)
    if request.method == 'GET':
        targets = NotificationTarget.objects.filter(policy__device=device, channel='webpush')
        enabled = {t.address for t in targets if t.enabled}
        rows = WebPushSubscription.objects.filter(user=request.user, pk__in=[t.address for t in targets]).order_by('-updated_at')
        return response({'public_key': settings.WEB_PUSH_PUBLIC_KEY, 'subscriptions': [
            {'id': str(s.pk), 'label': s.label, 'enabled': s.enabled and str(s.pk) in enabled,
             'updated_at': s.updated_at.isoformat()} for s in rows]})
    if not settings.WEB_PUSH_PUBLIC_KEY:
        return response({'error': 'Le notifiche push non sono ancora configurate.'}, 503)
    try:
        if len(request.body) > 8192:
            raise ValueError()
        data = json.loads(request.body)
        label = data.get('label', '').strip()
        if not label or len(label) > 80 or any(ord(c) < 32 for c in label):
            raise ValueError()
        endpoint, digest, p256dh, auth = validate_subscription(data.get('subscription'))
    except (ValueError, TypeError, AttributeError):
        return response({'error': 'Nome o sottoscrizione non validi. Usa Safari, Chrome o Firefox aggiornato.'}, 400)
    with transaction.atomic():
        # Serializes per-user quota/registration; the endpoint hash is globally unique.
        get_object_or_404(User.objects.select_for_update(), pk=request.user.pk, is_active=True, deleted_at__isnull=True)
        existing = WebPushSubscription.objects.select_for_update().filter(endpoint_hash=digest).first()
        if existing and existing.user_id != request.user.pk:
            return response({'error': 'Questo browser è già associato a un altro utente.'}, 409)
        if (not existing or not existing.enabled) and WebPushSubscription.objects.filter(user=request.user, enabled=True).count() >= 10:
            return response({'error': 'Limite di 10 browser raggiunto. Rimuovi prima una registrazione.'}, 409)
        sub = existing or WebPushSubscription(user=request.user, endpoint_hash=digest)
        sub.label, sub.endpoint, sub.p256dh, sub.auth, sub.enabled = label, endpoint, p256dh, auth, True
        try:
            with transaction.atomic():
                sub.save()
        except IntegrityError:
            return response({'error': 'Registrazione già presente. Ricarica la pagina.'}, 409)
        policy, _ = NotificationPolicy.objects.get_or_create(device=device)
        target, created = NotificationTarget.objects.get_or_create(policy=policy, channel='webpush', address=str(sub.pk))
        if created or not target.enabled:
            target.push_enabled_at = timezone.now()
        target.enabled = True
        target.save(update_fields=['enabled', 'push_enabled_at'])
    return response({'id': str(sub.pk), 'enabled': True, 'policy_enabled': policy.enabled})


# Esegue l’operazione richiesta su una sottoscrizione dell’utente autenticato.
@login_required
@require_POST
def action(request, device_id, subscription_id, operation):
    device = get_object_or_404(Device, pk=device_id, enabled=True)
    with transaction.atomic():
        sub = get_object_or_404(WebPushSubscription.objects.select_for_update(), pk=subscription_id, user=request.user)
        target = get_object_or_404(NotificationTarget.objects.select_related('policy'), policy__device=device, channel='webpush', address=str(sub.pk))
        if operation == 'revoke':
            target.enabled = False
            target.save(update_fields=['enabled'])
            NotificationJob.objects.filter(target=target, status__in=('pending', 'retry')).update(status='cancelled', error_code='push_revoked')
            if not NotificationTarget.objects.filter(channel='webpush', address=str(sub.pk), enabled=True).exists():
                sub.enabled = False
                sub.save(update_fields=['enabled'])
            return response({'enabled': False})
        if operation != 'test':
            return response({'error': 'Operazione non disponibile.'}, 404)
        if not sub.enabled or not target.enabled or not target.policy.enabled:
            return response({'error': 'Abilita prima le notifiche e questa registrazione.'}, 409)
        now = timezone.now()
        if sub.last_test_at and now - sub.last_test_at < timedelta(seconds=60):
            return response({'error': 'Attendi un minuto prima di ripetere la prova.'}, 429)
        from .event_history import record
        from .notification_templates import render
        event = record(device.pk, 'push-test:' + str(uuid.uuid4()), 'test', now, {'description': 'Prova richiesta dal browser destinatario.'}, now)
        subject, body, warning = render(event, 'webpush', now)
        job = NotificationJob.objects.create(target=target, generation=target.policy.generation, key='test:' + str(event.pk),
            kind='test', channel='webpush', destination=str(sub.pk), subject=subject, body=body, event=event,
            template_warning=warning, occurred_at=now, next_attempt_at=now)
        sub.last_test_at = now
        sub.save(update_fields=['last_test_at'])
    return response({'queued': True, 'job_id': str(job.pk)}, 202)


# Serve i metadati PWA usati per installare l’interfaccia web sulla schermata Home.
def manifest(request):
    return JsonResponse({'id': '/', 'name': 'CamperOk', 'short_name': 'CamperOk', 'lang': 'it',
        'start_url': '/', 'scope': '/', 'display': 'standalone', 'background_color': '#0c343b', 'theme_color': '#0c343b',
        'icons': [{'src': f'/static/fleet/pwa-{size}.png', 'sizes': f'{size}x{size}', 'type': 'image/png', 'purpose': 'any'} for size in (192, 512)]}, content_type='application/manifest+json')


# Serve il service worker con le intestazioni adatte alla sottoscrizione push.
@never_cache
def service_worker(request):
    from pathlib import Path
    source = Path(__file__).resolve().parent / 'static/fleet/service-worker.js'
    result = HttpResponse(source.read_text(), content_type='application/javascript; charset=utf-8')
    result['Service-Worker-Allowed'] = '/'
    return result
