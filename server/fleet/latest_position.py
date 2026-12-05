# Ricava da ClickHouse il fix più recente per la vista posizione live.
"""Latest observed GPS fix, independently of delivery order and device presence."""
import base64
import json
import math
from datetime import datetime, timezone
from urllib.parse import urlencode
from urllib.request import Request, urlopen
from uuid import UUID
from django.conf import settings
from django.core.cache import cache
from .routes import HistoryUnavailable


# Legge e valida l’ultimo fix osservato in ClickHouse per il dispositivo.
def read_latest_position(device_id):
    key='latest-gps:'+str(device_id)
    cached=cache.get(key)
    if cached is not None:
        return cached['position']
    sql="""SELECT toString(event_id) AS event_id,
        toUnixTimestamp64Milli(observed_at) AS observed_ms,
        toUnixTimestamp64Milli(received_at) AS received_ms,
        latitude, longitude, accuracy_m FROM camperok.positions
        WHERE device_id = {device:UUID}
        AND isFinite(latitude) AND latitude BETWEEN -90 AND 90
        AND isFinite(longitude) AND longitude BETWEEN -180 AND 180
        ORDER BY observed_at DESC, event_id DESC LIMIT 1 FORMAT JSONEachRow"""
    params={'param_device':str(UUID(str(device_id))), 'max_execution_time':5,
            'max_threads':1, 'max_memory_usage':134217728, 'wait_end_of_query':1}
    req=Request(settings.CLICKHOUSE_URL+'/?'+urlencode(params), data=sql.encode(),method='POST')
    req.add_header('Authorization','Basic '+base64.b64encode(
        f'{settings.CLICKHOUSE_USER}:{settings.CLICKHOUSE_PASSWORD}'.encode()).decode())
    try:
        with urlopen(req,timeout=8) as response: raw=response.read(4097)
        if len(raw)>4096:raise ValueError()
        rows=[json.loads(line) for line in raw.splitlines() if line]
        if len(rows)>1:raise ValueError()
        result=None
        if rows:
            p=rows[0];lat=float(p['latitude']);lng=float(p['longitude']);acc=float(p['accuracy_m'])
            if not math.isfinite(lat) or not math.isfinite(lng) or not -90<=lat<=90 or not -180<=lng<=180:raise ValueError()
            result={'event_id':str(UUID(p['event_id'])), 'latitude':lat,'longitude':lng,
                'accuracy_m':acc if math.isfinite(acc) and acc>0 else None,
                'observed_at':datetime.fromtimestamp(int(p['observed_ms'])/1000,timezone.utc),
                'received_at':datetime.fromtimestamp(int(p['received_ms'])/1000,timezone.utc)}
        cache.set(key,{'position':result},5)
        return result
    except Exception:
        raise HistoryUnavailable() from None
