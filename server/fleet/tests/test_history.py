# Prove di regressione per lo storico degli eventi e il geocoding.
import copy
import tempfile
from pathlib import Path
from datetime import datetime, timedelta, timezone as tz
from uuid import uuid4, UUID
from unittest.mock import patch
from django.test import TestCase, override_settings, Client
from django.contrib.auth import get_user_model
from django.utils import timezone
from fleet.models import Device, EventLog, NotificationJob, NotificationPolicy, NotificationTarget, RemoteCommand, AccessAudit
from fleet.event_history import record
from fleet.history_sync import sync_history
from fleet.notification_templates import render, context_for
from fleet.notifications import process_events, contact, evaluate_presence, enqueue, dispatch_one
from fleet.notification_transport import DeliveryError
from fleet.ingestion import ingest_batch
from export_contracts import EXAMPLES

# Suite di regressione dedicata a storico degli eventi.
class HistoryTests(TestCase):
    # Predispone fixture e stato iniziale isolati per ciascuna prova.
    def setUp(self):
        self.now=timezone.now()
        self.device=Device.objects.create(id=UUID(EXAMPLES['movement_alarm']['device_id']),name='Camper test')
        self.user=get_user_model().objects.create_user(username='history')
        self.url=f'/devices/{self.device.pk}/events/'

    # Crea una riga di storico idempotente per l’identità dell’evento sorgente.
    def record(self,kind='armed',at=None,details=None):
        return record(self.device.pk,str(uuid4()),kind,at or self.now,details)

    # Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata e il comportamento quando l’operazione viene interrotta o disabilitata.
    def test_backfill_is_idempotent_and_never_replays_disabled_events(self):
        event=copy.deepcopy(EXAMPLES['movement_alarm']);event['event_id']=str(uuid4())
        event['observed_at']=self.now.isoformat()
        batch={'schema_version':1,'batch_id':str(uuid4()),'device_id':str(self.device.pk),'lane':'events','events':[event]}
        ingest_batch(self.device.pk,'events',batch)
        self.assertEqual(EventLog.objects.count(),1)
        EventLog.objects.all().delete() # Simulate retained sources before migration.
        RemoteCommand.objects.create(device=self.device,actor=self.user,revision=1,expected_state_version=0,armed=True,
            issued_at=self.now,expires_at=self.now+timedelta(minutes=1),status='applied',result={'status':'applied'})
        AccessAudit.objects.create(device=self.device,actor=self.user,action='grant_created')
        self.assertGreater(sync_history(),0)
        self.assertEqual(sync_history(),0)
        self.assertEqual(EventLog.objects.count(),4)
        process_events()
        self.assertFalse(NotificationJob.objects.exists())

    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_presence_history_without_notifications(self):
        contact(self.device,self.now);contact(self.device,self.now+timedelta(seconds=30))
        evaluate_presence(self.device.pk,self.now+timedelta(seconds=30))
        evaluate_presence(self.device.pk,self.now+timedelta(seconds=210))
        contact(self.device,self.now+timedelta(seconds=230));contact(self.device,self.now+timedelta(seconds=260))
        evaluate_presence(self.device.pk,self.now+timedelta(seconds=260))
        self.assertEqual(set(EventLog.objects.values_list('kind',flat=True)),{'offline','online'})
        self.assertFalse(NotificationJob.objects.exists())

    # Verifica il controllo dei permessi e dell’identità associata all’operazione e il corretto rispetto dei limiti configurati.
    def test_pagination_filters_local_day_auth_csrf_and_detail_escaping(self):
        self.assertEqual(self.client.get(self.url).status_code,302)
        self.client.force_login(self.user)
        # DST change day has 25 hours in Rome.
        at=datetime(2026,10,25,22,59,59,tzinfo=tz.utc)
        event=self.record(at=at,details={'note':'<script>alert(1)</script>'})
        self.record(at=at+timedelta(seconds=1))
        for _ in range(52):self.record('disarmed',at)
        response=self.client.get(self.url,{'from_date':'2026-10-25','to_date':'2026-10-25'})
        self.assertEqual(response.context['page'].paginator.count,53)
        self.assertEqual(len(response.context['page']),50)
        response=self.client.get(self.url,{'from_date':'2026-10-25','to_date':'2026-10-25','kind':'armed'})
        self.assertEqual(response.context['page'].paginator.count,1)
        self.assertEqual(self.client.get(self.url,{'kind':'injected'}).status_code,400)
        self.assertEqual(self.client.get(self.url,{'from_date':'2026-10-26','to_date':'2026-10-25'}).status_code,400)
        detail=self.url+str(event.pk)+'/'
        with patch('fleet.event_location.reverse_geocode') as geo:
            response=self.client.get(detail);geo.assert_not_called()
        self.assertContains(response,'&lt;script&gt;');self.assertNotContains(response,'<script>alert')
        client=Client(enforce_csrf_checks=True);client.force_login(self.user)
        self.assertEqual(client.post(detail,{'action':'address'}).status_code,403)
        other=Device.objects.create(name='Other')
        self.assertEqual(self.client.get(f'/devices/{other.pk}/events/{event.pk}/').status_code,404)

    # Verifica la distinzione fra zero, valore mancante e dato non disponibile.
    def test_templates_channels_optional_zero_coordinates_and_fallback(self):
        event=self.record('movement_started',details={'distance_m':70,'radius_m':50})
        event.latitude=0;event.longitude=0;event.position_at=self.now;event.save()
        self.assertEqual(context_for(event)['coordinates'],'0.000000, 0.000000')
        with tempfile.TemporaryDirectory() as directory,override_settings(NOTIFICATION_TEMPLATE_DIR=directory):
            folder=Path(directory)/'telegram';folder.mkdir()
            path=folder/'movement_started.body.txt'
            path.write_text('{{ event_title }}\n{{ coordinates }}\n{% if has_address %}{{ address }}{% endif %}\n{{ detail_url }}')
            with patch('fleet.event_location.reverse_geocode',return_value=('Indirizzo di prova','resolved')) as geo:
                _,body,warning=render(event,'telegram',allow_geocode=True)
                geo.assert_called_once_with(0,0)
            self.assertIn('Indirizzo di prova',body);self.assertIn('Google Maps',body);self.assertFalse(warning)
            self.assertNotIn('0.000000',render(event,'email')[1])
            path.write_text('{% broken %}')
            _,body,warning=render(event,'telegram')
            self.assertEqual(warning,'custom_template_invalid');self.assertIn('/events/',body)

    # Verifica la conservazione dei dati e dello stato già registrati e l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata.
    def test_rendered_retry_body_is_preserved(self):
        policy=NotificationPolicy.objects.create(device=self.device,enabled=True,activated_at=self.now)
        NotificationTarget.objects.create(policy=policy,channel='email',address='test@example.invalid')
        enqueue(policy,'test','test','Prova','detail',self.now,self.now)
        with patch('fleet.notification_transport.deliver',side_effect=DeliveryError('down',True)):
            dispatch_one(self.now)
        job=NotificationJob.objects.get();body=job.body
        with patch('fleet.notification_templates.render',side_effect=AssertionError('Must not re-render')),patch('fleet.notification_transport.deliver'):
            dispatch_one(job.next_attempt_at)
        job.refresh_from_db();self.assertEqual(job.body,body);self.assertEqual(job.status,'sent')

    # Verifica la conservazione dei dati e dello stato già registrati e la gestione di scadenze, durata e freschezza dei dati.
    def test_template_provision_preserves_current_and_refreshes_defaults(self):
        import importlib.util
        path=Path(__file__).resolve().parents[3]/'scripts/sync_notification_templates.py'
        spec=importlib.util.spec_from_file_location('sync_templates',path);module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory);source=root/'source';(source/'telegram').mkdir(parents=True)
            file=source/'telegram/armed.body.txt';file.write_text('first')
            dest=root/'destination';self.assertEqual(module.sync(source,dest),(1,1))
            current=dest/'current/telegram/armed.body.txt';current.write_text('custom')
            file.write_text('new default');self.assertEqual(module.sync(source,dest),(1,0))
            self.assertEqual(current.read_text(),'custom')
            self.assertEqual((dest/'defaults/telegram/armed.body.txt').read_text(),'new default')
