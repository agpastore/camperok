# Prove di regressione per gli episodi di sorveglianza GPS.
import copy
from datetime import timedelta
from uuid import uuid4
from unittest.mock import patch, MagicMock
from django.test import TestCase
from django.utils import timezone
from pydantic import ValidationError
from contracts import EventAdapter
from export_contracts import EXAMPLES
from fleet.ingestion import ingest_batch
from fleet.models import Device, NotificationPolicy, NotificationTarget, NotificationJob, EventLog
from fleet.notifications import process_events, job_allowed, contact, evaluate_presence
from fleet.event_location import lookup


# Suite di regressione dedicata a sorveglianza GPS.
class GpsWatchTests(TestCase):
    # Predispone fixture e stato iniziale isolati per ciascuna prova.
    def setUp(self):
        self.now = timezone.now()
        self.device = Device.objects.create(name='Synthetic GPS', armed=True, state_version=1)
        self.policy = NotificationPolicy.objects.create(device=self.device, enabled=True,
            activated_at=self.now-timedelta(hours=1))
        for channel, address in [('email','test@example.invalid'),('telegram','123')]:
            NotificationTarget.objects.create(policy=self.policy, channel=channel, address=address)
        self.episode = uuid4()

    # Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per sorveglianza GPS.
    def event(self, phase='started'):
        event = copy.deepcopy(EXAMPLES['gps_watch_alarm'])
        event.update(device_id=str(self.device.pk), event_id=str(uuid4()),
            boot_id=str(self.device.pk)+':1', observed_at=self.now.isoformat())
        event['payload'].update(episode_id=str(self.episode), phase=phase)
        if phase == 'restored': event['payload'].update(reason='stable',last_fix_age_seconds=0,accuracy_m=5)
        if phase == 'closed': event['payload'].update(reason='disarmed',armed=False,state_version=2)
        return event

    # Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per sorveglianza GPS.
    def ingest(self, phase='started'):
        batch = dict(schema_version=1,batch_id=str(uuid4()),device_id=str(self.device.pk),
            lane='events',events=[self.event(phase)])
        ingest_batch(self.device.pk,'events',batch)
        ingest_batch(self.device.pk,'events',batch)
        process_events(now=self.now)

    # Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per sorveglianza GPS.
    def jobs(self):
        return NotificationJob.objects.select_related('target__policy__device','event')

    # Verifica le transizioni in caso di interruzione e successiva ripresa del collegamento.
    def test_single_alarm_and_per_recipient_recovery(self):
        self.ingest(); self.ingest()  # Also a semantic duplicate with a different event ID.
        self.assertEqual(NotificationJob.objects.count(),2)
        self.assertTrue(all(job_allowed(j,self.now) for j in self.jobs()))
        NotificationJob.objects.filter(channel='email').update(status='sent')
        self.ingest('restored')
        recovery = self.jobs().filter(key__endswith=':restored')
        self.assertEqual(recovery.count(),2)
        self.assertTrue(job_allowed(recovery.get(channel='email'),self.now))
        self.assertFalse(job_allowed(recovery.get(channel='telegram'),self.now))
        self.assertFalse(job_allowed(self.jobs().get(channel='telegram',key__endswith=':started'),self.now))

    # Verifica le transizioni in caso di interruzione e successiva ripresa del collegamento.
    def test_offline_backlog_already_recovered_is_history_only(self):
        self.ingest('restored');self.ingest()
        self.assertEqual(EventLog.objects.count(),2)
        self.assertFalse(any(job_allowed(j,self.now) for j in self.jobs()))

    # Verifica il comportamento quando l’operazione viene interrotta o disabilitata e i casi che devono produrre un segnale e quelli che devono restare silenziosi.
    def test_disarm_closure_is_silent_and_cancels_pending_alarm(self):
        self.ingest();self.ingest('closed')
        self.assertEqual(NotificationJob.objects.count(),2)
        self.assertTrue(EventLog.objects.filter(kind='gps_watch_closed').exists())
        self.assertFalse(any(job_allowed(j,self.now) for j in self.jobs()))

    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_current_disarm_or_new_armed_session_prevents_obsolete_messages(self):
        self.ingest()
        for armed, version in [(False,2),(True,3)]:
            Device.objects.filter(pk=self.device.pk).update(armed=armed,state_version=version)
            self.assertFalse(any(job_allowed(j,self.now) for j in self.jobs()))

    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_newer_disarm_history_prevents_delivery_before_snapshot_arrives(self):
        self.ingest()
        from fleet.event_history import record
        record(self.device.pk,'synthetic-disarm','disarmed',self.now,{'state_version':2},self.now)
        self.assertFalse(any(job_allowed(j,self.now) for j in self.jobs()))

    # Verifica la conservazione dei dati e dello stato già registrati e il comportamento quando l’operazione viene interrotta o disabilitata.
    def test_disable_preserves_history_without_enqueuing(self):
        self.policy.gps_watch=False;self.policy.save()
        self.ingest()
        self.assertEqual(EventLog.objects.count(),1)
        self.assertFalse(NotificationJob.objects.exists())

    # Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse e le transizioni in caso di interruzione e successiva ripresa del collegamento.
    def test_contract_rejects_inconsistent_states_and_premature_recovery(self):
        for phase, changes in [('started',{'armed':False}),('started',{'state_version':2}),
            ('started',{'absent_seconds':0}),('restored',{'accuracy_m':50}),
            ('restored',{'last_fix_age_seconds':20}),('closed',{'state_version':1})]:
            event=self.event(phase);event['payload'].update(changes)
            with self.assertRaises(ValidationError):EventAdapter.validate_python(event)

    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_gps_event_location_queries_last_qualified_fix(self):
        self.ingest();event=EventLog.objects.first()
        response=MagicMock();response.__enter__.return_value.read.return_value=b''
        with patch('fleet.event_location.urlopen',return_value=response) as request:
            self.assertIsNone(lookup(event))
        req=request.call_args.args[0]
        self.assertIn(b'accuracy_m > 0 AND accuracy_m <= {accuracy:Float64}',req.data)
        self.assertIn('param_accuracy=20.0',req.full_url)

    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_presence_uses_last_confirmed_state_at_loss(self):
        contact(self.device,self.now)
        contact(self.device,self.now+timedelta(seconds=30))
        evaluate_presence(self.device.pk,self.now+timedelta(seconds=30))
        evaluate_presence(self.device.pk,self.now+timedelta(seconds=119))
        self.assertFalse(EventLog.objects.filter(kind='offline').exists())
        evaluate_presence(self.device.pk,self.now+timedelta(seconds=120))
        event=EventLog.objects.get(kind='offline')
        self.assertEqual(event.details['offline_seconds'],90)
        self.assertTrue(event.details['armed_at_loss'])
        # Brief reconnect with a disarmed snapshot does not change this outage's threshold.
        self.device.armed=False;self.device.state_version=2;self.device.save()
        contact(self.device,self.now+timedelta(seconds=125))
        evaluate_presence(self.device.pk,self.now+timedelta(seconds=126))
        self.assertEqual(EventLog.objects.filter(kind='offline').count(),1)

    # Verifica la conservazione dei dati e dello stato già registrati e la gestione di scadenze, durata e freschezza dei dati.
    def test_disarmed_presence_keeps_three_minute_delay(self):
        self.device.armed=False;self.device.save()
        contact(self.device,self.now);contact(self.device,self.now+timedelta(seconds=30))
        evaluate_presence(self.device.pk,self.now+timedelta(seconds=30))
        evaluate_presence(self.device.pk,self.now+timedelta(seconds=209))
        self.assertFalse(EventLog.objects.exists())
        evaluate_presence(self.device.pk,self.now+timedelta(seconds=210))
        self.assertEqual(EventLog.objects.get().details['offline_seconds'],180)

    # Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per sorveglianza GPS.
    def modern(self, phase='started', reason='degraded', severity='moderate', episode=None, **changes):
        event=self.event(phase)
        event['payload'].update(reason=reason,severity=severity,max_accuracy_m=50,severe_accuracy_m=100,
            severe_seconds=120,movement_max_accuracy_m=20,moderate_cooldown_seconds=3600,
            notify_recovery=True,accuracy_m=30 if phase=='restored' else (150 if reason=='severe' else 70),
            last_fix_age_seconds=0,**changes)
        if episode:event['payload']['episode_id']=str(episode)
        return event

    # Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per sorveglianza GPS.
    def ingest_modern(self,event):
        batch=dict(schema_version=1,batch_id=str(uuid4()),device_id=str(self.device.pk),lane='events',events=[event])
        ingest_batch(self.device.pk,'events',batch);process_events(now=self.now)

    # Verifica i limiti di misura e le transizioni ai valori di soglia e la compatibilità con versioni, schemi o dati precedenti.
    def test_ordered_thresholds_and_severity_are_validated(self):
        EventAdapter.validate_python(self.modern())
        for changes in [dict(severe_accuracy_m=50),dict(max_accuracy_m=0),dict(severe_accuracy_m=1001),
                        dict(severe_seconds=None),dict(severity='severe'),dict(moderate_cooldown_seconds=-1)]:
            event=self.modern();event['payload'].update(changes)
            with self.assertRaises(ValidationError):EventAdapter.validate_python(event)
        with self.assertRaises(ValidationError):EventAdapter.validate_python(self.modern('escalated'))

    # Verifica la compatibilità con versioni, schemi o dati precedenti.
    def test_moderate_cooldown_persists_per_recipient_and_severe_bypasses_it(self):
        self.ingest_modern(self.modern())
        first=self.jobs().get(channel='email')
        NotificationJob.objects.filter(pk=first.pk).update(status='sent',sent_at=self.now)
        other=uuid4();self.ingest_modern(self.modern(episode=other))
        email=self.jobs().get(channel='email',key=f'gps_watch:{other}:started')
        telegram=self.jobs().get(channel='telegram',key=f'gps_watch:{other}:started')
        self.assertFalse(job_allowed(email,self.now))
        self.assertTrue(job_allowed(telegram,self.now))
        self.assertTrue(job_allowed(email,self.now+timedelta(seconds=3600)))
        self.ingest_modern(self.modern('escalated','severe','severe',episode=other))
        severe=self.jobs().get(channel='email',key=f'gps_watch:{other}:escalated')
        self.assertTrue(job_allowed(severe,self.now))
        self.assertFalse(job_allowed(telegram,self.now)) # superseded pending moderate
        self.assertTrue(EventLog.objects.filter(kind='gps_watch_escalated').exists())

    # Verifica le transizioni in caso di interruzione e successiva ripresa del collegamento e i casi che devono produrre un segnale e quelli che devono restare silenziosi.
    def test_recovery_is_silent_for_moderate_and_requires_delivered_severe(self):
        self.ingest_modern(self.modern())
        NotificationJob.objects.update(status='sent',sent_at=self.now)
        self.ingest_modern(self.modern('restored','stable','moderate'))
        self.assertFalse(any(job_allowed(j,self.now) for j in self.jobs().filter(key__endswith=':restored')))
        self.episode=uuid4()
        self.ingest_modern(self.modern('started','severe','severe'))
        NotificationJob.objects.filter(key=f'gps_watch:{self.episode}:started',channel='email').update(status='sent',sent_at=self.now)
        self.ingest_modern(self.modern('restored','stable','severe'))
        recovery=self.jobs().filter(key=f'gps_watch:{self.episode}:restored')
        self.assertTrue(job_allowed(recovery.get(channel='email'),self.now))
        self.assertFalse(job_allowed(recovery.get(channel='telegram'),self.now))
        event=recovery.first().event;event.details['notify_recovery']=False;event.save()
        self.assertFalse(any(job_allowed(j,self.now) for j in self.jobs().filter(key=f'gps_watch:{self.episode}:restored')))

    # Verifica le transizioni in caso di interruzione e successiva ripresa del collegamento.
    def test_backlog_escalation_already_recovered_does_not_send(self):
        self.ingest_modern(self.modern('restored','stable','severe'))
        self.ingest_modern(self.modern('escalated','absent','severe'))
        self.ingest_modern(self.modern())
        self.assertFalse(any(job_allowed(j,self.now) for j in self.jobs()))
        self.assertEqual(EventLog.objects.count(),3)

    # Verifica la conservazione dei dati e dello stato già registrati e la selezione dei risultati e la coerenza di ordine e filtri.
    def test_escalation_renders_templates_and_keeps_strict_location_filter(self):
        self.ingest_modern(self.modern('escalated','severe','severe'))
        event=EventLog.objects.get()
        from fleet.notification_templates import render,context_for
        for channel in ['email','telegram','webpush']:
            subject,body,warning=render(event,channel,self.now)
            self.assertIn('GPS',subject);self.assertIn('gravemente',body);self.assertEqual(warning,'')
        self.assertEqual(context_for(event)['gps_severe_accuracy_m'],100)
        response=MagicMock();response.__enter__.return_value.read.return_value=b''
        with patch('fleet.event_location.urlopen',return_value=response) as request:lookup(event)
        self.assertIn('param_accuracy=20.0',request.call_args.args[0].full_url)
