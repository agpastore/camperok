# Prove di regressione per le misure SmartSolar.
import copy
import json
import uuid
from unittest.mock import Mock, patch
from urllib.parse import parse_qs, urlparse
from django.test import TestCase
from django.utils import timezone
from pydantic import ValidationError
from contracts import DeliveryBatch, EventAdapter
from export_contracts import EXAMPLES
from fleet.ingestion import ingest_batch, clickhouse_insert, Rejected
from fleet.models import Device, IngestBatch, EventIdentity, OperationalEvent


# Suite di regressione dedicata a telemetria SmartSolar.
class SolarTests(TestCase):
    # Predispone fixture e stato iniziale isolati per ciascuna prova.
    def setUp(self):
        self.device = Device.objects.create(id=EXAMPLES['position']['device_id'], name='Synthetic solar')
        self.batch = copy.deepcopy(EXAMPLES['batch'])
        self.batch['events'].append(copy.deepcopy(EXAMPLES['solar_reading']))

    # Verifica la distinzione fra zero, valore mancante e dato non disponibile.
    def test_contract_nullable_no_secrets_and_lane(self):
        DeliveryBatch.model_validate(self.batch)
        for field, value in [('voltage', float('nan')), ('pv_power', -1), ('advertisement_key', 'secret'), ('mac_address', 'secret')]:
            event = copy.deepcopy(EXAMPLES['solar_reading'])
            event['payload'][field] = value
            with self.assertRaises(ValidationError): EventAdapter.validate_python(event)
        self.batch['lane'] = 'events'
        with self.assertRaises(ValidationError): DeliveryBatch.model_validate(self.batch)

    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_solar_is_durable_telemetry_not_operational_event(self):
        writer = Mock(side_effect=OSError('unavailable'))
        device_id = uuid.UUID(str(self.device.id))
        with self.assertRaises(OSError): ingest_batch(device_id,'telemetry',self.batch,writer)
        self.assertEqual(IngestBatch.objects.get().status,'pending')
        self.assertEqual(OperationalEvent.objects.count(),0)
        writer.side_effect = None
        self.assertEqual(ingest_batch(device_id,'telemetry',self.batch,writer)['status'],'stored')
        ingest_batch(device_id,'telemetry',self.batch,writer)
        self.assertEqual(writer.call_count,2)
        self.assertEqual(EventIdentity.objects.count(),2)
        self.batch['batch_id'] = str(uuid.uuid4())
        self.batch['events'][1]['payload']['pv_power'] += 1
        with self.assertRaises(Rejected): ingest_batch(device_id,'telemetry',self.batch,writer)

    # Verifica la consistenza tra lo stato e le scritture correlate in caso di guasto e il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse.
    @patch('fleet.ingestion.urlopen')
    def test_mixed_batch_routes_to_two_tables_and_partial_failure_retries_identically(self, http):
        response = Mock()
        response.__enter__ = Mock(return_value=response)
        response.__exit__ = Mock(return_value=False)
        http.side_effect = [response,OSError('second insert failed'),response,response]
        batch = DeliveryBatch.model_validate(self.batch)
        created = timezone.now()
        with self.assertRaises(OSError): clickhouse_insert(batch,created)
        clickhouse_insert(batch,created)
        requests = [call.args[0] for call in http.call_args_list]
        queries = [parse_qs(urlparse(r.full_url).query)['query'][0] for r in requests]
        self.assertIn('positions_raw',queries[0]); self.assertIn('solar_raw',queries[1])
        self.assertEqual(requests[0].data,requests[2].data)
        self.assertEqual(requests[1].data,requests[3].data)
        self.assertEqual(json.loads(requests[1].data)['source_id'],EXAMPLES['solar_reading']['payload']['source_id'])
        self.assertNotIn('latitude',json.loads(requests[1].data))
