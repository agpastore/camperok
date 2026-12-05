# Abbina agli eventi un fix precedente e interroga il provider di geocoding solo quando richiesto.
"""Associate a historical fix, never the device's current position, with an event."""
import base64
import json
import math
from datetime import datetime, timedelta, timezone as dt_timezone
from urllib.parse import urlencode, urlparse
from urllib.request import Request, urlopen, build_opener, HTTPRedirectHandler
from django.conf import settings
from django.utils import timezone
from .models import EventLog

# Indica che l’archivio delle posizioni non può fornire il risultato richiesto.
class LocationUnavailable(Exception): pass
# Interrompe l’inoltro HTTP per mantenere la richiesta sull’origine configurata.
class NoRedirect(HTTPRedirectHandler):
    # Rifiuta un reindirizzamento del provider e impedisce il riutilizzo della richiesta sulla nuova URL.
    def redirect_request(self,*args,**kwargs): return None

# Cerca il ticket o il dato richiesto fra gli elementi ancora validi per l’operazione.
def lookup(event):
    # Movement must have a nearby preceding fix; offline may only have an old one.
    window = 60 if event.kind.startswith('movement_') else 900
    sql="""SELECT latitude,longitude,accuracy_m,toUnixTimestamp64Milli(observed_at) AS observed_ms
        FROM camperok.positions WHERE device_id={device:UUID}
        AND observed_at <= fromUnixTimestamp64Milli({at:Int64})
        AND observed_at >= fromUnixTimestamp64Milli({start:Int64})
        ORDER BY observed_at DESC,event_id DESC LIMIT 1 FORMAT JSONEachRow"""
    if event.kind.startswith('gps_watch_'):
        sql=sql.replace('ORDER BY observed_at DESC', 'AND accuracy_m > 0 AND accuracy_m <= {accuracy:Float64} ORDER BY observed_at DESC')
    params={'param_device' :str(event.device_id),'param_at':int(event.occurred_at.timestamp()*1000),
        'param_start':int((event.occurred_at-timedelta(seconds=window)).timestamp()*1000),
        'max_execution_time':3,'max_threads':1,'max_memory_usage':67108864,'wait_end_of_query':1}
    if event.kind.startswith('gps_watch_'):
        params['param_accuracy']=float(event.details.get('movement_max_accuracy_m') or event.details['max_accuracy_m'])
    request=Request(settings.CLICKHOUSE_URL+'/?'+urlencode(params),data=sql.encode(),method='POST')
    request.add_header('Authorization','Basic '+base64.b64encode(
        f'{settings.CLICKHOUSE_USER}:{settings.CLICKHOUSE_PASSWORD}'.encode()).decode())
    try:
        with urlopen(request,timeout=4) as r: raw=r.read(4097)
        if len(raw)>4096:raise ValueError()
        rows=[json.loads(line) for line in raw.splitlines() if line]
        if not rows:return None
        p=rows[0];lat=float(p['latitude']);lon=float(p['longitude']);acc=float(p['accuracy_m'])
        if not all(math.isfinite(x) for x in (lat,lon,acc)) or not -90<=lat<=90 or not -180<=lon<=180 or acc<0:raise ValueError()
        return dict(latitude=lat,longitude=lon,accuracy_m=acc,
            position_at=datetime.fromtimestamp(int(p['observed_ms'])/1000,dt_timezone.utc))
    except Exception:raise LocationUnavailable() from None

# Aggiorna lo storico con un fix precedente compatibile con il tempo e il tipo dell’evento.
def enrich(event, now=None):
    now=now or timezone.now()
    if event.latitude is not None:return event
    if event.kind in ('access','command_requested','command_result','test'):
        EventLog.objects.filter(pk=event.pk).update(position_status='not_applicable');return event
    try:
        point=lookup(event)
        status='associated' if point else 'not_found'
    except LocationUnavailable:
        point=None;status='unavailable'
    attempts=event.position_attempts+1
    values=dict(position_status=status,position_attempts=attempts,
        position_next_attempt=now+timedelta(seconds=min(86400,30*2**min(attempts,12))))
    if point:values.update(point)
    EventLog.objects.filter(pk=event.pk,latitude__isnull=True).update(**values)
    event.refresh_from_db();return event

# Risolve un indirizzo a partire da coordinate valide e gestisce timeout, risposta o chiave assente.
def reverse_geocode(latitude,longitude):
    """Transient address: no shared or permanent geocoding cache, no secret URLs logged."""
    if not settings.GOOGLE_GEOCODING_API_KEY:return '', 'not_configured'
    if not all(math.isfinite(v) for v in (latitude,longitude)) or not -90<=latitude<=90 or not -180<=longitude<=180:
        return '', 'invalid_coordinates'
    base=settings.GOOGLE_GEOCODING_URL
    if base!='https://maps.googleapis.com/maps/api/geocode/json':
        parsed=urlparse(base)
        if not (settings.NOTIFICATION_ALLOW_LOCAL_MOCK and parsed.scheme=='http' and parsed.hostname in ('127.0.0.1','localhost','::1')):
            return '', 'invalid_endpoint'
    request=Request(base+'?'+urlencode({'latlng':f'{latitude:.7f},{longitude:.7f}',
        'language':'it','key':settings.GOOGLE_GEOCODING_API_KEY}))
    try:
        with build_opener(NoRedirect).open(request,timeout=4) as r:raw=r.read(131073)
        if len(raw)>131072:raise ValueError()
        data=json.loads(raw)
        if data.get('status')=='ZERO_RESULTS':return '', 'not_found'
        if data.get('status')!='OK':return '', 'provider_unavailable'
        address=data['results'][0]['formatted_address']
        if not isinstance(address,str) or not address or len(address)>1000:raise ValueError()
        return address,'resolved'
    except Exception:return '', 'provider_unavailable'
