# Verifiche operative per le risposte HTTP Web Push e il loro effetto sulla coda.
"""Real HTTP against Postman webpush.sim.yaml on loopback port 4918; synthetic keys only."""
import os
import sys
from pathlib import Path
ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT/'server'))
os.environ['DJANGO_SETTINGS_MODULE'] = 'camperok.test_settings'
import django
django.setup()
from django.test import TestCase, override_settings
from django.test.runner import DiscoverRunner
from django.utils import timezone
from fleet.models import User, Device, NotificationPolicy, NotificationTarget, NotificationJob, WebPushSubscription
from fleet.notifications import enqueue, dispatch_one
from fleet.webpush import validate_subscription
from fleet.tests.test_webpush import browser_keys, vapid_private


# Suite di regressione dedicata a esiti delle dipendenze simulate.
@override_settings(WEB_PUSH_ALLOW_LOCAL_MOCK=True, NOTIFICATION_HTTP_TIMEOUT=0.3)
class SimulationTests(TestCase):
    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_transport_outbox(self):
        user = User.objects.create_user('synthetic-push')
        device = Device.objects.create(name='Synthetic camper')
        now = timezone.now()
        policy = NotificationPolicy.objects.create(device=device, enabled=True, activated_at=now)
        with override_settings(WEB_PUSH_PRIVATE_KEY=vapid_private()):
            for code, expected, error in [(201,'sent',''), (404,'failed','push_expired'), (410,'failed','push_expired'), (429,'retry','push_rate_limit'), (503,'retry','push_server_error'), (302,'failed','push_rejected'), (403,'failed','push_rejected'), (408,'retry','push_unavailable')]:
                endpoint = f'http://127.0.0.1:4918/webpush/send/{code}'
                _, digest, public, auth = validate_subscription({'endpoint':endpoint, 'keys':browser_keys()[2]})
                sub = WebPushSubscription.objects.create(user=user,label='Synthetic',endpoint=endpoint,endpoint_hash=digest,p256dh=public,auth=auth)
                target = NotificationTarget.objects.create(policy=policy,channel='webpush',address=str(sub.pk))
                enqueue(policy,str(code),'test','test','',now,now)
                job=NotificationJob.objects.get(target=target)
                dispatch_one(now=now); job.refresh_from_db()
                self.assertEqual((job.status,job.error_code),(expected,error))
                if code==429:self.assertGreaterEqual((job.next_attempt_at-now).total_seconds(),120)
                target.enabled=False;target.save()

if __name__=='__main__':
    sys.exit(bool(DiscoverRunner(verbosity=2).run_tests(['verify_webpush_simulation.SimulationTests'])))
