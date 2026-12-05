# Prove di regressione per regole, coda e invii delle notifiche.
import copy
from datetime import timedelta
from uuid import uuid4, UUID
from unittest.mock import patch
from django.test import TestCase, override_settings, Client
from django.contrib.auth import get_user_model
from django.utils import timezone
from export_contracts import EXAMPLES
from fleet.ingestion import ingest_batch
from fleet.models import (Device, NotificationPolicy, NotificationTarget, NotificationJob,
                          NotificationPresence, OperationalEvent)
from fleet.notifications import process_events, contact, evaluate_presence, dispatch_one, enqueue
from fleet.notification_transport import DeliveryError


# Suite di regressione dedicata a regole e consegna degli avvisi.
class NotificationTests(TestCase):
    # Predispone fixture e stato iniziale isolati per ciascuna prova.
    def setUp(self):
        location = patch("fleet.event_location.lookup", return_value=None)
        location.start(); self.addCleanup(location.stop)
        self.now = timezone.now()
        self.device = Device.objects.create(id=UUID(EXAMPLES['movement_alarm']['device_id']), name='Camper test')
        self.policy = NotificationPolicy.objects.create(device=self.device, enabled=True,
            activated_at=self.now - timedelta(seconds=1))
        self.target = NotificationTarget.objects.create(policy=self.policy, channel='email', address='owner@example.invalid')

    # Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per regole e consegna degli avvisi.
    def event(self, phase='started', observed=None, episode=None):
        event = copy.deepcopy(EXAMPLES['movement_alarm'])
        event['event_id'] = str(uuid4())
        event['observed_at'] = (observed or self.now).isoformat()
        event['payload']['episode_id'] = str(episode or uuid4())
        if phase == 'ended':
            event['payload'].update(phase='ended', reason='disarmed', state_version=4)
        batch = {'schema_version': 1, 'batch_id': str(uuid4()), 'device_id': str(self.device.pk), 'lane': 'events', 'events': [event]}
        ingest_batch(self.device.pk, 'events', batch)
        return batch

    # Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per regole e consegna degli avvisi.
    def baseline(self):
        contact(self.device, self.now)
        contact(self.device, self.now + timedelta(seconds=30))
        evaluate_presence(self.device.pk, self.now + timedelta(seconds=30))

    # Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per regole e consegna degli avvisi.
    def queue(self, kind='test'):
        enqueue(self.policy, str(uuid4()), kind, 'Prova', 'Synthetic', self.now, self.now)
        return NotificationJob.objects.latest('created_at')

    # Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata.
    def test_event_and_semantic_duplicates_create_one_job_per_target(self):
        telegram = NotificationTarget.objects.create(policy=self.policy, channel='telegram', address='123')
        episode = uuid4()
        batch = self.event(episode=episode)
        ingest_batch(self.device.pk, 'events', batch)
        self.event(episode=episode)  # Distinct event IDs, same semantic episode.
        process_events(now=self.now)
        process_events(now=self.now)
        self.assertEqual(NotificationJob.objects.count(), 2)
        self.assertFalse(OperationalEvent.objects.filter(rules_pending=True).exists())

    # Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata e la compatibilità con versioni, schemi o dati precedenti.
    def test_old_history_and_disabled_policy_are_not_replayed(self):
        self.event(observed=self.now - timedelta(days=1))
        process_events(now=self.now)
        self.assertFalse(NotificationJob.objects.exists())
        self.policy.enabled = False; self.policy.save()
        self.event(); process_events(now=self.now)
        self.policy.enabled = True; self.policy.save()
        process_events(now=self.now)
        self.assertFalse(NotificationJob.objects.exists())

    # Verifica la conservazione dei dati e dello stato già registrati e la gestione di scadenze, durata e freschezza dei dati.
    def test_delayed_alarm_preserved_after_disarm_and_out_of_order(self):
        self.policy.activated_at = self.now - timedelta(days=2); self.policy.save()
        episode = uuid4()
        self.event(phase='ended', episode=episode, observed=self.now - timedelta(minutes=2))
        self.event(episode=episode, observed=self.now - timedelta(minutes=4))
        self.device.armed = False; self.device.save()
        process_events(now=self.now)
        self.assertEqual(NotificationJob.objects.count(), 2)
        self.assertTrue(all('in ritardo' in j.body for j in NotificationJob.objects.all()))

    # Verifica la consistenza tra lo stato e le scritture correlate in caso di guasto.
    def test_rule_job_and_consumption_rollback_together(self):
        self.event()
        with patch('fleet.notifications.enqueue', side_effect=RuntimeError('crash')):
            with self.assertRaises(RuntimeError): process_events(now=self.now)
        self.assertTrue(OperationalEvent.objects.get().rules_pending)
        self.assertFalse(NotificationJob.objects.exists())
        process_events(now=self.now)
        self.assertEqual(NotificationJob.objects.count(), 1)

    # Verifica le transizioni in caso di interruzione e successiva ripresa del collegamento e lo stato iniziale e i valori prodotti durante la preparazione.
    def test_initial_online_and_short_dropout_are_silent(self):
        self.baseline()
        evaluate_presence(self.device.pk, self.now + timedelta(seconds=100))
        contact(self.device, self.now + timedelta(seconds=110))
        contact(self.device, self.now + timedelta(seconds=140))
        evaluate_presence(self.device.pk, self.now + timedelta(seconds=140))
        while dispatch_one(now=self.now + timedelta(seconds=140)): pass
        self.assertFalse(NotificationJob.objects.filter(status='sent').exists())
        self.assertFalse(NotificationJob.objects.filter(kind='offline').exists())

    # Verifica le transizioni in caso di interruzione e successiva ripresa del collegamento.
    def test_offline_after_180_and_online_only_for_notified_target(self):
        self.baseline()
        evaluate_presence(self.device.pk, self.now + timedelta(seconds=209))
        self.assertFalse(NotificationJob.objects.exists())
        evaluate_presence(self.device.pk, self.now + timedelta(seconds=210))
        evaluate_presence(self.device.pk, self.now + timedelta(seconds=220))
        self.assertEqual(NotificationJob.objects.filter(kind='offline').count(), 1)
        with patch('fleet.notification_transport.deliver') as send:
            dispatch_one(now=self.now + timedelta(seconds=220))
            self.assertEqual(send.call_count, 1)
        NotificationTarget.objects.create(policy=self.policy, channel='telegram', address='123')
        contact(self.device, self.now + timedelta(seconds=230))
        contact(self.device, self.now + timedelta(seconds=260))
        evaluate_presence(self.device.pk, self.now + timedelta(seconds=260))
        with patch('fleet.notification_transport.deliver') as send:
            while dispatch_one(now=self.now + timedelta(seconds=260)): pass
            self.assertEqual(send.call_count, 1)
        self.assertEqual(NotificationJob.objects.filter(kind='online',status='sent').count(), 1)
        self.assertEqual(NotificationJob.objects.filter(kind='online',status='cancelled').count(), 1)

    # Verifica la gestione di scadenze, durata e freschezza dei dati e le transizioni in caso di interruzione e successiva ripresa del collegamento.
    def test_isolated_contact_does_not_reset_offline_deadline(self):
        self.baseline()
        contact(self.device, self.now + timedelta(seconds=200))
        evaluate_presence(self.device.pk, self.now + timedelta(seconds=210))
        self.assertEqual(NotificationJob.objects.filter(kind='offline').count(), 1)

    # Verifica il comportamento quando l’operazione viene interrotta o disabilitata e le transizioni in caso di interruzione e successiva ripresa del collegamento.
    def test_recovery_cancels_unsent_offline_even_before_evaluator_tick(self):
        self.baseline()
        evaluate_presence(self.device.pk, self.now + timedelta(seconds=220))
        contact(self.device, self.now + timedelta(seconds=230))
        contact(self.device, self.now + timedelta(seconds=260))
        with patch('fleet.notification_transport.deliver') as send:
            dispatch_one(now=self.now + timedelta(seconds=260))
            send.assert_not_called()
        self.assertEqual(NotificationJob.objects.get().status, 'cancelled')

    # Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata e la gestione di scadenze, durata e freschezza dei dati.
    def test_retry_is_persistent_honors_provider_delay_and_independent(self):
        first = self.queue()
        other = NotificationTarget.objects.create(policy=self.policy, channel='telegram', address='123')
        second = self.queue()
        with patch('fleet.notification_transport.deliver', side_effect=DeliveryError('telegram_rate_limit', True, 120)):
            dispatch_one(now=self.now)
        first.refresh_from_db()
        self.assertEqual(first.status,'retry')
        self.assertGreaterEqual((first.next_attempt_at-self.now).total_seconds(),120)
        with patch('fleet.notification_transport.deliver') as send:
            dispatch_one(now=self.now)
            self.assertEqual(send.call_count,1)
        self.assertEqual(NotificationJob.objects.filter(status='sent').count(),1)
        with patch('fleet.notification_transport.deliver'):
            while dispatch_one(now=first.next_attempt_at): pass
        first.refresh_from_db(); self.assertEqual(first.status,'sent')
        self.assertEqual(first.attempts,2)

    # Verifica la gestione di scadenze, durata e freschezza dei dati e il ripristino dello stato dopo riavvio o ricreazione.
    def test_expired_lease_recovers_after_restart_and_attempts_are_bounded(self):
        job = self.queue()
        job.status='sending'; job.lease_until=self.now-timedelta(seconds=1); job.attempts=7; job.save()
        with patch('fleet.notification_transport.deliver', side_effect=DeliveryError('unavailable',True)):
            dispatch_one(now=self.now)
        job.refresh_from_db(); self.assertEqual(job.status,'failed'); self.assertEqual(job.attempts,8)
        self.assertFalse(dispatch_one(now=self.now+timedelta(days=1)))

    # Verifica il comportamento quando l’operazione viene interrotta o disabilitata e lo stato iniziale e i valori prodotti durante la preparazione.
    def test_changed_target_or_policy_generation_cancels_pending_job(self):
        job=self.queue()
        self.target.address='new@example.invalid'; self.target.save()
        with patch('fleet.notification_transport.deliver') as send:
            dispatch_one(now=self.now); send.assert_not_called()
        job.refresh_from_db(); self.assertEqual(job.status,'cancelled')
        job=self.queue(); self.policy.generation=uuid4(); self.policy.save()
        dispatch_one(now=self.now); job.refresh_from_db(); self.assertEqual(job.status,'cancelled')

    # Verifica i limiti di misura e le transizioni ai valori di soglia.
    @override_settings(NOTIFICATION_EMAIL_ENABLED=True, EMAIL_BACKEND='django.core.mail.backends.locmem.EmailBackend')
    def test_email_has_one_recipient_stable_message_id_and_safe_plain_text(self):
        from django.core import mail
        job=self.queue()
        dispatch_one(now=self.now)
        self.assertEqual(len(mail.outbox),1)
        self.assertEqual(mail.outbox[0].to,['owner@example.invalid'])
        self.assertIn(str(job.pk),mail.outbox[0].extra_headers['Message-ID'])
        self.assertEqual(mail.outbox[0].content_subtype,'plain')

    # Verifica il controllo dei permessi e dell’identità associata all’operazione.
    def test_auth_csrf_and_readonly_get(self):
        url=f'/devices/{self.device.pk}/notifications/'
        self.assertEqual(self.client.get(url).status_code,302)
        user=get_user_model().objects.create_user(username='notify')
        self.client.force_login(user)
        self.assertEqual(self.client.get(url).status_code,200)
        self.assertFalse(NotificationJob.objects.exists())
        client=Client(enforce_csrf_checks=True); client.force_login(user)
        self.assertEqual(client.post(url,{}).status_code,403)

    # Verifica i limiti di misura e le transizioni ai valori di soglia e le transizioni in caso di interruzione e successiva ripresa del collegamento.
    def test_one_contact_is_not_stable_recovery_after_30_seconds(self):
        self.baseline()
        evaluate_presence(self.device.pk,self.now+timedelta(seconds=220))
        contact(self.device,self.now+timedelta(seconds=230))
        evaluate_presence(self.device.pk,self.now+timedelta(seconds=260))
        self.assertFalse(NotificationJob.objects.filter(kind='online').exists())
        self.assertIsNotNone(NotificationPresence.objects.get().loss_at)

    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_arming_event_not_snapshot_or_noop_creates_notification(self):
        event=copy.deepcopy(EXAMPLES['arming_changed'])
        # Use the versioned arming example rather than constructing a command.
        event['observed_at']=self.now.isoformat()
        batch={'schema_version':1,'batch_id':str(uuid4()),'device_id':str(self.device.pk),'lane':'events','events':[event]}
        ingest_batch(self.device.pk,'events',batch)
        ingest_batch(self.device.pk,'events',batch)
        process_events(now=self.now)
        self.assertEqual(NotificationJob.objects.filter(kind='arming').count(),1)

    # Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata e il comportamento quando l’operazione viene interrotta o disabilitata.
    def test_form_save_and_disable_cancel_pending_without_replaying(self):
        user=get_user_model().objects.create_user(username='config')
        self.client.force_login(user)
        job=self.queue()
        data={'device-name':self.device.name,'device-phone_name':'Telefono', 'movement':'on','arming':'on','presence':'on','armed_offline_seconds':90,'offline_seconds':180,'recovery_seconds':30,
              'targets-TOTAL_FORMS':1,'targets-INITIAL_FORMS':1,
              'targets-0-id':self.target.pk,'targets-0-channel':'email',
              'targets-0-address':self.target.address,'targets-0-enabled':'on'}
        url=f'/devices/{self.device.pk}/notifications/'
        response=self.client.post(url,data)
        self.assertEqual(response.status_code,302)
        self.policy.refresh_from_db(); self.assertFalse(self.policy.enabled)
        job.refresh_from_db(); self.assertEqual(job.status,'cancelled')
        data['enabled']='on'
        response=self.client.post(url,data)
        self.assertEqual(response.status_code,302)
        self.policy.refresh_from_db(); self.assertTrue(self.policy.enabled)
        self.assertGreaterEqual(self.policy.activated_at,self.now)
        self.assertEqual(NotificationJob.objects.count(),1)

    # Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse e le risposte del trasporto e gli esiti prodotti per il chiamante.
    def test_invalid_telegram_id_is_form_error_not_server_exception(self):
        from fleet.notification_views import TargetForm
        for address in ('--123','0','@channel','123\n456'):
            form=TargetForm({'channel':'telegram','address':address,'enabled':True})
            self.assertFalse(form.is_valid())

    # Verifica l’applicazione della modifica e i suoi effetti sullo stato successivo.
    def test_target_form_cannot_edit_a_different_devices_recipient(self):
        user=get_user_model().objects.create_user(username='tamper')
        self.client.force_login(user)
        d=Device.objects.create(name='Other')
        p=NotificationPolicy.objects.create(device=d)
        foreign=NotificationTarget.objects.create(policy=p,channel='email',address='other@example.invalid')
        data={'device-name':self.device.name,'device-phone_name':'Telefono','enabled':'on','movement':'on','arming':'on','presence':'on','armed_offline_seconds':90,'offline_seconds':180,'recovery_seconds':30,
              'targets-TOTAL_FORMS':1,'targets-INITIAL_FORMS':1,'targets-0-id':foreign.pk,
              'targets-0-channel':'email','targets-0-address':'changed@example.invalid','targets-0-enabled':'on'}
        response=self.client.post(f'/devices/{self.device.pk}/notifications/',data)
        foreign.refresh_from_db()
        self.assertEqual(foreign.address,'other@example.invalid')
        self.assertEqual(foreign.policy_id,p.pk)
