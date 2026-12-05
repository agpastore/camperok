# Valida le sottoscrizioni browser e gestisce composizione, cifratura e consegna del payload push.
"""Standard encrypted Web Push; browser endpoints are untrusted input."""
import base64
import hashlib
import json
import re
from urllib.parse import urlsplit
from django.conf import settings
from django.core.exceptions import ValidationError
from django.urls import reverse
from cryptography.hazmat.primitives.asymmetric import ec
from .models import WebPushSubscription, NotificationTarget, NotificationJob
from .notification_transport import DeliveryError


# Controlla schema e destinazione ammessa dell’endpoint di registrazione Web Push.
def validate_endpoint(endpoint):
    if not isinstance(endpoint, str) or len(endpoint) > 2048 or any(ord(c) < 33 or ord(c) > 126 for c in endpoint):
        raise ValueError('Invalid endpoint')
    parts = urlsplit(endpoint)
    host = parts.hostname or ''
    local = settings.WEB_PUSH_ALLOW_LOCAL_MOCK and parts.scheme == 'http' and host == '127.0.0.1'
    allowed = host == 'fcm.googleapis.com' or any(host.endswith('.' + suffix) for suffix in ('push.services.mozilla.com', 'push.apple.com'))
    if (not local and (parts.scheme != 'https' or parts.port not in (None, 443) or not allowed)) or parts.username or parts.password or parts.fragment or not parts.path:
        raise ValueError('Unsupported push endpoint')
    return endpoint


# Decodifica la chiave Web Push e verifica la dimensione richiesta dal protocollo.
def decode_key(value, length):
    if not isinstance(value, str) or not re.fullmatch(r'[A-Za-z0-9_-]+={0,2}', value) or len(value) > 100:
        raise ValueError('Invalid subscription key')
    raw = base64.urlsafe_b64decode(value + '=' * (-len(value) % 4))
    if len(raw) != length:
        raise ValueError('Invalid subscription key length')
    return raw


# Verifica indirizzo, formato e chiavi della sottoscrizione prima di memorizzarla.
def validate_subscription(data):
    if not isinstance(data, dict) or not isinstance(data.get('keys'), dict):
        raise ValueError('Invalid subscription')
    endpoint = validate_endpoint(data.get('endpoint'))
    public = decode_key(data['keys'].get('p256dh'), 65)
    ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), public)
    decode_key(data['keys'].get('auth'), 16)
    return endpoint, hashlib.sha256(endpoint.encode()).hexdigest(), data['keys']['p256dh'], data['keys']['auth']


# Ritrova una sottoscrizione ancora abilitata per la destinazione richiesta.
def active_subscription(address):
    try:
        return WebPushSubscription.objects.filter(pk=address, enabled=True, user__is_active=True).first()
    except (ValueError, TypeError, ValidationError):
        return None


# Disattiva la sottoscrizione e i relativi recapiti che non devono più ricevere invii.
def disable(subscription):
    WebPushSubscription.objects.filter(pk=subscription.pk).update(enabled=False)
    targets = NotificationTarget.objects.filter(channel='webpush', address=str(subscription.pk))
    targets.update(enabled=False)
    # Keep the in-flight result for dispatch_one to mark failed with its reason.
    NotificationJob.objects.filter(target__in=targets, status__in=('pending', 'retry')).update(status='cancelled', error_code='push_revoked')


# Compone il payload di notifica con testo limitato e destinazione valida per il service worker.
def payload_for(job):
    """Declarative Web Push plus flat fields for already-installed legacy workers.

    Safari can display/navigate this immutable notification without running JS.
    Keep the duplicate legacy fields within the encrypted Web Push size budget.
    """
    path = reverse('event-detail', args=[job.event.device_id, job.event_id]) if job.event_id else '/'
    if job.event_id:
        path += '?source=push'  # Distinguish notification navigation from manual history browsing.
    destination = settings.PUBLIC_BASE_URL.rstrip('/') + path
    tag = 'camperok-' + str(job.event_id or job.pk)
    body = job.body.encode('utf-8')[:1800].decode('utf-8', errors='ignore')
    notification = {'title': job.subject, 'body': body, 'navigate': destination,
                    'lang': 'it', 'tag': tag, 'icon': settings.PUBLIC_BASE_URL.rstrip('/') + '/static/fleet/pwa-192.png'}
    payload = {'web_push': 8030, 'mutable': False, 'notification': notification,
               'title': job.subject, 'body': body, 'url': path, 'tag': tag}
    while True:
        encoded = json.dumps(payload, ensure_ascii=False, separators=(',', ':'))
        if len(encoded.encode('utf-8')) <= 3500:
            return encoded
        if not body:
            raise DeliveryError('push_payload_too_large')
        body = body[:-100]
        payload['body'] = notification['body'] = body


# Cifra e consegna il payload al provider e traduce il risultato in un esito di invio persistibile.
def send(job):
    import requests
    from pywebpush import webpush, WebPushException
    subscription = active_subscription(job.destination)
    if subscription is None:
        raise DeliveryError('push_revoked')
    if not settings.WEB_PUSH_PRIVATE_KEY:
        raise DeliveryError('push_not_configured')
    try:
        validate_endpoint(subscription.endpoint)
    except ValueError:
        raise DeliveryError('push_endpoint_invalid') from None
    payload = payload_for(job)

    # Sessione HTTP usata per consegnare push soltanto alla destinazione che ha superato la validazione.
    class NoRedirectSession(requests.Session):
        # Esegue la richiesta al provider push senza seguire reindirizzamenti automatici.
        def request(self, method, url, **kwargs):
            kwargs['allow_redirects'] = False
            return super().request(method, url, **kwargs)

    with NoRedirectSession() as session:
        session.trust_env = False
        try:
            response = webpush({'endpoint': subscription.endpoint, 'keys': {'p256dh': subscription.p256dh, 'auth': subscription.auth}},
                data=payload, vapid_private_key=settings.WEB_PUSH_PRIVATE_KEY,
                vapid_claims={'sub': settings.WEB_PUSH_SUBJECT}, ttl=300,
                headers={'Urgency': 'high' if job.kind in ('movement', 'phone_power', 'service_battery', 'gps_watch') else 'normal'},
                timeout=settings.NOTIFICATION_HTTP_TIMEOUT, requests_session=session)
        except WebPushException as exc:
            response = exc.response
            if response is None:
                raise DeliveryError('push_unavailable', retry=True) from None
        except requests.RequestException:
            raise DeliveryError('push_unavailable', retry=True) from None
        code = response.status_code
        if 200 <= code < 300:
            return
        if code in (404, 410):
            disable(subscription)
            raise DeliveryError('push_expired')
        if code == 429:
            delay = response.headers.get('Retry-After', '')
            delay = min(3600, max(1, int(delay))) if delay.isdigit() else 60
            raise DeliveryError('push_rate_limit', retry=True, retry_after=delay)
        if code >= 500:
            raise DeliveryError('push_server_error', retry=True)
        raise DeliveryError('push_rejected')
