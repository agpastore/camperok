# Prove di regressione per la lettura dell’ultima posizione.
import json
from datetime import datetime,timedelta,timezone
from unittest.mock import patch,MagicMock
from uuid import uuid4
from django.test import TestCase,SimpleTestCase
from django.core.cache import cache
from django.contrib.auth import get_user_model
from fleet.models import Device
from fleet.latest_position import read_latest_position
from fleet.routes import HistoryUnavailable


# Suite di regressione dedicata a posizione GPS.
class LatestReaderTests(SimpleTestCase):
    # Predispone fixture e stato iniziale isolati per ciascuna prova.
    def setUp(self):cache.clear()
    # Verifica che il fix più recente sia selezionato per ora osservata, conservando l’accuratezza originale e riusando la cache.
    @patch('fleet.latest_position.urlopen')
    def test_latest_observation_query_and_cache_preserve_low_accuracy(self,open):
        row={'event_id':str(uuid4()),'observed_ms':1700000000000,'received_ms':1700000060000,
             'latitude':45.,'longitude':9.,'accuracy_m':250.}
        open.return_value.__enter__.return_value.read.return_value=json.dumps(row).encode()
        device=uuid4();p=read_latest_position(device)
        self.assertEqual(p['accuracy_m'],250)
        self.assertEqual(p['observed_at'],datetime.fromtimestamp(1700000000,timezone.utc))
        self.assertEqual(read_latest_position(device),p);open.assert_called_once()
        sql=open.call_args.args[0].data.decode()
        self.assertIn('ORDER BY observed_at DESC, event_id DESC LIMIT 1',sql)
    # Distingue una risposta vuota da un errore ClickHouse e verifica che gli errori non finiscano in cache.
    @patch('fleet.latest_position.urlopen')
    def test_empty_distinct_from_failure_and_failures_not_cached(self,open):
        device=uuid4()
        open.return_value.__enter__.return_value.read.return_value=b''
        self.assertIsNone(read_latest_position(device));cache.clear()
        for raw in [b'bad-json',b'x'*4097]:
            open.return_value.__enter__.return_value.read.return_value=raw
            with self.assertRaises(HistoryUnavailable):read_latest_position(device)
        self.assertEqual(open.call_count,3)


# Suite di regressione dedicata a posizione GPS.
class LatestAPITests(TestCase):
    # Predispone fixture e stato iniziale isolati per ciascuna prova.
    def setUp(self):
        self.device=Device.objects.create(name='Latest fixture')
        self.user=get_user_model().objects.create_user(username='latest')
        self.url=f'/api/v1/devices/{self.device.pk}/position'
    # Verifica che occorra un account, che la pagina privata disattivi la cache e che un dispositivo disabilitato risponda 404.
    @patch('fleet.latest_position.read_latest_position')
    def test_auth_disabled_and_private_page(self,reader):
        self.assertEqual(self.client.get(self.url).status_code,401)
        self.client.force_login(self.user)
        page=self.client.get(f'/devices/{self.device.pk}/position/')
        self.assertContains(page,'Dov’è il camper');self.assertIn('no-store',page['Cache-Control'])
        self.device.enabled=False;self.device.save()
        self.assertEqual(self.client.get(self.url).status_code,404);reader.assert_not_called()
    # Verifica che un contatto recente del telefono non rinnovi l’età di una posizione vecchia.
    @patch('fleet.latest_position.read_latest_position')
    def test_old_fix_is_not_made_fresh_by_online_heartbeat(self,reader):
        self.client.force_login(self.user)
        now=datetime.now(timezone.utc)
        self.device.last_seen_at=now;self.device.save()
        reader.return_value={'event_id':uuid4(),'latitude':45.,'longitude':9.,'accuracy_m':200.,
                             'observed_at':now-timedelta(days=2),'received_at':now}
        r=self.client.get(self.url);d=r.json()
        self.assertEqual(r.status_code,200);self.assertTrue(d['device_online'])
        self.assertGreaterEqual(d['age_seconds'],172800);self.assertEqual(d['position']['accuracy_m'],200)
        self.assertIn('no-store',r['Cache-Control'])
    # Verifica che l’assenza di fix sia distinta dall’indisponibilità dell’archivio, che restituisce 503.
    @patch('fleet.latest_position.read_latest_position')
    def test_empty_and_unavailable_are_different(self,reader):
        self.client.force_login(self.user);reader.return_value=None
        d=self.client.get(self.url).json();self.assertIsNone(d['position']);self.assertIsNone(d['age_seconds'])
        reader.side_effect=HistoryUnavailable
        r=self.client.get(self.url);self.assertEqual(r.status_code,503)
        self.assertNotIn('position',r.json());self.assertIn('no-store',r['Cache-Control'])
