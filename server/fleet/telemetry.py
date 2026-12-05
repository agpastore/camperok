# Legge e raggruppa misure energetiche ClickHouse per le viste di riepilogo, grafico e dettaglio.
"""Bounded, read-only energy telemetry. NULL never becomes zero; observation time governs freshness."""
import base64
import json
import math
from datetime import datetime, timezone
from urllib.parse import urlencode
from urllib.request import Request, urlopen
from uuid import UUID
from django.conf import settings
from django.core import signing
from django.core.cache import cache
from .routes import HistoryUnavailable, HistoryTooLarge, date_window

FRESH_SECONDS = 90  # Upload cadence is ~30s; this is cloud freshness, not the Android BLE timeout.
GAP_SECONDS = 90
MAX_BUCKETS = 6000
PAGE_SIZE = 100
MAX_SOURCES = 20
SALT = 'camperok.telemetry.rows.v1'
METRICS = {
    'solar': [('voltage','Tensione batteria','V','voltage'),('charge_current','Corrente di carica','A','current'),
              ('pv_power','Potenza solare','W','power'),('yield_kwh','Produzione odierna','kWh','yield'),
              ('load_current','Corrente uscita carichi','A','current')],
    'charger': [('voltage_1','Tensione uscita 1','V','voltage'),('current_1','Corrente uscita 1','A','current'),
                ('voltage_2','Tensione uscita 2','V','voltage'),('current_2','Corrente uscita 2','A','current'),
                ('voltage_3','Tensione uscita 3','V','voltage'),('current_3','Corrente uscita 3','A','current'),
                ('temperature','Temperatura','°C','temperature'),('ac_current','Corrente ingresso AC','A','ac_current')],
    'bms': [('voltage','Tensione batteria','V','voltage'),('current','Corrente netta','A','current'),
            ('charge_percent','Carica','%','soc'),('remaining_ah','Capacità residua','Ah','capacity'),
            ('capacity_ah','Capacità nominale','Ah','capacity'),('temperature','Temperatura NTC 1','°C','temperature'),
            ('cycles','Cicli','','cycles')],
}
LABELS = {'solar':'SmartSolar · MPPT','charger':'Blue Smart · IP22','bms':'Batteria servizi'}
BMS_LABELS = {'jbd': 'Batteria · Olalitio / JBD', 'litime': 'Batteria · LiTime'}
STATES = {0:'Spento',1:'Bassa potenza',2:'Errore',3:'Bulk',4:'Assorbimento',5:'Mantenimento',6:'Storage',
          7:'Equalizzazione',8:'Alimentatore',9:'Inversione polarità',11:'Ripristino',245:'Avvio',
          246:'Assorbimento ripetuto',247:'Equalizzazione automatica',248:'BatterySafe',252:'Controllo esterno'}


# Restituisce la definizione delle metriche disponibili per il tipo di sorgente.
def metrics(kind):
    return [dict(zip(('key','label','unit','group'),item)) for item in METRICS[kind]]


# Determina le colonne necessarie per le misure principali di una sorgente.
def fields(kind):
    if kind not in METRICS: raise ValueError('Tipo apparato non valido.')
    return [m[0] for m in METRICS[kind]]


# Determina le colonne aggiuntive per il dettaglio delle letture.
def details_fields(kind):
    return ['protocol','temperatures','cell_count','software_version','protection_bits','fet_bits','balance_bits'] if kind=='bms' else []


# Costruisce l’espressione ClickHouse prevista per una metrica già riconosciuta.
def expression(kind,name):
    # BMS has no Victron model/state/error codes. Keep those fields explicitly unavailable.
    if kind=='bms':
        return {'model_id':"CAST(NULL, 'Nullable(UInt16)')",'state':"CAST(NULL, 'Nullable(UInt8)')",
                'error':'protection_bits'}.get(name,name)
    return name


# Trasforma un timestamp in millisecondi nell’ora usata dai record della telemetria.
def at(milliseconds):
    return datetime.fromtimestamp(int(milliseconds)/1000, timezone.utc)


# Formatta un riferimento temporale nel valore esposto dall’API della telemetria.
def stamp(value):
    return value.astimezone(timezone.utc).strftime('%Y-%m-%d %H:%M:%S.%f')[:-3]


# Esegue la query parametrizzata con limiti a righe, dimensione e tempo di esecuzione.
def query(sql, params, limit, max_bytes=12_000_000):
    args={**params,'max_execution_time':5,'max_threads':1,'max_memory_usage':134217728,
          'max_rows_to_read':2_000_000,'wait_end_of_query':1}
    request=Request(settings.CLICKHOUSE_URL+'/?'+urlencode(args),data=sql.encode(),method='POST')
    request.add_header('Authorization','Basic '+base64.b64encode(
        f'{settings.CLICKHOUSE_USER}:{settings.CLICKHOUSE_PASSWORD}'.encode()).decode())
    try:
        with urlopen(request,timeout=8) as response: raw=response.read(max_bytes+1)
        if len(raw)>max_bytes: raise HistoryTooLarge()
        rows=[json.loads(line) for line in raw.splitlines() if line]
        if len(rows)>limit: raise HistoryTooLarge()
        return rows
    except HistoryTooLarge: raise
    except Exception: raise HistoryUnavailable() from None


# Normalizza un valore numerico valido per la risposta preservando zero e assenza.
def number(value):
    if value is None:return None
    result=float(value)
    return result if math.isfinite(result) else None


# Trasforma una riga ClickHouse in un campione coerente con le metriche della sorgente.
def sample(row,kind):
    state=row['state']
    label=STATES.get(state, 'Stato non disponibile' if state is None else f'Stato {state}')
    if kind=='bms':label='Carica' if row['current']>0 else 'Scarica' if row['current']<0 else 'A riposo'
    return {'event_id':str(UUID(row['event_id'])),'observed_at':at(row['observed_ms']),
            'received_at':at(row['received_ms']),'values':{key:number(row[key]) for key in fields(kind)},
            'state':state,'state_label':label,
            'error':row['error'],'rssi':row['rssi'],'details':{key:row[key] for key in details_fields(kind)}}


# Cerca l’ultima lettura di ogni sorgente e calcola la freschezza dei dati disponibili.
def read_latest(device_id,now=None):
    now=now or datetime.now(timezone.utc)
    device=str(UUID(str(device_id)));key='telemetry.latest.v2:'+device
    cached=cache.get(key)
    if cached is None:
        cached=[]
        for kind in METRICS:
            columns=['event_id','observed_at','received_at','model_id','state','error','rssi']+fields(kind)+details_fields(kind)
            select=', '.join(expression(kind,name) for name in columns)
            sql=f'''SELECT toString(source_id) AS source_id,
                argMax(tuple({select}), tuple(observed_at,event_id)) AS latest
                FROM camperok.{kind} WHERE device_id = {{device:UUID}}
                GROUP BY source_id ORDER BY source_id LIMIT {MAX_SOURCES+1} FORMAT JSONEachRow'''
            rows=query(sql,{'param_device':device},MAX_SOURCES,max_bytes=100_000)
            try:
                for row in rows:
                    values=dict(zip(columns,row['latest'],strict=True))
                    values['observed_ms']=datetime.fromisoformat(values.pop('observed_at')).replace(tzinfo=timezone.utc).timestamp()*1000
                    values['received_ms']=datetime.fromisoformat(values.pop('received_at')).replace(tzinfo=timezone.utc).timestamp()*1000
                    label = BMS_LABELS.get(values.get('protocol'), LABELS[kind])
                    cached.append({'kind':kind,'source_id':str(UUID(row['source_id'])),'label':label,
                        'model_id':values['model_id'],'metrics':metrics(kind),'latest':sample(values,kind)})
            except Exception: raise HistoryUnavailable() from None
        cache.set(key,cached,10)
    sources=[]
    for item in cached:
        age=(now-item['latest']['observed_at']).total_seconds()
        sources.append({**item,'age_seconds':age,'freshness':'future' if age < -5 else 'fresh' if age<=FRESH_SECONDS else 'stale'})
    return {'checked_at':now,'fresh_seconds':FRESH_SECONDS,'sources':sources}


# Prepara i parametri della query con dispositivo, sorgente e limiti temporali.
def parameters(device_id,kind,source_id,first,last):
    fields(kind)
    start,end=date_window(first,last)
    return start,end,{'param_device':str(UUID(str(device_id))),'param_source':str(UUID(str(source_id))),
                     'param_start':stamp(start),'param_end':stamp(end)}


# Calcola serie e aggregati della sorgente con risoluzione e limiti adeguati all’intervallo.
def read_history(device_id,kind,source_id,first,last):
    start,end,params=parameters(device_id,kind,source_id,first,last)
    days=(last-first).days+1
    bucket=60 if days==1 else 300 if days<=7 else 1800
    params['param_bucket']=bucket
    names=fields(kind)
    available='tuple('+','.join(f'isNull({name})' for name in names)+')'
    aggregates=',\n'.join(f'avgOrNull({n}) AS {n}_avg, min({n}) AS {n}_min, max({n}) AS {n}_max, count({n}) AS {n}_count' for n in names)
    # Window segmentation precedes aggregation: never bridge restarts, BLE gaps or NULL transitions.
    sql=f'''WITH ordered AS (
        SELECT *, row_number() OVER w AS row_num,
            lagInFrame(observed_at,1,observed_at) OVER w AS previous_at,
            lagInFrame(boot_id,1,boot_id) OVER w AS previous_boot,
            lagInFrame(elapsed_realtime_ns,1,elapsed_realtime_ns) OVER w AS previous_mono,
            lagInFrame({available},1,{available}) OVER w AS previous_available
        FROM camperok.{kind}
        WHERE device_id = {{device:UUID}} AND source_id = {{source:UUID}}
          AND observed_at >= {{start:DateTime64(3, 'UTC')}} AND observed_at < {{end:DateTime64(3, 'UTC')}}
        WINDOW w AS (ORDER BY observed_at,event_id ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW)
    ), marked AS (
        SELECT *, if(row_num=1 OR dateDiff('millisecond',previous_at,observed_at)>{GAP_SECONDS*1000}
            OR boot_id!=previous_boot OR elapsed_realtime_ns<=previous_mono OR {available}!=previous_available,
            1,0) AS split FROM ordered
    ), segmented AS (
        SELECT *, sum(split) OVER (ORDER BY observed_at,event_id ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW) AS segment
        FROM marked
    ) SELECT segment, toUnixTimestamp64Milli(min(observed_at)) AS first_ms,
        toUnixTimestamp64Milli(max(observed_at)) AS last_ms, count() AS samples,
        {aggregates}
        FROM segmented GROUP BY segment,toStartOfInterval(observed_at,INTERVAL {{bucket:UInt32}} SECOND)
        ORDER BY first_ms,segment LIMIT {MAX_BUCKETS+1} FORMAT JSONEachRow'''
    raw=query(sql,params,MAX_BUCKETS)
    try:
        buckets=[{'segment':int(r['segment']),'first_at':at(r['first_ms']),'last_at':at(r['last_ms']),
            'count':int(r['samples']),'values':{n:{'avg':number(r[n+'_avg']),'min':number(r[n+'_min']),
                'max':number(r[n+'_max']),'count':int(r[n+'_count'])} for n in names}} for r in raw]
    except Exception:raise HistoryUnavailable() from None
    return {'kind':kind,'source_id':str(source_id),'from_date':first,'to_date':last,'timezone':'Europe/Rome',
            'start_utc':start,'end_utc_exclusive':end,'bucket_seconds':bucket,'gap_seconds':GAP_SECONDS,
            'samples':sum(b['count'] for b in buckets),'metrics':metrics(kind),'buckets':buckets}


# Restituisce una pagina di letture con cursore legato a sorgente e periodo.
def read_rows(device_id,kind,source_id,first,last,cursor=None,now=None):
    start,end,params=parameters(device_id,kind,source_id,first,last)
    identity=[str(device_id),kind,str(source_id),first.isoformat(),last.isoformat()]
    cutoff=now or datetime.now(timezone.utc); boundary=''
    if cursor:
        try:
            if len(cursor)>2048:raise ValueError()
            data=signing.loads(cursor,salt=SALT,max_age=3600)
            if data['identity']!=identity:raise ValueError()
            cutoff=datetime.fromisoformat(data['snapshot'])
            previous=datetime.fromisoformat(data['observed'])
            if cutoff.utcoffset() is None or previous.utcoffset() is None:raise ValueError()
            params.update(param_before=stamp(previous),param_event=str(UUID(data['event_id'])))
            boundary="AND (observed_at,event_id) < ({before:DateTime64(3, 'UTC')},{event:UUID})"
        except Exception:raise ValueError('Pagina scaduta o non valida: aggiorna la selezione.') from None
    params['param_cutoff']=stamp(cutoff)
    sql=f'''SELECT event_id,toUnixTimestamp64Milli(observed_at) AS observed_ms,
        toUnixTimestamp64Milli(received_at) AS received_ms,{','.join(expression(kind,n)+' AS '+n for n in ['state','error','rssi'])},{','.join(fields(kind)+details_fields(kind))}
        FROM camperok.{kind}
        WHERE device_id = {{device:UUID}} AND source_id = {{source:UUID}}
          AND observed_at >= {{start:DateTime64(3, 'UTC')}} AND observed_at < {{end:DateTime64(3, 'UTC')}}
          AND received_at <= {{cutoff:DateTime64(3, 'UTC')}} {boundary}
        ORDER BY observed_at DESC,event_id DESC LIMIT {PAGE_SIZE+1} FORMAT JSONEachRow'''
    raw=query(sql,params,PAGE_SIZE+1,max_bytes=200_000)
    try:rows=[sample(row,kind) for row in raw[:PAGE_SIZE]]
    except Exception:raise HistoryUnavailable() from None
    token=None
    if len(raw)>PAGE_SIZE:
        last_row=rows[-1]
        token=signing.dumps({'identity':identity,'snapshot':cutoff.isoformat(),'observed':last_row['observed_at'].isoformat(),
                            'event_id':last_row['event_id']},salt=SALT,compress=True)
    return {'rows':rows,'next_cursor':token,'snapshot_at':cutoff}
