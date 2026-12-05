# Prove di regressione per la ricostruzione dei percorsi GPS.
from datetime import date,datetime,timedelta,timezone
from uuid import uuid4
from unittest.mock import patch
from django.test import TestCase,SimpleTestCase,override_settings
from django.contrib.auth import get_user_model
from fleet.models import Device
from fleet.routes import date_window,summarize,HistoryUnavailable,HistoryTooLarge,read_positions

BASE=datetime(2026,10,24,10,tzinfo=timezone.utc)
DAY=date(2026,10,24)


# Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per ricostruzione dei percorsi.
def point(seconds,lat=45,lon=9,accuracy=5,boot='a',elapsed=None):
    return {'event_id':str(uuid4()),'at':BASE+timedelta(seconds=seconds),'latitude':lat,'longitude':lon,
            'accuracy_m':accuracy,'boot_id':boot,'elapsed_realtime_ns':int((seconds+1000)*1e9) if elapsed is None else elapsed}


# Suite di regressione dedicata a ricostruzione dei percorsi.
class RouteAlgorithmTests(SimpleTestCase):
    # Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata e i limiti di misura e le transizioni ai valori di soglia.
    def test_known_distance_and_duplicates(self):
        a,b=point(0),point(30,lon=9.001)
        data=summarize([b,a,a],DAY,DAY)
        self.assertEqual(data['samples'],2)
        self.assertAlmostEqual(data['distance_m'],78.627,delta=.02)
        self.assertEqual(len(data['segments']),1)
        self.assertEqual(data['days'][0]['covered_seconds'],30)

    # Verifica la distinzione fra zero, valore mancante e dato non disponibile.
    def test_no_data_is_unknown_not_zero_and_single_point_insufficient(self):
        empty=summarize([],DAY,DAY)
        self.assertIsNone(empty['distance_m']);self.assertEqual(empty['days'][0]['status'],'no_data')
        one=summarize([point(0)],DAY,DAY)
        self.assertIsNone(one['distance_m']);self.assertEqual(one['days'][0]['status'],'insufficient')
        self.assertIsNotNone(one['last_usable_position'])

    # Verifica la ricostruzione delle tratte con le posizioni disponibili.
    def test_stationary_noise_is_not_accumulated(self):
        data=summarize([point(n*10,lon=9+(n%2)*.00001,accuracy=15) for n in range(20)],DAY,DAY)
        self.assertEqual(data['distance_m'],0)
        self.assertFalse(data['segments']);self.assertEqual(data['reasons']['below_uncertainty'],19)

    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_poor_fix_breaks_trace_instead_of_bridging(self):
        data=summarize([point(0),point(30,lon=9.001,accuracy=200),point(60,lon=9.002)],DAY,DAY)
        self.assertIsNone(data['distance_m']);self.assertFalse(data['segments'])
        self.assertEqual(data['reasons']['quality'],2)

    # Verifica il ripristino dello stato dopo riavvio o ricreazione e il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse.
    def test_gap_restart_clock_jump_and_invalid_values_break_trace(self):
        cases=[(point(121,lon=9.001),'gap'),(point(30,lon=9.001,boot='b'),'restart'),
               (point(30,lon=9.001,elapsed=1),'clock'),(point(1,lon=10),'jump'),
               (point(30,lon=float('nan')),'quality'),(point(30,accuracy=0),'quality')]
        for b,reason in cases:
            with self.subTest(reason=reason):
                data=summarize([point(0),b],DAY,DAY)
                self.assertIsNone(data['distance_m']);self.assertEqual(data['reasons'][reason],1)

    # Verifica lo stato della finestra e la gestione delle interazioni con la dashboard.
    def test_date_window_handles_both_dst_transitions(self):
        for day,hours in [(date(2026,3,29),23),(date(2026,10,25),25)]:
            a,b=date_window(day,day);self.assertEqual((b-a).total_seconds(),hours*3600)

    # Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse e il corretto rispetto dei limiti configurati.
    def test_invalid_range_and_maximum_days(self):
        with self.assertRaises(ValueError):date_window(DAY,DAY-timedelta(days=1))
        with self.assertRaises(ValueError):date_window(DAY,DAY+timedelta(days=31))
        date_window(DAY,DAY+timedelta(days=30))

    # Verifica i limiti di misura e le transizioni ai valori di soglia e la ricostruzione delle tratte con le posizioni disponibili.
    def test_midnight_distance_split_is_additive_across_periods(self):
        midnight=date_window(DAY,DAY)[1]
        a,b=point(0),point(60,lon=9.001)
        a['at']=midnight-timedelta(seconds=30);b['at']=midnight+timedelta(seconds=30)
        whole=summarize([a,b],DAY,DAY+timedelta(days=1))
        first=summarize([a,b],DAY,DAY);second=summarize([a,b],DAY+timedelta(days=1),DAY+timedelta(days=1))
        self.assertAlmostEqual(first['distance_m'],second['distance_m'],places=3)
        self.assertAlmostEqual(whole['distance_m'],first['distance_m']+second['distance_m'],places=3)
        self.assertEqual(len(whole['segments']),2)
        self.assertEqual(whole['segments'][0]['points'][-1],whole['segments'][1]['points'][0])

    # Verifica la distinzione fra zero, valore mancante e dato non disponibile.
    def test_long_gap_does_not_create_mileage_for_empty_middle_day(self):
        a,b=point(0),point(3*86400,lon=10)
        data=summarize([a,b],DAY,DAY+timedelta(days=3))
        self.assertEqual(data['days'][1]['status'],'no_data')
        self.assertIsNone(data['days'][1]['distance_m'])
        self.assertFalse(data['segments'])

    # Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata e il corretto rispetto dei limiti configurati.
    def test_exclusive_end_does_not_count_boundary_sample_twice(self):
        start,end=date_window(DAY,DAY)
        a=point(0);a['at']=end
        self.assertEqual(summarize([a],DAY,DAY)['samples'],0)
        self.assertEqual(summarize([a],DAY+timedelta(days=1),DAY+timedelta(days=1))['samples'],1)

    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_omission_separates_map_polylines(self):
        data=summarize([point(0),point(30,lon=9.001),point(60,lon=9.00101),point(90,lon=9.002)],DAY,DAY)
        self.assertEqual(len(data['segments']),2)
        self.assertEqual(data['reasons']['below_uncertainty'],1)


# Suite di regressione dedicata a ricostruzione dei percorsi.
class RouteAPITests(TestCase):
    # Predispone fixture e stato iniziale isolati per ciascuna prova.
    def setUp(self):
        self.device=Device.objects.create(name='Route test')
        self.user=get_user_model().objects.create_user(username='routes')
        self.url=f'/api/v1/devices/{self.device.pk}/routes'
        self.query={'from_date':'2026-10-24','to_date':'2026-10-24'}

    # Verifica il controllo dei permessi e dell’identità associata all’operazione e il comportamento quando l’operazione viene interrotta o disabilitata.
    def test_auth_and_disabled_device_do_not_query_history(self):
        with patch('fleet.routes.read_positions') as reader:
            self.assertEqual(self.client.get(self.url,self.query).status_code,401)
            self.client.force_login(self.user)
            self.device.enabled=False;self.device.save()
            self.assertEqual(self.client.get(self.url,self.query).status_code,404)
            reader.assert_not_called()

    # Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse e la selezione dei risultati e la coerenza di ordine e filtri.
    def test_invalid_parameters_do_not_query_history(self):
        self.client.force_login(self.user)
        with patch('fleet.routes.read_positions') as reader:
            for first,last in [('20261024','2026-10-24'),('bad','2026-10-24'),('2026-10-24','2026-10-01'),('2026-01-01','2026-10-24')]:
                self.assertEqual(self.client.get(self.url,{'from_date':first,'to_date':last}).status_code,400)
            reader.assert_not_called()

    # Verifica la consistenza tra lo stato e le scritture correlate in caso di guasto e la distinzione fra zero, valore mancante e dato non disponibile.
    def test_failure_is_not_empty_success_or_partial_total(self):
        self.client.force_login(self.user)
        for exc,status in [(HistoryUnavailable,503),(HistoryTooLarge,413)]:
            with patch('fleet.routes.read_positions',side_effect=exc):
                r=self.client.get(self.url,self.query)
                self.assertEqual(r.status_code,status)
                self.assertNotIn('distance_m',r.json())
                self.assertIn('no-store',r['Cache-Control'])

    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_history_is_private_and_page_uses_browser_key(self):
        self.client.force_login(self.user)
        with patch('fleet.routes.read_positions',return_value=[point(0),point(30,lon=9.001)]):
            r=self.client.get(self.url,self.query)
            self.assertEqual(r.status_code,200);self.assertEqual(r.json()['samples'],2)
            self.assertIn('no-store',r['Cache-Control'])
        with override_settings(GOOGLE_MAPS_WEB_KEY='SYNTHETIC_BROWSER_KEY'):
            page=self.client.get(f'/devices/{self.device.pk}/routes/')
            self.assertContains(page,'SYNTHETIC_BROWSER_KEY');self.assertContains(page,'I tuoi percorsi')
            self.assertIn('no-store',page['Cache-Control'])
