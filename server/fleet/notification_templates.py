# Carica e renderizza modelli di avvisi con ripiego sui default e geocoding facoltativo.
"""File-based text templates, independently customizable per event/channel."""
from pathlib import Path
from django.conf import settings
from django.template import Context, Engine
from django.urls import reverse
from django.utils import timezone
from .event_history import KINDS

DEFAULTS=Path(__file__).resolve().parents[1]/'notification_templates/defaults'
ENGINE=Engine(debug=False,autoescape=False)

# Trasforma un evento nel contesto per i modelli, includendo posizione e indirizzo quando disponibili.
def context_for(event, now=None, address=''):
    from .notifications import stamp
    now=now or timezone.now()
    has_position=event.latitude is not None and event.longitude is not None
    delayed=event.kind not in ('offline','online') and (now-event.occurred_at).total_seconds()>60
    return {'event_id':str(event.pk),'event_type':event.kind,'event_title':event.title,'device_name':event.device.display_name,
        'event_time':stamp(event.occurred_at),'received_time':stamp(event.recorded_at),
        'detail_url':settings.PUBLIC_BASE_URL.rstrip('/')+reverse('event-detail',args=[event.device_id,event.pk]),
        'delayed':delayed,'delay_note':'Ricevuto in ritardo: consultare lo stato attuale.' if delayed else '',
        'has_position':has_position,'latitude':f'{event.latitude:.6f}' if has_position else '',
        'longitude':f'{event.longitude:.6f}' if has_position else '',
        'coordinates':f'{event.latitude:.6f}, {event.longitude:.6f}' if has_position else '',
        'position_time':stamp(event.position_at) if event.position_at else '',
        'position_accuracy_m':f'{event.accuracy_m:.0f}' if event.accuracy_m is not None else '',
        'position_note':'Fix GPS associato precedente all’evento; vedere ora e accuratezza.' if has_position else 'Posizione non disponibile',
        'address':address,'has_address':bool(address),'address_attribution':'Google Maps' if address else '',
        'distance_m':event.details.get('distance_m',''),'radius_m':event.details.get('radius_m',''),
        'battery_percent':event.details.get('battery_percent'),
        'threshold_percent':event.details.get('threshold_percent',''),
        'external_power':event.details.get('external_power'),
        'episode_id':event.details.get('episode_id',''),
        'delay_seconds':event.details.get('delay_seconds',''),
        'gps_reason':{'absent':'Nessuna posizione GPS recente.','degraded':'Precisione GPS moderatamente insufficiente.','severe':'Precisione GPS gravemente insufficiente.','acquisition':'Riferimento GPS non acquisito dopo l’attivazione.','stable':'Ricezione GPS nuovamente stabile.','disarmed':'Sistema disattivato.'}.get(event.details.get('reason'),''),
        'gps_last_fix_age_seconds':event.details.get('last_fix_age_seconds'),
        'gps_accuracy_m':event.details.get('accuracy_m'),
        'gps_max_accuracy_m':event.details.get('max_accuracy_m'),
        'gps_severe_accuracy_m':event.details.get('severe_accuracy_m'),
        'gps_severity':event.details.get('severity',''),
        'service_battery_mode':event.details.get('mode','') if event.kind=='service_battery_low' else '',
        'service_battery_voltage':event.details.get('voltage_v') if event.kind=='service_battery_low' else None,
        'service_battery_charge_percent':event.details.get('charge_percent') if event.kind=='service_battery_low' else None,
        'service_battery_threshold_voltage':event.details.get('threshold_voltage_mv',0)/1000 if event.kind=='service_battery_low' else None,
        'service_battery_threshold_percent':event.details.get('threshold_charge_percent') if event.kind=='service_battery_low' else None,
        'origin':event.details.get('origin',''),'state_version':event.details.get('state_version','')}

# Legge il modello personalizzato o quello predefinito, rispettando i limiti di dimensione.
def sources(kind,channel):
    if kind not in KINDS or channel not in ('email','telegram','webpush'):raise ValueError('Unknown template')
    names=[f'{channel}/{kind}.body.txt']
    if channel in ('email','webpush'):names.append(f'{channel}/{kind}.subject.txt')
    result=[]
    for name in names:
        current=Path(settings.NOTIFICATION_TEMPLATE_DIR)/name if settings.NOTIFICATION_TEMPLATE_DIR else None
        path=current if current and current.is_file() else DEFAULTS/name
        if path.stat().st_size>32768:raise ValueError('Template too large')
        result.append(path.read_text())
    return result

# Compone oggetto e corpo, valida il risultato e usa il modello predefinito se la personalizzazione non è valida.
def render(event,channel,now=None,allow_geocode=False):
    warning=''
    try:templates=sources(event.kind,channel)
    except Exception:
        templates=[(DEFAULTS/f'{channel}/{event.kind}.body.txt').read_text()]
        if channel in ('email','webpush'):templates.append((DEFAULTS/f'{channel}/{event.kind}.subject.txt').read_text())
        warning='custom_template_unreadable'
    address=''
    if allow_geocode and event.latitude is not None and any('address' in t for t in templates):
        from .event_location import reverse_geocode
        address,_=reverse_geocode(event.latitude,event.longitude)
    context=context_for(event,now,address)
    # Valuta oggetto e corpo e applica i limiti prima di accodarli all’invio.
    def evaluate(items):
        values=[ENGINE.from_string(t).render(Context(context,autoescape=False)).strip() for t in items]
        body=values[0];subject=values[1] if len(values)>1 else 'CamperOk — '+event.title
        if address and address in body and 'Google Maps' not in body:
            body+='\nIndirizzo: Google Maps'
        if not body or len(body)>4000 or not subject or len(subject)>200 or '\n' in subject or '\r' in subject:
            raise ValueError('Invalid template output')
        return subject,body
    try:subject,body=evaluate(templates)
    except Exception:
        fallback=[(DEFAULTS/f'{channel}/{event.kind}.body.txt').read_text()]
        if channel in ('email','webpush'):fallback.append((DEFAULTS/f'{channel}/{event.kind}.subject.txt').read_text())
        subject,body=evaluate(fallback);warning='custom_template_invalid'
    return subject,body,warning
