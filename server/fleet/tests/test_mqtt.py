# Prove di regressione per la sincronizzazione MQTT e la deduplicazione.
import copy
import uuid
from datetime import timedelta
from unittest.mock import Mock
from django.contrib.auth import get_user_model
from django.test import TestCase, Client
from django.utils import timezone
from fleet.models import Device, IngestBatch, EventIdentity, OperationalEvent, RemoteCommand
from fleet.ingestion import ingest_batch, accept_state, accept_result, create_command, Rejected
from export_contracts import EXAMPLES


# Suite di regressione dedicata a la sincronizzazione MQTT e la deduplicazione.
class MqttTests(TestCase):
    # Predispone fixture e stato iniziale isolati per ciascuna prova.
    def setUp(self):
        self.device = Device.objects.create(id=uuid.UUID(EXAMPLES['position']['device_id']), name='MQTT test')
        self.actor = get_user_model().objects.create_user(username='mqtt-test')
        self.writer = Mock()

    # Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per la sincronizzazione MQTT e la deduplicazione.
    def batch(self, kind='position'):
        return {'schema_version': 1, 'batch_id': str(uuid.uuid4()), 'device_id': str(self.device.id),
                'lane': 'telemetry' if kind == 'position' else 'events', 'events': [copy.deepcopy(EXAMPLES[kind])]}

    # Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per la sincronizzazione MQTT e la deduplicazione.
    def status(self, version=0, armed=False):
        now = timezone.now().isoformat()
        return {'schema_version': 1, 'device_id': str(self.device.id), 'message_id': str(uuid.uuid4()),
                'session_id': str(uuid.uuid4()), 'session_started_at': now, 'sequence': 1, 'observed_at': now,
                'armed': armed, 'state_version': version, 'config_version': 1, 'tracking_active': True,
                'tracking_state_version': version, 'queue_count': 3}

    # Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata.
    def test_batch_retry_and_lost_receipt_do_not_duplicate_logical_work(self):
        batch = self.batch()
        first = ingest_batch(self.device.id, 'telemetry', batch, self.writer)
        second = ingest_batch(self.device.id, 'telemetry', batch, self.writer)
        self.assertEqual(first['status'], 'stored')
        self.assertEqual(second['status'], 'stored')
        self.writer.assert_called_once()
        self.assertEqual(EventIdentity.objects.count(), 1)

    # Verifica la conservazione dei dati e dello stato già registrati e il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse.
    def test_clickhouse_failure_keeps_pending_and_recovers(self):
        batch = self.batch()
        self.writer.side_effect = OSError('simulated failed write')
        with self.assertRaises(OSError):
            ingest_batch(self.device.id, 'telemetry', batch, self.writer)
        self.assertEqual(IngestBatch.objects.get().status, 'pending')
        self.writer.side_effect = None
        self.assertEqual(ingest_batch(self.device.id, 'telemetry', batch, self.writer)['status'], 'stored')
        self.assertEqual(self.writer.call_count, 2)
        self.assertEqual(EventIdentity.objects.count(), 1)

    # Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse.
    def test_conflicting_ids_rejected_before_clickhouse(self):
        batch = self.batch()
        ingest_batch(self.device.id, 'telemetry', batch, self.writer)
        batch['events'][0]['payload']['latitude'] += 1
        with self.assertRaises(Rejected): ingest_batch(self.device.id, 'telemetry', batch, self.writer)
        batch['batch_id'] = str(uuid.uuid4())
        with self.assertRaises(Rejected): ingest_batch(self.device.id, 'telemetry', batch, self.writer)
        self.assertEqual(IngestBatch.objects.count(), 1)
        self.writer.assert_called_once()

    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_urgent_events_do_not_depend_on_clickhouse(self):
        batch = self.batch('arming_changed')
        for _ in range(2):
            self.assertEqual(ingest_batch(self.device.id, 'events', batch, self.writer)['status'], 'event_recorded')
        self.writer.assert_not_called()
        self.assertEqual(OperationalEvent.objects.count(), 1)
        self.assertTrue(OperationalEvent.objects.get().rules_pending)
        self.device.refresh_from_db()
        self.assertIsNone(self.device.armed)  # Historical event is not current state/presence.
        self.assertIsNone(self.device.last_seen_at)

    # Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse.
    def test_cross_device_identity_rejected(self):
        batch = self.batch()
        with self.assertRaises(Rejected): ingest_batch(uuid.uuid4(), 'telemetry', batch, self.writer)
        self.writer.assert_not_called()

    # Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata e il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse.
    def test_state_replay_old_session_and_regression_rejected(self):
        state = self.status(3, True)
        accept_state(self.device.id, state)
        with self.assertRaises(Rejected): accept_state(self.device.id, state)
        state['sequence'] = 2
        state['state_version'] = 2
        with self.assertRaises(Rejected): accept_state(self.device.id, state)
        state['state_version'] = 3
        state['session_id'] = str(uuid.uuid4())
        state['session_started_at'] = (timezone.now() - timedelta(seconds=10)).isoformat()
        with self.assertRaises(Rejected): accept_state(self.device.id, state)
        state['observed_at'] = (timezone.now() - timedelta(minutes=2)).isoformat()
        with self.assertRaises(Rejected): accept_state(self.device.id, state)

    # Verifica l’applicazione della modifica e i suoi effetti sullo stato successivo.
    def test_command_creation_is_durable_and_does_not_change_confirmed_state(self):
        accept_state(self.device.id, self.status())
        command = create_command(self.device.id, self.actor, True, 0)
        self.assertEqual(command.status, 'queued')
        self.assertEqual(command.revision, 1)
        self.device.refresh_from_db()
        self.assertFalse(self.device.armed)
        with self.assertRaises(Rejected): create_command(self.device.id, self.actor, False, 9)
        Device.objects.filter(id=self.device.id).update(last_seen_at=timezone.now()-timedelta(minutes=1))
        with self.assertRaises(Rejected): create_command(self.device.id, self.actor, False, 0)

    # Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata.
    def test_result_replay_does_not_roll_back_newer_state(self):
        accept_state(self.device.id, self.status())
        command = create_command(self.device.id, self.actor, True, 0)
        accept_state(self.device.id, self.status(2, False))
        result = {'schema_version': 1, 'device_id': str(self.device.id), 'command_id': str(command.id),
                  'revision': 1, 'outcome': 'applied', 'reason': 'changed', 'armed': True, 'state_version': 1}
        for _ in range(2):
            self.assertEqual(accept_result(self.device.id, result)['status'], 'command_result_recorded')
        self.device.refresh_from_db()
        self.assertEqual(self.device.state_version, 2)
        self.assertFalse(self.device.armed)
        command.refresh_from_db()
        self.assertEqual(command.status, 'applied')
        result['armed'] = False
        with self.assertRaises(Rejected): accept_result(self.device.id, result)

    # Verifica il controllo dei permessi e dell’identità associata all’operazione.
    def test_command_api_enforces_login_csrf_and_strict_input(self):
        accept_state(self.device.id, self.status())
        client = Client(enforce_csrf_checks=True)
        url = f'/api/v1/devices/{self.device.id}/commands'
        body = {'armed': True, 'expected_state_version': 0}
        self.assertIn(client.post(url, body, content_type='application/json').status_code, (401, 403))
        client.force_login(self.actor)
        self.assertEqual(client.post(url, body, content_type='application/json').status_code, 403)
        client.get('/')
        csrf = client.cookies['csrftoken'].value
        response = client.post(url, body, content_type='application/json', HTTP_X_CSRFTOKEN=csrf)
        self.assertEqual(response.status_code, 201)
        self.assertEqual(response.json()['status'], 'queued')
        body['armed'] = 'false'
        self.assertEqual(client.post(url, body, content_type='application/json', HTTP_X_CSRFTOKEN=csrf).status_code, 422)
        self.assertEqual(RemoteCommand.objects.count(), 1)
