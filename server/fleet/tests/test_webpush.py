# Prove di regressione per le sottoscrizioni browser e gli invii Web Push.
import base64
import json
import os
import threading
from datetime import timedelta
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from unittest.mock import patch
from django.test import TestCase, Client, override_settings
from django.utils import timezone
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives import serialization
import http_ece
from fleet.models import User, Device, WebPushSubscription, NotificationTarget, NotificationPolicy, NotificationJob
from fleet.notifications import enqueue, dispatch_one
from fleet.webpush import validate_subscription


# Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per sottoscrizioni e invii Web Push.
def encode(raw):
    return base64.urlsafe_b64encode(raw).decode().rstrip('=')


# Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per sottoscrizioni e invii Web Push.
def browser_keys():
    private = ec.generate_private_key(ec.SECP256R1())
    auth = os.urandom(16)
    return private, auth, {'p256dh': encode(private.public_key().public_bytes(serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)), 'auth': encode(auth)}


# Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per sottoscrizioni e invii Web Push.
def vapid_private():
    return encode(ec.generate_private_key(ec.SECP256R1()).private_bytes(serialization.Encoding.DER, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))


# Suite di regressione dedicata a sottoscrizioni e invii Web Push.
@override_settings(WEB_PUSH_PUBLIC_KEY='synthetic-key')
class PushAPITests(TestCase):
    # Predispone fixture e stato iniziale isolati per ciascuna prova.
    def setUp(self):
        self.user = User.objects.create_user('owner', password='synthetic')
        self.other = User.objects.create_user('other', password='synthetic')
        self.device = Device.objects.create(name='Test camper')
        self.policy = NotificationPolicy.objects.create(device=self.device, enabled=True, activated_at=timezone.now())
        self.url = f'/devices/{self.device.pk}/push/'
        self.data = {'label': 'Synthetic browser', 'subscription': {'endpoint': 'https://fcm.googleapis.com/fcm/send/synthetic', 'keys': browser_keys()[2]}}
        self.client.force_login(self.user)

    # Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per sottoscrizioni e invii Web Push.
    def register(self):
        r = self.client.post(self.url, self.data, content_type='application/json')
        self.assertEqual(r.status_code, 200, r.content)
        return WebPushSubscription.objects.get(pk=r.json()['id'])

    # Verifica il controllo dei permessi e dell’identità associata all’operazione.
    def test_session_csrf_and_method_guards(self):
        c = Client(enforce_csrf_checks=True)
        self.assertEqual(c.get(self.url).status_code, 302)
        c.force_login(self.user)
        self.assertEqual(c.post(self.url, self.data, content_type='application/json').status_code, 403)
        page = c.get(f'/devices/{self.device.pk}/notifications/')
        self.assertContains(page, 'Attiva su questo dispositivo')
        r = c.post(self.url, self.data, content_type='application/json', HTTP_X_CSRFTOKEN=c.cookies['csrftoken'].value)
        self.assertEqual(r.status_code, 200)
        self.assertEqual(c.get(self.url + r.json()['id'] + '/revoke/').status_code, 405)

    # Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata e il controllo dei permessi e dell’identità associata all’operazione.
    def test_idempotence_ownership_and_no_credentials_returned(self):
        sub = self.register(); self.register()
        self.assertEqual(WebPushSubscription.objects.count(), 1)
        self.assertEqual(NotificationTarget.objects.count(), 1)
        result = self.client.get(self.url)
        self.assertEqual(result['Cache-Control'], 'private, no-store')
        self.assertNotIn(sub.endpoint, result.content.decode()); self.assertNotIn(sub.auth, result.content.decode())
        self.client.force_login(self.other)
        self.assertEqual(self.client.get(self.url).json()['subscriptions'], [])
        self.assertEqual(self.client.post(self.url, self.data, content_type='application/json').status_code, 409)
        self.assertEqual(self.client.post(self.url + str(sub.pk) + '/test/').status_code, 404)
        self.assertEqual(self.client.post(self.url + str(sub.pk) + '/revoke/').status_code, 404)

    # Verifica la corrispondenza tra rappresentazione dei dati e contratto atteso e il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse.
    def test_invalid_keys_ssrf_and_payloads(self):
        for endpoint in ('http://fcm.googleapis.com/a', 'https://127.0.0.1/a', 'https://fcm.googleapis.com.evil.invalid/a', 'https://evil.invalid/a', 'https://fcm.googleapis.com:8443/a', 'https://user@fcm.googleapis.com/a', 'https://fcm.googleapis.com/a#x'):
            data = {**self.data, 'subscription': {**self.data['subscription'], 'endpoint': endpoint}}
            self.assertEqual(self.client.post(self.url, data, content_type='application/json').status_code, 400)
        for data in ([], {'label':'ok', 'subscription':{'keys':{}}}, {**self.data, 'label':'x'*81}, {**self.data, 'subscription':{**self.data['subscription'], 'keys':{'p256dh':'abc', 'auth':'abc'}}}):
            self.assertEqual(self.client.post(self.url, data, content_type='application/json').status_code, 400)
        self.assertFalse(WebPushSubscription.objects.exists())

    # Verifica la revoca delle autorizzazioni e dei riferimenti collegati e il comportamento quando l’operazione viene interrotta o disabilitata.
    def test_test_is_targeted_rate_limited_and_revoke_cancels(self):
        sub = self.register()
        NotificationTarget.objects.create(policy=self.policy, channel='email', address='not-sent@example.invalid')
        url = self.url + str(sub.pk) + '/'
        self.assertEqual(self.client.post(url+'test/').status_code, 202)
        self.assertEqual(NotificationJob.objects.count(), 1)
        self.assertEqual(NotificationJob.objects.get().channel, 'webpush')
        self.assertEqual(self.client.post(url+'test/').status_code, 429)
        self.assertEqual(self.client.post(url+'revoke/').status_code, 200)
        self.assertEqual(NotificationJob.objects.get().status, 'cancelled')
        sub.refresh_from_db(); self.assertFalse(sub.enabled)
        self.assertEqual(self.client.post(url+'test/').status_code, 409)

    # Verifica la revoca delle autorizzazioni e dei riferimenti collegati.
    def test_one_browser_multiple_campers_revoke_only_one(self):
        sub = self.register()
        other = Device.objects.create(name='Other camper')
        url = f'/devices/{other.pk}/push/'
        self.assertEqual(self.client.post(url, self.data, content_type='application/json').status_code, 200)
        self.client.post(self.url+str(sub.pk)+'/revoke/')
        sub.refresh_from_db(); self.assertTrue(sub.enabled)
        self.assertTrue(NotificationTarget.objects.get(policy__device=other).enabled)

    # Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata e il comportamento quando l’operazione viene interrotta o disabilitata.
    def test_no_replay_and_disabled_user_no_delivery(self):
        self.register()
        now = timezone.now()
        enqueue(self.policy, 'old', 'test', 'test', '', now-timedelta(hours=1), now)
        self.assertFalse(NotificationJob.objects.exists())
        enqueue(self.policy, 'new', 'test', 'test', '', now, now)
        self.assertEqual(NotificationJob.objects.count(), 1)
        User.objects.filter(pk=self.user.pk).update(is_active=False)
        with patch('fleet.notification_transport.deliver') as send:
            dispatch_one(now=now)
            send.assert_not_called()
        self.assertEqual(NotificationJob.objects.get().status, 'cancelled')

    # Verifica l’applicazione della modifica e i suoi effetti sullo stato successivo e le risposte del trasporto e gli esiti prodotti per il chiamante.
    def test_push_only_policy_save_and_no_manual_push_targets(self):
        self.register()
        url = f'/devices/{self.device.pk}/notifications/'
        data = {'device-name': 'Test camper', 'device-phone_name': '', 'enabled': 'on',
                'armed_offline_seconds': 90, 'offline_seconds': 180, 'recovery_seconds': 30,
                'targets-TOTAL_FORMS': 0, 'targets-INITIAL_FORMS': 0}
        self.assertEqual(self.client.post(url, data).status_code, 302)
        self.policy.refresh_from_db(); self.assertTrue(self.policy.enabled)
        data.update({'targets-TOTAL_FORMS': 1, 'targets-0-channel': 'webpush', 'targets-0-address': 'forged', 'targets-0-enabled': 'on'})
        self.assertEqual(self.client.post(url, data).status_code, 200)
        self.assertEqual(NotificationTarget.objects.count(), 1)

    # Verifica il corretto rispetto dei limiti configurati.
    def test_quota_and_reenable_are_bounded(self):
        first = self.register()
        for n in range(9):
            self.data['subscription']['endpoint'] = f'https://fcm.googleapis.com/fcm/send/synthetic-{n}'
            self.register()
        self.data['subscription']['endpoint'] = 'https://fcm.googleapis.com/fcm/send/over-quota'
        self.assertEqual(self.client.post(self.url, self.data, content_type='application/json').status_code, 409)
        self.client.post(self.url + str(first.pk) + '/revoke/')
        self.register()
        self.data['subscription']['endpoint'] = first.endpoint
        self.assertEqual(self.client.post(self.url, self.data, content_type='application/json').status_code, 409)

    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_manifest_worker_and_templates(self):
        manifest = self.client.get('/manifest.webmanifest').json()
        self.assertEqual(manifest['scope'], '/')
        self.assertEqual(len(manifest['icons']), 2)
        worker = self.client.get('/service-worker.js')
        self.assertEqual(worker['Service-Worker-Allowed'], '/')
        self.assertIn('no-store', worker['Cache-Control'])
        from fleet.event_history import KINDS, record
        from fleet.notification_templates import render
        for kind in KINDS:
            event = record(self.device.pk, 'template:'+kind, kind, timezone.now())
            subject, body, warning = render(event, 'webpush')
            self.assertTrue(subject); self.assertTrue(body); self.assertFalse(warning)


# Suite di regressione dedicata a sottoscrizioni e invii Web Push.
class PushTransportTests(TestCase):
    # Verifica la corrispondenza tra rappresentazione dei dati e contratto atteso e la compatibilità con versioni, schemi o dati precedenti.
    def test_declarative_payload_unicode_budget_and_legacy_compatibility(self):
        from types import SimpleNamespace
        from uuid import uuid4
        from fleet.webpush import payload_for
        event = SimpleNamespace(device_id=uuid4())
        job = SimpleNamespace(subject='🚐'*200, body='🔋'*4000, event=event, event_id=uuid4(), pk=uuid4())
        encoded = payload_for(job)
        self.assertLessEqual(len(encoded.encode('utf-8')),3500)
        data = json.loads(encoded)
        self.assertEqual(data['web_push'],8030)
        self.assertEqual(data['notification']['body'],data['body'])
        self.assertTrue(data['notification']['navigate'].endswith(data['url']))
        self.assertTrue(data['body'])


    # Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse e le risposte del trasporto e gli esiti prodotti per il chiamante.
    def test_real_encrypted_http_and_provider_failures(self):
        captured = []
        # Raggruppa stato e operazioni per sottoscrizioni e invii Web Push.
        class Sink(BaseHTTPRequestHandler):
            # Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per sottoscrizioni e invii Web Push.
            def log_message(self, *args): pass
            # Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per sottoscrizioni e invii Web Push.
            def do_POST(self):
                content = self.rfile.read(int(self.headers['Content-Length']))
                captured.append((dict(self.headers), content))
                code = int(self.path.rsplit('/', 1)[1])
                self.send_response(code)
                if code == 429: self.send_header('Retry-After', '120')
                if code == 302: self.send_header('Location', 'http://127.0.0.1:1/never-follow')
                self.end_headers()
        server = ThreadingHTTPServer(('127.0.0.1', 0), Sink)
        thread = threading.Thread(target=server.serve_forever, daemon=True); thread.start()
        self.addCleanup(server.server_close); self.addCleanup(server.shutdown)
        user = User.objects.create_user('transport')
        device = Device.objects.create(name='Synthetic')
        now = timezone.now()
        policy = NotificationPolicy.objects.create(device=device, enabled=True, activated_at=now)
        private, auth, keys = browser_keys()
        with override_settings(WEB_PUSH_ALLOW_LOCAL_MOCK=True, WEB_PUSH_PRIVATE_KEY=vapid_private()):
            for code, status, error in [(201,'sent',''),(410,'failed','push_expired'),(404,'failed','push_expired'),(429,'retry','push_rate_limit'),(503,'retry','push_server_error'),(302,'failed','push_rejected'),(403,'failed','push_rejected')]:
                endpoint = f'http://127.0.0.1:{server.server_port}/{code}'
                _, digest, public, secret = validate_subscription({'endpoint':endpoint,'keys':keys})
                sub = WebPushSubscription.objects.create(user=user,label='Synthetic',endpoint=endpoint,endpoint_hash=digest,p256dh=public,auth=secret)
                target = NotificationTarget.objects.create(policy=policy,channel='webpush',address=str(sub.pk))
                enqueue(policy, str(code), 'test', 'test', '', now, now)
                # Restrict each iteration to its newly created destination.
                NotificationJob.objects.exclude(target=target).filter(status='pending').update(status='cancelled')
                job = NotificationJob.objects.get(target=target)
                dispatch_one(now=now); job.refresh_from_db()
                self.assertEqual(job.status,status); self.assertEqual(job.error_code,error)
                if code in (404,410):
                    sub.refresh_from_db(); self.assertFalse(sub.enabled)
                if code == 429: self.assertGreaterEqual((job.next_attempt_at-now).total_seconds(),120)
                target.enabled=False; target.save()
        self.assertEqual(len(captured), 7)
        headers, encrypted = captured[0]
        from requests.structures import CaseInsensitiveDict
        headers = CaseInsensitiveDict(headers)
        self.assertEqual(headers['Content-Encoding'], 'aes128gcm')
        self.assertEqual(headers['TTL'], '300')
        self.assertTrue(headers['Authorization'].startswith('vapid '))
        self.assertNotIn(b'Tocca', encrypted)
        payload = json.loads(http_ece.decrypt(encrypted, private_key=private, auth_secret=auth))
        self.assertEqual(payload['web_push'], 8030)
        self.assertIs(payload['mutable'], False)
        self.assertEqual(payload['notification']['title'], payload['title'])
        self.assertEqual(payload['notification']['body'], payload['body'])
        self.assertEqual(payload['notification']['navigate'], 'https://camperok.example.org' + payload['url'])
        self.assertLessEqual(len(json.dumps(payload, ensure_ascii=False).encode()), 3500)
        self.assertIn('Tocca', payload['body'])
        self.assertTrue(payload['url'].startswith(f'/devices/{device.pk}/events/'))
