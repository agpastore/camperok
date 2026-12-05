# Filtri Django per presentare stati, eventi, origini e tempi in italiano.
"""Presentation-only labels: stored codes stay unchanged, users read Italian."""
from django import template
from django.utils import timezone

register = template.Library()

JOB_STATUS = {'pending': 'In coda', 'retry': 'Nuovo tentativo', 'sending': 'In invio', 'sent': 'Inviata',
              'failed': 'Non inviata', 'cancelled': 'Annullata'}
CHANNELS = {'email': 'Email', 'telegram': 'Telegram', 'webpush': 'Push'}
AUDIT = {'device_enrollment_approved': 'Collegamento telefono autorizzato', 'device_credentials_renewed': 'Credenziali telefono rinnovate', 'pin_granted': 'PIN abilitato', 'pin_revoked': 'PIN revocato', 'activation_issued': 'Codice di associazione creato',
         'activation_redeemed': 'PIN associato sul telefono', 'user_created': 'Utente creato', 'user_updated': 'Profilo modificato',
         'user_disabled': 'Utente disabilitato', 'user_deleted': 'Utente eliminato', 'profile_changed': 'Profilo modificato', 'password_changed': 'Password cambiata'}
ORIGINS = {'local_pin': 'PIN sul telefono', 'remote': 'comando dal web'}
COMMAND_STATUS = {'queued': 'Registrato', 'published': 'Inviato, in attesa del telefono', 'applied': 'Applicato',
                  'rejected': 'Rifiutato', 'unconfirmed': 'Scaduto senza conferma: esito incerto'}
ALARM_KINDS = {'movement_started', 'phone_power_lost', 'phone_battery_low', 'service_battery_low', 'gps_watch_started', 'gps_watch_escalated', 'gps_watch_severe', 'offline'}
OK_KINDS = {'disarmed', 'movement_ended', 'online', 'phone_power_restored', 'gps_watch_restored', 'gps_watch_closed'}


# Traduce lo stato interno di un invio nell’etichetta mostrata nella pagina notifiche.
@register.filter
def job_status(value):
    return JOB_STATUS.get(value, value)


# Traduce il canale di notifica nel nome leggibile mostrato all’utente.
@register.filter
def channel(value):
    return CHANNELS.get(value, value)


# Traduce il tipo di operazione di accesso usato nello storico.
@register.filter
def audit_action(value):
    return AUDIT.get(value, value)


# Rende leggibile l’origine locale o remota dell’operazione nello storico.
@register.filter
def origin(value):
    return ORIGINS.get(value, value or 'non indicata')


# Converte l’esito tecnico di un comando remoto nell’etichetta mostrata all’utente.
@register.filter
def command_status(value):
    return COMMAND_STATUS.get(value, value)


# Seleziona lo stile visivo del tipo di evento senza modificarne l’esito.
@register.filter
def event_tone(kind):
    if kind in ALARM_KINDS:
        return 'alarm'
    if kind == 'armed':
        return 'armed'
    return 'ok' if kind in OK_KINDS else 'info'


# Formatta il tempo trascorso dall’evento per la dashboard.
@register.filter
def ago(value):
    """Short relative time, e.g. «3 min fa»; full timestamps stay in title attributes."""
    if not value:
        return ''
    seconds = (timezone.now() - value).total_seconds()
    if seconds < -60:
        return 'nel futuro'
    if seconds < 60:
        return 'adesso'
    if seconds < 3600:
        return f'{int(seconds // 60)} min fa'
    if seconds < 86400:
        return f'{int(seconds // 3600)} h fa'
    days = int(seconds // 86400)
    return 'ieri' if days == 1 else f'{days} giorni fa'
