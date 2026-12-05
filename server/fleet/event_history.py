# Normalizza gli eventi operativi e i comandi nello storico persistente del camper.
"""Persistent, device-scoped event journal; telemetry stays in ClickHouse."""
from datetime import timedelta
from django.utils import timezone
from django.utils.dateparse import parse_datetime
from .models import EventLog

KINDS = {
    'armed': 'Sistema ATTIVO', 'disarmed': 'Sistema NON ATTIVO',
    'movement_started': 'Spostamento rilevato', 'movement_ended': 'Allarme spostamento chiuso',
    'offline': 'Telefono non raggiungibile', 'online': 'Collegamento ripristinato',
    'configuration_changed': 'Configurazione modificata', 'test': 'Prova notifiche',
    'command_requested': 'Comando remoto richiesto', 'command_result': 'Esito comando remoto',
    'access': 'Gestione accessi',
    'phone_power_lost': 'Alimentazione telefono interrotta',
    'phone_power_restored': 'Alimentazione telefono ripristinata',
    'phone_battery_low': 'Batteria telefono bassa',
    'service_battery_low': 'Batteria servizi bassa',
    'gps_watch_started': 'Ricezione GPS insufficiente',
    'gps_watch_severe': 'Ricezione GPS gravemente compromessa',
    'gps_watch_escalated': 'Ricezione GPS gravemente compromessa',
    'gps_watch_restored': 'Sorveglianza GPS ripristinata',
    'gps_watch_closed': 'Avviso GPS chiuso dal disarmo',
}

# Crea una riga di storico idempotente per l’identità dell’evento sorgente.
def record(device_id, key, kind, occurred_at, details=None, recorded_at=None):
    return EventLog.objects.get_or_create(device_id=device_id, source_key=key,
        defaults={'kind':kind,'title':KINDS[kind],'occurred_at':occurred_at,
                  'recorded_at':recorded_at or timezone.now(),'details':details or {}})[0]

# Traduce un evento del telefono nel tipo e nei dettagli da mostrare nello storico.
def operational(event):
    data = event.payload['payload']
    kind = event.kind
    if kind == 'arming_changed': kind = 'armed' if data['armed'] else 'disarmed'
    elif kind == 'movement_alarm': kind = 'movement_' + data['phase']
    elif kind == 'phone_power_alarm':
        kind = {'lost':'phone_power_lost','restored':'phone_power_restored','battery_low':'phone_battery_low'}[data['phase']]
    elif kind == 'gps_watch_alarm':
        kind = 'gps_watch_severe' if data['phase'] == 'started' and data.get('severity') == 'severe' else 'gps_watch_' + data['phase']
    return record(event.identity.device_id,'event:'+event.identity.event_id.hex,kind,
        parse_datetime(event.payload['observed_at']),data,event.recorded_at)

# Registra richiesta ed eventuale esito del comando nello storico del dispositivo.
def command(command):
    record(command.device_id,'command:'+command.pk.hex+':requested','command_requested',command.issued_at,
        {'command_id':str(command.pk),'armed':command.armed,'actor_user_id':str(command.actor_id),
         'revision':command.revision,'expected_state_version':command.expected_state_version})
    if command.status in ('applied','rejected','unconfirmed'):
        record(command.device_id,'command:'+command.pk.hex+':result','command_result',
            command.expires_at if command.status=='unconfirmed' else timezone.now(),
            {'command_id':str(command.pk),'status':command.status,'result':command.result,
             'time_note':'Ora di registrazione dell’esito; l’ora esatta di esecuzione non è trasmessa dal telefono.'})
