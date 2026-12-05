# Prova rapida su ambiente di test per la sincronizzazione MQTT e la deduplicazione.
"""Integration against local Mosquitto/MySQL/ClickHouse, synthetic data only.

A fixed, named fixture device/user is reused for repeatable verification. No real
phone is commanded. Coordinates and credentials are never printed.
"""
import json
import queue
import subprocess
import sys
import time
import uuid
from datetime import datetime, timezone, timedelta
from pathlib import Path
import paho.mqtt.client as mqtt
from configure_mqtt_dev import configure, ROOT

DEVICE = str(uuid.uuid5(uuid.NAMESPACE_URL, 'https://camperok.invalid/mqtt-smoke'))
OTHER = str(uuid.uuid5(uuid.NAMESPACE_URL, 'https://camperok.invalid/mqtt-smoke-other'))
COMPOSE = ['docker', 'compose', '--env-file', str(ROOT/'infra/dev/.env'), '-f', str(ROOT/'infra/dev/compose.yaml')]


# Esegue la lettura o scrittura di prova nel container Django locale e interpreta il JSON restituito.
def server(code):
    result = subprocess.run(COMPOSE + ['exec', '-T', 'web', 'python', 'manage.py', 'shell', '--no-imports', '-c', code],
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True)
    return json.loads(result.stdout)


# Attende una risposta che corrisponde al predicato e fallisce al raggiungimento del tempo massimo.
def wait_for(q, predicate, timeout=15):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        try:
            message = q.get(timeout=min(1, max(.01, end-time.monotonic())))
            if predicate(message): return message
        except queue.Empty: pass
    raise AssertionError('Timed out waiting for expected MQTT result')


# Prova rapida su ambiente di test per la sincronizzazione MQTT e la deduplicazione.
def main():
    configure(DEVICE)
    configure(OTHER)
    subprocess.run(COMPOSE + ['up', '-d', 'broker'], check=True)
    subprocess.run(COMPOSE + ['restart', 'broker'], check=True)
    server("from fleet.models import Device; import json; " +
           f"d,_=Device.objects.get_or_create(id='{DEVICE}', defaults={{'name':'[TEST] MQTT sintetico'}}); " +
           "d.enabled=True; d.save(update_fields=['enabled']); print(json.dumps({'ready':True}))")
    clients = json.loads((ROOT/'infra/dev/secrets/mqtt-clients.json').read_text())
    q = queue.Queue()
    acks = queue.Queue()
    connected = queue.Queue()
    c = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id=DEVICE, protocol=mqtt.MQTTv5)
    c.username_pw_set(DEVICE, clients[DEVICE])
    prefix = f'camperok/v1/devices/{DEVICE}/'
    c.on_connect = lambda c,u,f,r,p: connected.put(not r.is_failure)
    c.on_message = lambda c,u,m: q.put((m.topic, json.loads(m.payload)))
    c.on_publish = lambda c,u,mid,r,p: acks.put((mid,r.is_failure))
    c.connect('127.0.0.1',1883,keepalive=20,clean_start=True)
    c.loop_start()
    # Pubblica il messaggio di prova e attende la ricevuta con riferimento coerente.
    def exchange(lane, payload, timeout=35):
        deadline = time.monotonic() + timeout
        reference = payload.get('batch_id') or payload.get('message_id') or payload.get('command_id')
        while time.monotonic() < deadline:
            c.publish(prefix+lane,json.dumps(payload),qos=1)
            try: return wait_for(q,lambda m:m[1].get('reference_id')==reference,timeout=2)[1]
            except AssertionError: pass
        raise AssertionError('No application receipt after retries')

    try:
        assert connected.get(timeout=10)
        c.subscribe([(prefix+'receipts',1),(prefix+'commands',1)])
        # Cross-device writes and forged cloud receipts must be refused by broker ACL.
        for topic in (f'camperok/v1/devices/{OTHER}/state', prefix+'receipts', prefix+'commands'):
            info=c.publish(topic,'{}',qos=1)
            assert wait_for(acks,lambda item:item[0]==info.mid)[1]
        now=datetime.now(timezone.utc)
        event_id=str(uuid.uuid4())
        event={'schema_version':1,'event_id':event_id,'device_id':DEVICE,'boot_id':DEVICE+':test',
               'observed_at':now.isoformat(),'type':'position','payload':{'latitude':45.0,'longitude':9.0,
               'accuracy_m':4.5,'elapsed_realtime_ns':1000000000,'armed':False,'state_version':0,'config_version':1}}
        batch={'schema_version':1,'device_id':DEVICE,'batch_id':str(uuid.uuid4()),'lane':'telemetry','events':[event]}
        for _ in range(2):
            r=exchange('telemetry',batch)
            assert r['status']=='stored', r['status']
        # Verify actual ClickHouse view, not merely a mocked insert function.
        counts=server("import json; from urllib.request import Request,urlopen; from urllib.parse import urlencode; "
            "from django.conf import settings; "
            f"query=\"SELECT count() FROM camperok.positions WHERE device_id='{DEVICE}' AND event_id='{event_id}'\"; "
            "req=Request(settings.CLICKHOUSE_URL+'/?'+urlencode({'query':query})); "
            "req.add_header('X-ClickHouse-User',settings.CLICKHOUSE_USER); req.add_header('X-ClickHouse-Key',settings.CLICKHOUSE_PASSWORD); "
            "print(json.dumps({'positions':int(urlopen(req).read())}))")
        assert counts['positions']==1
        # Simulate process death after the CH write but before the MySQL commit.
        crash_batch=json.loads(json.dumps(batch))
        crash_batch['batch_id']=str(uuid.uuid4())
        crash_batch['events'][0]['event_id']=str(uuid.uuid4())
        crashed=server("from fleet.ingestion import ingest_batch,clickhouse_insert; from fleet.models import IngestBatch; import json; from uuid import UUID\n"
            + f"batch={crash_batch!r}\n"
            + "def crash_after_write(batch,created):\n    clickhouse_insert(batch,created)\n    raise OSError('simulated process death')\n"
            + f"try:\n    ingest_batch(UUID('{DEVICE}'),'telemetry',batch,crash_after_write)\nexcept OSError:\n    pass\n"
            + f"print(json.dumps({{'status':IngestBatch.objects.get(id='{crash_batch['batch_id']}').status}}))")
        assert crashed['status']=='pending'
        assert exchange('telemetry',crash_batch)['status']=='stored'
        duplicate_counts=server("import json; from urllib.request import Request,urlopen; from urllib.parse import urlencode; from django.conf import settings; "
            + f"query=\"SELECT (SELECT count() FROM camperok.positions_raw WHERE device_id='{DEVICE}' AND event_id='{crash_batch['events'][0]['event_id']}'), (SELECT count() FROM camperok.positions WHERE device_id='{DEVICE}' AND event_id='{crash_batch['events'][0]['event_id']}')\"; "
            + "req=Request(settings.CLICKHOUSE_URL+'/?'+urlencode({'query':query})); req.add_header('X-ClickHouse-User',settings.CLICKHOUSE_USER); req.add_header('X-ClickHouse-Key',settings.CLICKHOUSE_PASSWORD); print(json.dumps({'counts':[int(v) for v in urlopen(req).read().split()]}))")
        assert duplicate_counts['counts'][1]==1
        # Urgent event storage remains available while ClickHouse is stopped.
        stopped=False
        outage=json.loads(json.dumps(batch)); outage['batch_id']=str(uuid.uuid4()); outage['events'][0]['event_id']=str(uuid.uuid4())
        try:
            subprocess.run(COMPOSE+['stop','clickhouse'],check=True,stdout=subprocess.DEVNULL)
            stopped=True
            c.publish(prefix+'telemetry',json.dumps(outage),qos=1)
            assert wait_for(q,lambda m:m[1].get('reference_id')==outage['batch_id'])[1]['status']=='retryable_error'
            urgent={'schema_version':1,'device_id':DEVICE,'batch_id':str(uuid.uuid4()),'lane':'events','events':[
                {**event,'event_id':str(uuid.uuid4()),'type':'arming_changed','payload':{'armed':True,'state_version':1,
                'actor_user_id':str(uuid.uuid4()),'pin_credential_id':str(uuid.uuid4()),'origin':'local_pin'}}]}
            c.publish(prefix+'events',json.dumps(urgent),qos=1)
            assert wait_for(q,lambda m:m[1].get('reference_id')==urgent['batch_id'])[1]['status']=='event_recorded'
        finally:
            if stopped: subprocess.run(COMPOSE+['start','clickhouse'],check=True,stdout=subprocess.DEVNULL)
        deadline=time.monotonic()+30
        while time.monotonic()<deadline:
            c.publish(prefix+'telemetry',json.dumps(outage),qos=1)
            if wait_for(q,lambda m:m[1].get('reference_id')==outage['batch_id'])[1]['status']=='stored': break
            time.sleep(1)
        else: raise AssertionError('ClickHouse did not recover')
        # Fresh confirmed state permits a durable remote command.
        base=server(f"from fleet.models import Device; import json; d=Device.objects.get(id='{DEVICE}'); "
                    "print(json.dumps({'version':d.state_version or 0}))")
        state={'schema_version':1,'device_id':DEVICE,'message_id':str(uuid.uuid4()),'session_id':str(uuid.uuid4()),
               'session_started_at':datetime.now(timezone.utc).isoformat(),'sequence':1,'observed_at':datetime.now(timezone.utc).isoformat(),
               'armed':False,'state_version':base['version']+2,'config_version':1,'tracking_active':True,
               'tracking_state_version':base['version']+2,'queue_count':0}
        c.publish(prefix+'state',json.dumps(state),qos=1)
        assert wait_for(q,lambda m:m[1].get('reference_id')==state['message_id'])[1]['status']=='state_recorded'
        command=server("import json; from django.contrib.auth import get_user_model; from fleet.ingestion import create_command; "
            "u,created=get_user_model().objects.get_or_create(username='mqtt-verifica'); "
            "u.set_unusable_password() if created else None; u.save() if created else None; assert not u.has_usable_password(); "
            f"c=create_command('{DEVICE}',u,True,{state['state_version']}); print(json.dumps({{'id':str(c.id)}}))")
        incoming=wait_for(q,lambda m:m[0]==prefix+'commands' and m[1].get('command_id')==command['id'])[1]
        assert incoming['parameters']['armed'] is True
        result={'schema_version':1,'device_id':DEVICE,'command_id':incoming['command_id'],'revision':incoming['revision'],
                'outcome':'applied','reason':'changed','armed':True,'state_version':state['state_version']+1}
        for _ in range(2):
            c.publish(prefix+'command-results',json.dumps(result),qos=1)
            assert wait_for(q,lambda m:m[1].get('reference_id')==incoming['command_id'])[1]['status']=='command_result_recorded'
        persisted=server(f"import json; from fleet.models import RemoteCommand; c=RemoteCommand.objects.get(id='{incoming['command_id']}'); print(json.dumps({{'status':c.status}}))")
        assert persisted['status']=='applied'
        print(json.dumps({'mqtt5_authenticated':True,'acl_cross_device_and_forged_receipts_denied':True,
            'clickhouse_logical_positions_after_retry':1,'mysql_receipt':True,'remote_command_roundtrip':True,
            'result_replay':True,'crash_after_clickhouse_recovered_without_logical_duplicates':True,
            'urgent_event_during_clickhouse_outage':True,'clickhouse_recovery':True},indent=2))
    finally:
        c.disconnect(); c.loop_stop()


if __name__=='__main__': main()
