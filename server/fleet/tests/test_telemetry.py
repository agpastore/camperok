# Prove di regressione per il riepilogo, i grafici e le righe delle telemetrie energetiche.
import json
from datetime import date,datetime,timedelta,timezone
from unittest.mock import patch
from uuid import uuid4
from django.test import TestCase,SimpleTestCase
from django.core.cache import cache
from django.contrib.auth import get_user_model
from fleet.models import Device
from fleet import telemetry as t
from fleet.routes import HistoryUnavailable,HistoryTooLarge

DAY=date(2026,10,31)
NOW=datetime(2026,10,31,12,tzinfo=timezone.utc)

# Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per misure energetiche.
def raw(offset=0):
    return {'event_id':str(uuid4()),'observed_ms':int((NOW+timedelta(seconds=offset)).timestamp()*1000),
        'received_ms':int(NOW.timestamp()*1000),'state':5,'error':0,'rssi':-60,
        'voltage':14.,'charge_current':0.,'pv_power':0,'yield_kwh':None,'load_current':None}

# Suite di regressione dedicata a misure energetiche.
class TelemetryReaderTests(SimpleTestCase):
    # Predispone fixture e stato iniziale isolati per ciascuna prova.
    def setUp(self):cache.clear()
    # Verifica la conservazione dei dati e dello stato già registrati e la distinzione fra zero, valore mancante e dato non disponibile.
    @patch('fleet.telemetry.query')
    def test_latest_uses_observation_time_and_preserves_null_zero(self,q):
        row=raw(-200)
        observed=(NOW-timedelta(seconds=200)).strftime('%Y-%m-%d %H:%M:%S.%f')[:-3]
        received=NOW.strftime('%Y-%m-%d %H:%M:%S.%f')[:-3]
        q.side_effect=[[{'source_id':str(uuid4()),'latest':[row['event_id'],observed,received,41858,5,0,-60,14.,0.,0,None,None]}],[],[]]
        device=uuid4();a=t.read_latest(device,NOW)
        self.assertEqual(a['sources'][0]['freshness'],'stale');self.assertEqual(a['sources'][0]['age_seconds'],200)
        self.assertEqual(a['sources'][0]['latest']['values']['pv_power'],0)
        self.assertIsNone(a['sources'][0]['latest']['values']['yield_kwh'])
        self.assertEqual(t.read_latest(device,NOW+timedelta(seconds=5))['sources'][0]['age_seconds'],205)
        self.assertEqual(q.call_count,3)
        self.assertIn('argMax(tuple(',q.call_args_list[0].args[0])
    # Verifica la consistenza tra lo stato e le scritture correlate in caso di guasto e il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse.
    @patch('fleet.telemetry.query')
    def test_failed_partial_read_is_not_cached(self,q):
        q.side_effect=[[],HistoryUnavailable,[],[],[]]
        device=uuid4()
        with self.assertRaises(HistoryUnavailable):t.read_latest(device)
        self.assertEqual(t.read_latest(device)['sources'],[]);self.assertEqual(q.call_count,5)
    # Verifica la selezione dei risultati e la coerenza di ordine e filtri.
    @patch('fleet.telemetry.query')
    def test_cursor_binds_filters_and_snapshot_with_keyset(self,q):
        q.return_value=[raw(-i) for i in range(101)]
        device,source=uuid4(),uuid4()
        page=t.read_rows(device,'solar',source,DAY,DAY,now=NOW)
        self.assertEqual(len(page['rows']),100);self.assertTrue(page['next_cursor'])
        q.return_value=[]
        next_page=t.read_rows(device,'solar',source,DAY,DAY,cursor=page['next_cursor'],now=NOW+timedelta(seconds=30))
        self.assertEqual(next_page['snapshot_at'],NOW)
        self.assertIn('(observed_at,event_id) <',q.call_args.args[0])
        self.assertEqual(q.call_args.args[1]['param_cutoff'],t.stamp(NOW))
        for bad in ['bad',page['next_cursor']+'x']:
            with self.assertRaises(ValueError):t.read_rows(device,'solar',source,DAY,DAY,bad)
        with self.assertRaises(ValueError):t.read_rows(uuid4(),'solar',source,DAY,DAY,page['next_cursor'])
        with self.assertRaises(ValueError):t.read_rows(device,'charger',source,DAY,DAY,page['next_cursor'])
    # Verifica il corretto rispetto dei limiti configurati.
    @patch('fleet.telemetry.query',return_value=[])
    def test_history_bounds_and_dst_are_explicit(self,q):
        d=uuid4();s=uuid4()
        for day,hours in [(date(2026,3,29),23),(date(2026,10,25),25)]:
            r=t.read_history(d,'solar',s,day,day)
            self.assertEqual((r['end_utc_exclusive']-r['start_utc']).total_seconds(),hours*3600)
            self.assertEqual(r['samples'],0);self.assertEqual(r['buckets'],[])
            self.assertEqual(r['bucket_seconds'],60)
        self.assertEqual(t.read_history(d,'solar',s,DAY,DAY+timedelta(days=6))['bucket_seconds'],300)
        self.assertEqual(t.read_history(d,'solar',s,DAY,DAY+timedelta(days=30))['bucket_seconds'],1800)
        with self.assertRaises(ValueError):t.read_history(d,'solar',s,DAY,DAY+timedelta(days=31))
        with self.assertRaises(ValueError):t.read_history(d,'solar_raw;DROP',s,DAY,DAY)
    # Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse e il corretto rispetto dei limiti configurati.
    @patch('fleet.telemetry.urlopen')
    def test_query_limits_and_private_error(self,http):
        http.return_value.__enter__.return_value.read.return_value=b'{}\n{}\n'
        with self.assertRaises(HistoryTooLarge):t.query('SELECT',{},1)
        http.return_value.__enter__.return_value.read.return_value=b'broken'
        with self.assertRaises(HistoryUnavailable):t.query('SELECT',{},1)
        http.side_effect=OSError('credentials-must-not-leak')
        with self.assertRaises(HistoryUnavailable) as e:t.query('SELECT',{},1)
        self.assertNotIn('credentials',str(e.exception))
        self.assertIn('max_threads=1',http.call_args.args[0].full_url)
        self.assertEqual(http.call_args.kwargs['timeout'],8)
    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_non_finite_data_does_not_reach_json(self):
        row=raw();row['voltage']=float('nan')
        self.assertIsNone(t.sample(row,'solar')['values']['voltage'])

# Suite di regressione dedicata a misure energetiche.
class TelemetryAPITests(TestCase):
    # Predispone fixture e stato iniziale isolati per ciascuna prova.
    def setUp(self):
        self.device=Device.objects.create(name='Energy fixture');self.source=uuid4()
        self.user=get_user_model().objects.create_user(username='energy')
        self.root=f'/api/v1/devices/{self.device.pk}/telemetry'
        self.latest=self.root+'/latest';self.history=self.root+f'/solar/{self.source}/history';self.rows=self.root+f'/solar/{self.source}/rows'
        self.params={'from_date':str(DAY),'to_date':str(DAY)}
    # Verifica il controllo dei permessi e dell’identità associata all’operazione e il comportamento quando l’operazione viene interrotta o disabilitata.
    @patch('fleet.telemetry.query',return_value=[])
    def test_auth_disabled_and_private_page(self,q):
        for url in (self.latest,self.history,self.rows):self.assertEqual(self.client.get(url,self.params).status_code,401)
        self.client.force_login(self.user)
        page=self.client.get(f'/devices/{self.device.pk}/telemetry/')
        self.assertContains(page,'<h1>Energia</h1>',html=False);self.assertIn('no-store',page['Cache-Control'])
        for url in (self.latest,self.history,self.rows):
            r=self.client.get(url,self.params);self.assertEqual(r.status_code,200);self.assertIn('no-store',r['Cache-Control'])
        self.device.enabled=False;self.device.save();q.reset_mock()
        for url in (self.latest,self.history,self.rows):self.assertEqual(self.client.get(url,self.params).status_code,404)
        q.assert_not_called()
    # Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse e la selezione dei risultati e la coerenza di ordine e filtri.
    @patch('fleet.telemetry.query')
    def test_invalid_filters_never_query(self,q):
        self.client.force_login(self.user)
        for params in [{'from_date':'20261031','to_date':str(DAY)}, {'from_date':str(DAY),'to_date':'2026-10-01'}, {'from_date':'2026-01-01','to_date':str(DAY)}]:
            for url in (self.history,self.rows):self.assertEqual(self.client.get(url,params).status_code,400)
        self.assertEqual(self.client.get(self.rows,{**self.params,'cursor':'bad'}).status_code,400)
        self.assertEqual(self.client.get(self.root+f'/unknown/{self.source}/history',self.params).status_code,422)
        q.assert_not_called()
    # Verifica la consistenza tra lo stato e le scritture correlate in caso di guasto e la distinzione fra zero, valore mancante e dato non disponibile.
    def test_failures_distinct_from_empty_and_no_partial_graph(self):
        self.client.force_login(self.user)
        for exc,status in [(HistoryUnavailable,503),(HistoryTooLarge,413)]:
            with patch('fleet.telemetry.read_history',side_effect=exc):
                r=self.client.get(self.history,self.params)
                self.assertEqual(r.status_code,status);self.assertNotIn('buckets',r.json());self.assertIn('no-store',r['Cache-Control'])
