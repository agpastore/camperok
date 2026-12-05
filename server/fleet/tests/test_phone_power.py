# Prove di regressione per lo stato dell’alimentazione del telefono.
import copy
from datetime import timedelta
from uuid import uuid4
from django.test import TestCase
from django.utils import timezone
from pydantic import ValidationError
from contracts import EventAdapter
from export_contracts import EXAMPLES
from fleet.ingestion import ingest_batch
from fleet.models import Device, NotificationPolicy, NotificationTarget, NotificationJob, EventLog
from fleet.notifications import process_events, job_allowed
from fleet.notification_templates import context_for

# Suite di regressione dedicata a alimentazione del telefono.
class PhonePowerTests(TestCase):
    # Predispone fixture e stato iniziale isolati per ciascuna prova.
    def setUp(self):
        self.now=timezone.now();self.device=Device.objects.create(name='Synthetic phone')
        self.policy=NotificationPolicy.objects.create(device=self.device,enabled=True,activated_at=self.now-timedelta(hours=1))
        for channel,address in [('email','test@example.invalid'),('telegram','123')]:
            NotificationTarget.objects.create(policy=self.policy,channel=channel,address=address)
        self.episode=uuid4()
    # Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per alimentazione del telefono.
    def batch(self,phase='lost',percent=65,armed=True,version=1,observed=None):
        event=copy.deepcopy(EXAMPLES['phone_power_alarm'])
        event.update(device_id=str(self.device.pk),event_id=str(uuid4()),boot_id=str(self.device.pk)+':1',
            observed_at=(observed or self.now).isoformat())
        event['payload'].update(episode_id=str(self.episode),phase=phase,battery_percent=percent,
            external_power=phase=='restored',armed=armed,state_version=version)
        return {'schema_version':1,'batch_id':str(uuid4()),'device_id':str(self.device.pk),'lane':'events','events':[event]}
    # Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per alimentazione del telefono.
    def ingest(self,batch):
        # Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per alimentazione del telefono.
        def no_telemetry(*args):raise AssertionError('Operational events must not use ClickHouse')
        return ingest_batch(self.device.pk,'events',batch,writer=no_telemetry)
    # Verifica le transizioni in caso di interruzione e successiva ripresa del collegamento.
    def test_loss_low_and_recovery_are_durable_independent_of_notification_channel(self):
        for b in [self.batch(),self.batch('battery_low',19),self.batch('restored',18,False,2)]:
            self.ingest(b);self.ingest(b)
        process_events(now=self.now)
        self.assertEqual(EventLog.objects.count(),3)
        self.assertEqual(NotificationJob.objects.count(),6)
        self.assertSetEqual(set(EventLog.objects.values_list('kind',flat=True)),{'phone_power_lost','phone_battery_low','phone_power_restored'})
        for job in NotificationJob.objects.select_related('target__policy__device'):
            self.assertTrue(job_allowed(job,self.now));self.assertIn('/events/',job.body)
            self.assertEqual(job.kind,'phone_power')
        low=EventLog.objects.get(kind='phone_battery_low');context=context_for(low,self.now)
        self.assertEqual(context['battery_percent'],19);self.assertEqual(context['threshold_percent'],20)
        self.assertIn('19%',low.notifications.first().body)
    # Verifica la conservazione dei dati e dello stato già registrati e il comportamento quando l’operazione viene interrotta o disabilitata.
    def test_policy_disable_prevents_notifications_but_preserves_history(self):
        self.policy.phone_power=False;self.policy.save()
        self.ingest(self.batch());process_events(now=self.now)
        self.assertEqual(EventLog.objects.count(),1);self.assertFalse(NotificationJob.objects.exists())
    # Verifica la gestione di scadenze, durata e freschezza dei dati e le transizioni in caso di interruzione e successiva ripresa del collegamento.
    def test_batched_offline_events_keep_original_times_and_delay_notice(self):
        observed=self.now-timedelta(minutes=10)
        self.ingest(self.batch(observed=observed));process_events(now=self.now)
        event=EventLog.objects.get();self.assertEqual(event.occurred_at,observed)
        self.assertTrue(all('Ricevuto in ritardo' in j.body for j in NotificationJob.objects.all()))
        self.policy.phone_power=False;self.policy.save()
        self.assertFalse(job_allowed(NotificationJob.objects.select_related('target__policy__device').first(),self.now))
    # Verifica i limiti di misura e le transizioni ai valori di soglia e il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse.
    def test_invalid_phase_state_threshold_or_percent_is_rejected(self):
        for changes in [{'phase':'lost','armed':False},{'phase':'lost','external_power':True},
            {'phase':'restored','external_power':False},{'phase':'battery_low','battery_percent':20},
            {'phase':'battery_low','battery_percent':None},{'threshold_percent':0},{'battery_percent':101},
            {'state_version':0},{'delay_seconds':0}]:
            e=self.batch()['events'][0];e['payload'].update(changes)
            with self.assertRaises(ValidationError):EventAdapter.validate_python(e)
