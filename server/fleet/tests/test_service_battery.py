# Prove di regressione per gli allarmi della batteria servizi.
import copy
from datetime import timedelta
from uuid import uuid4
from django.test import TestCase
from django.utils import timezone
from pydantic import ValidationError
from contracts import EventAdapter
from export_contracts import EXAMPLES
from fleet.ingestion import ingest_batch
from fleet.models import Device, NotificationPolicy, NotificationTarget, NotificationJob, EventLog, User
from fleet.notifications import process_events, job_allowed
from fleet.notification_templates import context_for


# Suite di regressione dedicata a allarme della batteria servizi.
class ServiceBatteryTests(TestCase):
    # Predispone fixture e stato iniziale isolati per ciascuna prova.
    def setUp(self):
        self.now=timezone.now()
        self.device=Device.objects.create(name='Synthetic service battery')
        self.policy=NotificationPolicy.objects.create(device=self.device,enabled=True,phone_power=False,
            activated_at=self.now-timedelta(hours=1))
        for channel,address in [('email','test@example.invalid'),('telegram','123')]:
            NotificationTarget.objects.create(policy=self.policy,channel=channel,address=address)

    # Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per allarme della batteria servizi.
    def batch(self,changes=None,observed=None):
        event=copy.deepcopy(EXAMPLES['service_battery_low'])
        event.update(device_id=str(self.device.pk),event_id=str(uuid4()),boot_id=str(self.device.pk)+':1',
            observed_at=(observed or self.now).isoformat())
        event['payload'].update(changes or {})
        return {'schema_version':1,'batch_id':str(uuid4()),'device_id':str(self.device.pk),'lane':'events','events':[event]}

    # Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per allarme della batteria servizi.
    def ingest(self,batch):
        # Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per allarme della batteria servizi.
        def no_telemetry(*args):raise AssertionError('Alarm must remain available without ClickHouse')
        return ingest_batch(self.device.pk,'events',batch,writer=no_telemetry)

    # Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata.
    def test_disarmed_phone_policy_off_does_not_suppress_service_battery_or_duplicate_deliveries(self):
        batch=self.batch();self.ingest(batch);self.ingest(batch)
        retry=copy.deepcopy(batch);retry['batch_id']=str(uuid4());self.ingest(retry)
        process_events(now=self.now);process_events(now=self.now)
        self.assertEqual(EventLog.objects.count(),1);self.assertEqual(NotificationJob.objects.count(),2)
        event=EventLog.objects.get();self.assertEqual(event.kind,'service_battery_low')
        self.assertFalse(event.details['armed'])
        for job in NotificationJob.objects.select_related('target__policy__device'):
            self.assertTrue(job_allowed(job,self.now));self.assertEqual(job.kind,'service_battery')
            self.assertIn('Batteria servizi bassa',job.body);self.assertIn('19%',job.body)
            self.assertIn('/events/',job.body)

    # Verifica la conservazione dei dati e dello stato già registrati e i limiti di misura e le transizioni ai valori di soglia.
    def test_voltage_mode_has_own_threshold_and_preserves_original_offline_time(self):
        observed=self.now-timedelta(minutes=10)
        self.ingest(self.batch({'mode':'voltage','voltage_v':11.8,'charge_percent':80},observed))
        process_events(now=self.now);event=EventLog.objects.get()
        self.assertEqual(event.occurred_at,observed)
        context=context_for(event,self.now)
        self.assertEqual(context['service_battery_threshold_voltage'],12)
        self.assertEqual(context['service_battery_voltage'],11.8)
        self.assertIsNone(context['battery_percent'])
        for job in NotificationJob.objects.all():
            self.assertIn('Tensione',job.body);self.assertIn('V',job.body)
            self.assertIn('Ricevuto in ritardo',job.body);self.assertNotIn('Carica 80',job.body)

    # Verifica la conservazione dei dati e dello stato già registrati.
    def test_separate_preference_preserves_history_and_stops_pending_notifications(self):
        self.ingest(self.batch());process_events(now=self.now)
        self.policy.service_battery=False;self.policy.save()
        job=NotificationJob.objects.select_related('target__policy__device').first()
        self.assertFalse(job_allowed(job,self.now))
        self.ingest(self.batch());process_events(now=self.now)
        self.assertEqual(EventLog.objects.count(),2);self.assertEqual(NotificationJob.objects.count(),2)

    # Verifica la distinzione fra zero, valore mancante e dato non disponibile e i limiti di misura e le transizioni ai valori di soglia.
    def test_invalid_missing_or_above_threshold_measurements_are_rejected(self):
        for changes in [{'mode':'off'},{'source':'phone'},{'charge_percent':None},{'charge_percent':21},
            {'charge_percent':-1},{'charge_percent':float('nan')},{'threshold_charge_percent':0},
            {'mode':'voltage','voltage_v':None},{'mode':'voltage','voltage_v':12.01},
            {'mode':'voltage','voltage_v':0},{'threshold_voltage_mv':999},{'elapsed_realtime_ms':-1}]:
            with self.assertRaises(ValidationError):EventAdapter.validate_python(self.batch(changes)['events'][0])
        for changes in [{'charge_percent':0},{'charge_percent':20},{'mode':'voltage','voltage_v':12.0}]:
            EventAdapter.validate_python(self.batch(changes)['events'][0])

    # Verifica il controllo dei permessi e dell’identità associata all’operazione e la distinzione fra zero, valore mancante e dato non disponibile.
    def test_authenticated_detail_distinguishes_service_and_phone_and_renders_zero_charge(self):
        self.ingest(self.batch({'charge_percent':0}));process_events(now=self.now)
        self.client.force_login(User.objects.create_user(username='service-manager',password='test-only'))
        event=EventLog.objects.get()
        response=self.client.get(f'/devices/{self.device.pk}/events/{event.pk}/')
        self.assertEqual(response.status_code,200)
        self.assertContains(response,'batteria servizi');self.assertContains(response,'0,0%')
