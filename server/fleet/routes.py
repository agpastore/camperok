# Ricostruisce tratti e distanze da posizioni valide con limiti espliciti di tempo, accuratezza e velocità.
"""Read-only, bounded GPS history. Distances are conservative estimates, not odometer readings."""
import base64
import json
import math
from collections import Counter
from datetime import date, datetime, time, timedelta, timezone
from urllib.parse import urlencode
from urllib.request import Request, urlopen
from uuid import UUID
from zoneinfo import ZoneInfo
from django.conf import settings

TZ = ZoneInfo('Europe/Rome')
ALGORITHM = 'gps-conservative-v1'
MAX_POINTS = 20000
MAX_GAP = 120
MAX_ACCURACY = 50
MAX_SPEED_MPS = 160 / 3.6


# Segnala l’indisponibilità dell’archivio delle posizioni durante una richiesta dello storico.
class HistoryUnavailable(Exception): pass
# Segnala un intervallo che richiederebbe più punti GPS di quelli consentiti.
class HistoryTooLarge(Exception): pass


# Converte due date locali in limiti temporali espliciti da usare nella query.
def date_window(first, last):
    if last < first or (last-first).days >= 31:
        raise ValueError('Seleziona un intervallo da 1 a 31 giorni.')
    start = datetime.combine(first, time.min, TZ).astimezone(timezone.utc)
    end = datetime.combine(last + timedelta(days=1), time.min, TZ).astimezone(timezone.utc)
    return start, end


# Carica le posizioni nella finestra del percorso e applica il limite massimo di righe.
def read_positions(device_id, start, end):
    # Adjacent boundary samples allow clipping valid segments at midnight.
    sql = '''SELECT toString(event_id) AS event_id, toUnixTimestamp64Milli(observed_at) AS timestamp_ms,
        boot_id, elapsed_realtime_ns, latitude, longitude, accuracy_m
        FROM camperok.positions
        WHERE device_id = {device:UUID} AND observed_at >= {start:DateTime64(3, 'UTC')}
          AND observed_at < {end:DateTime64(3, 'UTC')}
        ORDER BY observed_at, event_id LIMIT 20001 FORMAT JSONEachRow'''
    params = {'param_device': str(UUID(str(device_id))),
              'param_start': (start-timedelta(seconds=MAX_GAP)).strftime('%Y-%m-%d %H:%M:%S.%f')[:-3],
              'param_end': (end+timedelta(seconds=MAX_GAP)).strftime('%Y-%m-%d %H:%M:%S.%f')[:-3],
              'max_execution_time': 5, 'max_threads': 1, 'max_memory_usage': 134217728,
              'wait_end_of_query': 1}
    req = Request(settings.CLICKHOUSE_URL+'/?'+urlencode(params), data=sql.encode(), method='POST')
    auth = base64.b64encode(f'{settings.CLICKHOUSE_USER}:{settings.CLICKHOUSE_PASSWORD}'.encode()).decode()
    req.add_header('Authorization', 'Basic '+auth)
    try:
        with urlopen(req, timeout=8) as response:
            raw = response.read(12_000_001)
        if len(raw) > 12_000_000:
            raise HistoryTooLarge()
        rows = [json.loads(line) for line in raw.splitlines() if line]
        if len(rows) > MAX_POINTS:
            raise HistoryTooLarge()
        for row in rows:
            row['at'] = datetime.fromtimestamp(int(row['timestamp_ms'])/1000, timezone.utc)
            row['event_id'] = str(UUID(row['event_id']))
            if not isinstance(row['boot_id'],str): raise ValueError()
            row['elapsed_realtime_ns'] = int(row['elapsed_realtime_ns'])
            for key in ('latitude', 'longitude', 'accuracy_m'):
                row[key] = float(row[key])
        return rows
    except HistoryTooLarge:
        raise
    except Exception:
        # Never expose ClickHouse credentials, query errors or private coordinates.
        raise HistoryUnavailable() from None


# Riconosce i fix con coordinate, tempo e accuratezza adatti a contribuire al percorso.
def usable(p):
    return (all(math.isfinite(p[k]) for k in ('latitude','longitude','accuracy_m'))
            and -90 <= p['latitude'] <= 90 and -180 <= p['longitude'] <= 180
            and 0 < p['accuracy_m'] <= MAX_ACCURACY)


# Calcola la distanza geografica fra due campioni validi.
def distance(a,b):
    lat1,lat2=map(math.radians,(a['latitude'],b['latitude']))
    x=math.sin((lat2-lat1)/2)**2+math.cos(lat1)*math.cos(lat2)*math.sin(math.radians(b['longitude']-a['longitude'])/2)**2
    return 6371008.8 * 2 * math.asin(math.sqrt(min(1,max(0,x))))


# Stima il punto di passaggio al confine del periodo fra due fix compatibili.
def interpolate(a,b,fraction):
    # Short validated segments only; normalize longitude across the dateline.
    delta=(b['longitude']-a['longitude']+180)%360-180
    return [a['latitude']+(b['latitude']-a['latitude'])*fraction,
            (a['longitude']+delta*fraction+180)%360-180]


# Divide posizioni e distanze per intervalli plausibili e segnala le lacune del percorso.
def summarize(rows, first, last):
    start,end=date_window(first,last)
    # FINAL deduplicates physical retries; also guard readers/fixtures by identity.
    unique={p['event_id']:p for p in rows}
    points=sorted(unique.values(),key=lambda p:(p['at'],p['event_id']))
    days={}
    day=first
    while day<=last:
        days[day.isoformat()]={'date':day.isoformat(),'samples':0,'usable_samples':0,'distance_m':0.0,
            'covered_seconds':0.0,'first_at':None,'last_at':None,'excluded_pairs':0,'suppressed_pairs':0}
        day+=timedelta(days=1)
    inside=[p for p in points if start<=p['at']<end]
    for p in inside:
        d=days[p['at'].astimezone(TZ).date().isoformat()]
        d['samples']+=1
        d['usable_samples']+=int(usable(p))
        d['first_at']=d['first_at'] or p['at'].isoformat()
        d['last_at']=p['at'].isoformat()
    fragments=[]; reasons=Counter(); valid_pairs=0
    for a,b in zip(points,points[1:]):
        left,right=max(a['at'],start),min(b['at'],end)
        if right<=left:
            continue
        dt=(b['at']-a['at']).total_seconds()
        mono=(b['elapsed_realtime_ns']-a['elapsed_realtime_ns'])/1e9
        why=None
        if not usable(a) or not usable(b): why='quality'
        elif a['boot_id']!=b['boot_id']: why='restart'
        elif dt<=0 or mono<=0 or abs(dt-mono)>max(2,dt*.05): why='clock'
        elif dt>MAX_GAP: why='gap'
        meters=distance(a,b) if why is None else 0
        if why is None and meters/dt>MAX_SPEED_MPS: why='jump'
        suppressed=why is None and meters<=max(5,(a['accuracy_m']+b['accuracy_m'])/2)
        if why: reasons[why]+=1
        elif suppressed: reasons['below_uncertainty']+=1
        else: valid_pairs+=1
        # Attribute clipped duration/distance by local day, including DST days.
        cursor=left
        while cursor<right:
            local_day=cursor.astimezone(TZ).date()
            midnight=datetime.combine(local_day+timedelta(days=1),time.min,TZ).astimezone(timezone.utc)
            stop=min(right,midnight); duration=(stop-cursor).total_seconds()
            d=days[local_day.isoformat()]
            if why: d['excluded_pairs']+=1
            else:
                d['covered_seconds']+=duration
                if suppressed: d['suppressed_pairs']+=1
                else:
                    length=meters*duration/dt; d['distance_m']+=length
                    path=[interpolate(a,b,(cursor-a['at']).total_seconds()/dt),interpolate(a,b,(stop-a['at']).total_seconds()/dt)]
                    # Merge only genuinely adjacent accepted edges. Never bridge omissions.
                    if fragments and fragments[-1]['date']==d['date'] and fragments[-1]['end_at']==cursor.isoformat() and fragments[-1]['points'][-1]==path[0]:
                        fragments[-1]['points'].append(path[1]); fragments[-1]['end_at']=stop.isoformat()
                        fragments[-1]['distance_m']+=length
                    else:
                        fragments.append({'date':d['date'],'start_at':cursor.isoformat(),'end_at':stop.isoformat(),
                                          'points':path,'distance_m':length})
            cursor=stop
    for d in days.values():
        d['distance_m']=round(d['distance_m'],3) if d['covered_seconds'] else None
        d['covered_seconds']=round(d['covered_seconds'],3)
        d['status']='no_data' if d['samples']==0 and not d['covered_seconds'] else ('insufficient' if not d['covered_seconds'] else 'partial')
    usable_inside=[p for p in inside if usable(p)]
    last_point=usable_inside[-1] if usable_inside else None
    values=[d['distance_m'] for d in days.values() if d['distance_m'] is not None]
    return {'algorithm':ALGORITHM,'timezone':'Europe/Rome','from_date':first.isoformat(),'to_date':last.isoformat(),
        'start_utc':start.isoformat(),'end_utc_exclusive':end.isoformat(),
        'distance_m':round(sum(values),3) if values else None,'samples':len(inside),'usable_samples':len(usable_inside),
        'accepted_pairs':valid_pairs,'reasons':dict(reasons),'days':list(days.values()),'segments':fragments,
        'last_usable_position':({'lat':last_point['latitude'],'lng':last_point['longitude'],'accuracy_m':last_point['accuracy_m'],
                                'observed_at':last_point['at'].isoformat()} if last_point else None),
        'limits':{'max_accuracy_m':MAX_ACCURACY,'max_gap_seconds':MAX_GAP,'max_speed_kmh':160,'max_points':MAX_POINTS},
        'notice':'Stima GPS parziale, non lettura del contachilometri. Tratti mancanti, imprecisi e movimenti sotto la soglia di incertezza non vengono sommati.'}
