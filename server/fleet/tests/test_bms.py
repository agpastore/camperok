# Prove di regressione per le telemetrie della batteria servizi.
import copy,json,uuid
from unittest.mock import Mock,patch
from django.test import TestCase
from django.utils import timezone
from pydantic import ValidationError
from contracts import DeliveryBatch,EventAdapter
from export_contracts import EXAMPLES
from fleet.ingestion import ingest_batch
from fleet.models import Device,IngestBatch,OperationalEvent
from fleet import telemetry

# Suite di regressione dedicata a letture BMS.
class BmsTests(TestCase):
    # Predispone fixture e stato iniziale isolati per ciascuna prova.
    def setUp(self):
        self.device=Device.objects.create(id=EXAMPLES['position']['device_id'],name='Synthetic BMS')
        self.batch=copy.deepcopy(EXAMPLES['batch'])
        for kind in ('solar_reading','charger_reading','bms_reading'):self.batch['events'].append(copy.deepcopy(EXAMPLES[kind]))
    # Verifica la distinzione fra zero, valore mancante e dato non disponibile e il corretto rispetto dei limiti configurati.
    def test_contract_signed_null_and_bounds(self):
        e=copy.deepcopy(EXAMPLES['bms_reading']);self.assertEqual(EventAdapter.validate_python(e).payload.current,-2.5)
        for key,value in [('charge_percent',101),('current',float('nan')),('cell_count',0),('protection_bits',65536),('temperature',None),('mac_address','secret'),('rssi',128)]:
            bad=copy.deepcopy(e);bad['payload'][key]=value
            with self.assertRaises(ValidationError):EventAdapter.validate_python(bad)
        e['payload'].update(temperature=None,temperatures=[]);EventAdapter.validate_python(e)
        self.batch['lane']='events'
        with self.assertRaises(ValidationError):DeliveryBatch.model_validate(self.batch)
    # Verifica la distinzione fra zero, valore mancante e dato non disponibile e la compatibilità con versioni, schemi o dati precedenti.
    def test_litime_and_legacy_jbd_can_share_a_batch_without_inventing_missing_fields(self):
        e=copy.deepcopy(EXAMPLES['bms_reading'])
        e['event_id']=str(uuid.uuid4())
        e['payload'].update(protocol='litime',source_id=str(uuid.uuid4()),software_version=None,fet_bits=None)
        self.batch['events'].append(e)
        jbd,litime=[x.payload for x in DeliveryBatch.model_validate(self.batch).events if x.type=='bms_reading']
        self.assertEqual(jbd.software_version,102)
        self.assertEqual(litime.protocol,'litime')
        self.assertEqual(litime.current,-2.5)
        self.assertIsNone(litime.software_version)
        self.assertIsNone(litime.fet_bits)
        e['payload']['protocol']='jbd'
        with self.assertRaises(ValidationError):EventAdapter.validate_python(e)
    # Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata e la consistenza tra lo stato e le scritture correlate in caso di guasto.
    @patch('fleet.ingestion.urlopen')
    def test_four_tables_retry_after_bms_failure_never_acknowledges_partial(self,http):
        response=Mock();response.__enter__=Mock(return_value=response);response.__exit__=Mock(return_value=False)
        http.side_effect=[response,response,response,OSError('bms unavailable'),response,response,response,response]
        with self.assertRaises(OSError):ingest_batch(uuid.UUID(str(self.device.id)),'telemetry',self.batch)
        self.assertEqual(IngestBatch.objects.get().status,'pending')
        self.assertEqual(ingest_batch(uuid.UUID(str(self.device.id)),'telemetry',self.batch)['status'],'stored')
        self.assertFalse(OperationalEvent.objects.exists())
        requests=[x.args[0] for x in http.call_args_list]
        for i in range(4):self.assertEqual(requests[i].data,requests[i+4].data)
        self.assertIn('bms_raw',requests[3].full_url)
        self.assertEqual(json.loads(requests[3].data)['current'],-2.5)
    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_web_bms_semantics_no_victron_phase_or_false_signal(self):
        r={**EXAMPLES['bms_reading']['payload'],'event_id':str(uuid.uuid4()),'observed_ms':1000,'received_ms':2000,'state':None,'error':0}
        s=telemetry.sample(r,'bms')
        self.assertEqual(s['state_label'],'Scarica');self.assertIsNone(s['rssi'])
        self.assertEqual(s['details']['temperatures'],[15.4]);self.assertEqual(s['values']['charge_percent'],80)
