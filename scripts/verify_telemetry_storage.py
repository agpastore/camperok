# Verifiche operative per la persistenza delle misure energetiche in ClickHouse.
"""Real ClickHouse regression; synthetic data only, explicit local development opt-in."""
import os, sys, copy, json, base64
from pathlib import Path
from uuid import uuid4
from datetime import datetime, timedelta, timezone
from urllib.request import Request,urlopen
ROOT=Path(__file__).resolve().parents[1];sys.path.insert(0,str(ROOT/'server'))
os.environ.setdefault('DJANGO_SETTINGS_MODULE','camperok.test_settings')
import django
django.setup()
from django.conf import settings
from fleet import telemetry as t
from fleet.ingestion import clickhouse_insert
from contracts import DeliveryBatch
from export_contracts import EXAMPLES
if os.getenv('TELEMETRY_DEV_TEST')!='1' or settings.CLICKHOUSE_URL!='http://clickhouse:8123':
    raise SystemExit('Requires explicit local development configuration')
# Interroga ClickHouse locale per controllare i dati persistiti dalla prova.
def query(sql):
    req=Request(settings.CLICKHOUSE_URL+'/',data=sql.encode(),method='POST')
    req.add_header('Authorization','Basic '+base64.b64encode(f'{settings.CLICKHOUSE_USER}:{settings.CLICKHOUSE_PASSWORD}'.encode()).decode())
    with urlopen(req,timeout=15) as r:return r.read()
ddl='\n'.join(x for x in (ROOT/'infra/dev/clickhouse-init.sql').read_text().splitlines() if not x.lstrip().startswith('--'))
for sql in ddl.split(';'):
    if sql.strip():query(sql)
device=str(uuid4());solar=str(uuid4());charger=str(uuid4());bms=str(uuid4());now=datetime.now(timezone.utc)
start=now.replace(hour=8,minute=0,second=0,microsecond=0)-timedelta(days=1)
# Ricava il valore da usare nel passaggio successivo del flusso per eventi del protocollo.
def event(kind,source,seconds,index):
    e=copy.deepcopy(EXAMPLES[kind+'_reading']);e.update(device_id=device,event_id=str(uuid4()),boot_id='synthetic-telemetry',observed_at=(start+timedelta(seconds=seconds)).isoformat())
    e['payload'].update(source_id=source,elapsed_realtime_ns=(index+1)*30_000_000_000)
    return e
events=[]
for i,s in enumerate([0,30,151,181,211,241]):
    e=event('solar',solar,s,i);e['payload']['charge_current']=None if i==3 else i*2
    if i==5:e['boot_id']='synthetic-reboot';e['payload']['elapsed_realtime_ns']=1
    events.append(e)
for i in range(105):events.append(event('charger',charger,i*30,i))
for i in range(105):events.append(event('bms',bms,i*30,i))
batch=copy.deepcopy(EXAMPLES['batch']);batch.update(device_id=device,batch_id=str(uuid4()),events=events)
for offset in range(0,len(events),32):
    batch.update(batch_id=str(uuid4()),events=events[offset:offset+32])
    parsed=DeliveryBatch.model_validate(batch)
    clickhouse_insert(parsed,now-timedelta(seconds=1));clickhouse_insert(parsed,now-timedelta(seconds=1))
first=last=start.date()
h=t.read_history(device,'solar',solar,first,last)
assert h['samples']==6 and len(h['buckets'])==5,h
assert h['buckets'][0]['values']['charge_current']=={'avg':1.,'min':0.,'max':2.,'count':2}
assert len({b['segment'] for b in h['buckets']})==5
assert h['buckets'][2]['values']['charge_current']=={'avg':None,'min':None,'max':None,'count':0}
latest=t.read_latest(device,now)
assert len(latest['sources'])==3 and all(s['freshness']=='stale' for s in latest['sources'])
assert next(s for s in latest['sources'] if s['kind']=='solar')['latest']['values']['charge_current']==10
page=t.read_rows(device,'charger',charger,first,last,now=now)
assert len(page['rows'])==100 and page['next_cursor']
# A delayed observation arriving later must not appear in this pagination snapshot.
e=event('charger',charger,15,110);batch.update(batch_id=str(uuid4()),events=[e]);clickhouse_insert(DeliveryBatch.model_validate(batch),now+timedelta(seconds=1))
p2=t.read_rows(device,'charger',charger,first,last,page['next_cursor'])
assert len(p2['rows'])==5 and not p2['next_cursor']
assert not ({r['event_id'] for r in page['rows']} & {r['event_id'] for r in p2['rows']})
assert t.read_history(device,'solar',solar,first-timedelta(days=1),last-timedelta(days=1))['samples']==0
bh=t.read_history(device,'bms',bms,first,last)
assert bh['samples']==105 and all(b['values']['current']['avg']==-2.5 for b in bh['buckets'])
bp=t.read_rows(device,'bms',bms,first,last,now=now)
assert len(bp['rows'])==100 and bp['rows'][0]['state_label']=='Scarica' and bp['rows'][0]['rssi'] is None
assert bp['rows'][0]['details']['temperatures']==[15.4]
assert len(t.read_rows(device,'bms',bms,first,last,bp['next_cursor'])['rows'])==5
output = ROOT / 'artifacts'
output.mkdir(parents=True, exist_ok=True)
(output/'telemetry-fixture.json').write_text(json.dumps({'device':device,'solar':solar,'charger':charger,'bms':bms,'date':first.isoformat()}))
print('Real ClickHouse: latest, segmented aggregation, gaps/reboot/NULL, zero, retry deduplication, empty dates and 100+5 snapshot pagination passed.')
