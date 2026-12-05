# Prove di regressione per gli episodi di allarme spostamento.
import copy
import uuid
from django.test import TestCase
from django.contrib.auth import get_user_model
from pydantic import ValidationError
from contracts import EventAdapter, DeviceStatus
from export_contracts import EXAMPLES
from fleet.models import Device, OperationalEvent
from fleet.ingestion import ingest_batch, Rejected, accept_state


# Suite di regressione dedicata a allarme spostamento.
class MovementTests(TestCase):
    # Predispone fixture e stato iniziale isolati per ciascuna prova.
    def setUp(self):
        self.device = Device.objects.create(id=uuid.UUID(EXAMPLES['movement_alarm']['device_id']), name='Movement test')
        self.event = copy.deepcopy(EXAMPLES['movement_alarm'])

    # Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per allarme spostamento.
    def ingest(self, event=None):
        return ingest_batch(self.device.id, 'events', {'schema_version': 1, 'batch_id': str(uuid.uuid4()),
            'device_id': str(self.device.id), 'lane': 'events', 'events': [event or self.event]},
            writer=lambda *args: self.fail('Movement must not write to ClickHouse'))

    # Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata e l’applicazione della modifica e i suoi effetti sullo stato successivo.
    def test_retry_is_idempotent_and_does_not_change_live_state(self):
        for _ in range(3):
            self.assertEqual(self.ingest()['status'], 'event_recorded')
        self.assertEqual(OperationalEvent.objects.count(), 1)
        self.assertTrue(OperationalEvent.objects.get().rules_pending)
        self.device.refresh_from_db()
        self.assertIsNone(self.device.last_seen_at)
        self.assertIsNone(self.device.armed)
        self.event['payload']['distance_m'] += 1
        with self.assertRaises(Rejected): self.ingest()

    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_end_can_arrive_before_start_and_history_is_explicitly_not_live_state(self):
        end = copy.deepcopy(self.event)
        end['event_id'] = str(uuid.uuid4())
        end['payload'].update(phase='ended', reason='disarmed', state_version=4)
        self.ingest(end)
        self.ingest()
        self.assertEqual(OperationalEvent.objects.count(), 2)
        url = f'/api/v1/devices/{self.device.id}/movement-events'
        self.assertEqual(self.client.get(url).status_code, 401)
        user = get_user_model().objects.create_user(username='movement')
        self.client.force_login(user)
        response = self.client.get(url)
        self.assertEqual(response.status_code, 200)
        self.assertEqual({e['details']['phase'] for e in response.json()}, {'started', 'ended'})
        self.assertEqual(self.client.get(f'/api/v1/devices/{uuid.uuid4()}/movement-events').status_code, 404)
        self.device.enabled = False
        self.device.save()
        self.assertEqual(self.client.get(url).status_code, 404)

    # Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse.
    def test_incoherent_or_unusable_evidence_is_rejected(self):
        for changes in [{'radius_m': 9}, {'accuracy_m': 21}, {'accuracy_m': 0}, {'distance_m': 60},
                        {'state_version': 4}, {'reason': 'disarmed'}, {'phase': 'ended'},
                        {'distance_m': float('nan')}, {'actor_user_id': str(uuid.uuid4())}]:
            event = copy.deepcopy(self.event)
            event['payload'].update(changes)
            with self.assertRaises(ValidationError): EventAdapter.validate_python(event)

    # Verifica la compatibilità con versioni, schemi o dati precedenti e il comportamento quando l’operazione viene interrotta o disabilitata.
    def test_live_protection_is_scoped_to_current_state_and_legacy_clients_clear_it(self):
        from django.utils import timezone
        status = copy.deepcopy(EXAMPLES['state'])
        now = timezone.now().isoformat()
        status.update(observed_at=now, session_started_at=now,
                      movement_status={'phase': 'ready', 'radius_m': 50, 'armed_state_version': 1})
        accept_state(self.device.id, status)
        self.device.refresh_from_db()
        self.assertEqual(self.device.movement_status['phase'], 'ready')
        for changes in [{'armed_state_version': 2}, {'phase': 'off'}, {'radius_m': 0}]:
            bad = copy.deepcopy(status)
            bad['movement_status'].update(changes)
            with self.assertRaises(ValidationError): DeviceStatus.model_validate(bad)
        del status['movement_status']
        status['sequence'] += 1
        accept_state(self.device.id, status)
        self.device.refresh_from_db()
        self.assertIsNone(self.device.movement_status)
