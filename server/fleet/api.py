# Riunisce le API del cloud per stato, comandi, posizione, percorsi e registrazione del telefono.
from datetime import datetime
from django.http import HttpResponse
from uuid import UUID
from ninja import NinjaAPI, Schema
from ninja.security import django_auth
from .models import Device, RemoteCommand, OperationalEvent
from .route_schemas import HistoryResponse
from .ingestion import create_command, Rejected
from pydantic import StrictBool, StrictInt, Field
from typing import Annotated

api = NinjaAPI(title="CamperOk", version="0.1.0", auth=django_auth, docs_url=None)
from .enrollment_api import router as enrollment_router
api.add_router("/enrollment", enrollment_router)
from .access_api import router as access_router
api.add_router("/device-access", access_router)
from .telemetry_api import router as telemetry_router
api.add_router("/devices", telemetry_router)

# Campi pubblicati dall’API autenticata per ciascun telefono visibile.
class DeviceResponse(Schema):
    id: UUID
    name: str
    armed: bool | None
    state_version: int | None
    last_seen_at: datetime | None
    tracking_active: bool
    tracking_state_version: int | None
    queue_count: int
    movement_status: dict | None
    phone_power_status: dict | None

# Stato richiesto e versione di stato che il gestore ha osservato prima del comando.
class CommandRequest(Schema):
    armed: StrictBool
    expected_state_version: Annotated[StrictInt, Field(ge=0)]

# Identificativi, esito e finestra di validità del comando restituiti al browser.
class CommandResponse(Schema):
    id: UUID
    device_id: UUID
    armed: bool
    status: str
    issued_at: datetime
    expires_at: datetime
    result: dict | None

# Conferma che il processo web risponde, senza interrogare broker o basi dati.
@api.get("/health/live", auth=None)
def live(request):
    """Process liveness only; deliberately not a database/broker readiness claim."""
    return {"status": "alive", "scope": "web_process", "prototype": True}

# Elenca ai gestori autenticati i dispositivi abilitati nell’istanza.
@api.get("/devices", response=list[DeviceResponse])
def devices(request):
    # Every enabled user manages the same installation. There is only one role.
    return Device.objects.filter(enabled=True).order_by("name")

# Accoda un comando con stato desiderato e versione attesa o espone il conflitto al browser.
@api.post("/devices/{device_id}/commands", response={201: CommandResponse, 409: dict, 404: dict})
def set_armed(request, device_id: UUID, payload: CommandRequest):
    try:
        command = create_command(device_id, request.user, payload.armed, payload.expected_state_version)
    except Device.DoesNotExist:
        return 404, {"error": "Dispositivo non disponibile"}
    except Rejected as exc:
        return 409, {"error": str(exc)}
    return 201, command

# Restituisce lo storico recente dei comandi del dispositivo.
@api.get("/devices/{device_id}/commands", response=list[CommandResponse])
def commands(request, device_id: UUID):
    return RemoteCommand.objects.filter(device_id=device_id).order_by("-issued_at")[:10]


# Riga consultabile via API con riferimenti e dettagli di un episodio di spostamento.
class MovementEventResponse(Schema):
    event_id: UUID
    observed_at: datetime
    recorded_at: datetime
    details: dict

# Legge gli episodi di spostamento associati al dispositivo richiesto.
@api.get("/devices/{device_id}/movement-events", response={200: list[MovementEventResponse], 404: dict})
def movement_events(request, device_id: UUID):
    """Latest 20 received movement events, not current protection state; delayed/offline delivery is possible."""
    if not Device.objects.filter(id=device_id, enabled=True).exists():
        return 404, {"error": "Dispositivo non disponibile"}
    events = OperationalEvent.objects.filter(identity__device_id=device_id, kind="movement_alarm").select_related("identity").order_by("-recorded_at", "-pk")[:20]
    return [{"event_id": e.identity.event_id, "observed_at": e.payload["observed_at"],
             "recorded_at": e.recorded_at, "details": e.payload["payload"]} for e in events]


# Convalida le date, consulta le posizioni e restituisce il riepilogo dei tratti o l’errore di archiviazione.
@api.get("/devices/{device_id}/routes", response={200: HistoryResponse, 400: dict, 404: dict, 413: dict, 503: dict})
def route_history(request, response: HttpResponse, device_id: UUID, from_date: str, to_date: str):
    """Inclusive local dates (Europe/Rome), 1–31 days; bounded raw GPS-derived estimate."""
    from datetime import date
    from .routes import date_window, read_positions, summarize, HistoryUnavailable, HistoryTooLarge
    response['Cache-Control'] = 'private, no-store'
    if not Device.objects.filter(pk=device_id, enabled=True).exists():
        return 404, {'error': 'Dispositivo non disponibile'}
    try:
        # ISO calendar dates only; reject ISO week/compact formats.
        first, last = date.fromisoformat(from_date), date.fromisoformat(to_date)
        if first.isoformat()!=from_date or last.isoformat()!=to_date:
            raise ValueError()
        start, end = date_window(first,last)
    except ValueError:
        return 400, {'error': 'Seleziona date valide e un intervallo da 1 a 31 giorni.'}
    try:
        return summarize(read_positions(device_id,start,end),first,last)
    except HistoryTooLarge:
        return 413, {'error': 'Troppe posizioni per una sola richiesta: riduci l’intervallo di date. Nessun totale parziale è stato mostrato.'}
    except HistoryUnavailable:
        return 503, {'error': 'Storico GPS temporaneamente non disponibile. Riprova tra poco.'}


# Ultimo fix osservato dal server, con coordinate, accuratezza e orari di osservazione e ricezione.
class LatestGPSFix(Schema):
    event_id: UUID
    latitude: float
    longitude: float
    accuracy_m: float | None
    observed_at: datetime
    received_at: datetime


# Risposta della posizione live con disponibilità del fix, stato del telefono ed età della misura.
class LatestGPSResponse(Schema):
    position: LatestGPSFix | None
    checked_at: datetime
    age_seconds: float | None
    device_online: bool
    last_seen_at: datetime | None


# Espone l’ultimo fix disponibile e lo stato della sorgente GPS per il dispositivo abilitato.
@api.get('/devices/{device_id}/position', response={200: LatestGPSResponse, 404: dict, 503: dict})
def latest_position(request, response: HttpResponse, device_id: UUID):
    """Last observed fix, possibly old; presence is a separate fact. Poll at most every 5 s."""
    from django.utils import timezone
    from .latest_position import read_latest_position
    from .routes import HistoryUnavailable
    response['Cache-Control']='private, no-store'
    device=Device.objects.filter(pk=device_id,enabled=True).first()
    if device is None:return 404,{'error':'Dispositivo non disponibile'}
    try:position=read_latest_position(device_id)
    except HistoryUnavailable:return 503,{'error':'Ultima posizione temporaneamente non disponibile'}
    now=timezone.now()
    return {'position':position,'checked_at':now,
        'age_seconds':(now-position['observed_at']).total_seconds() if position else None,
        'device_online':device.last_seen_at is not None and 0<=(now-device.last_seen_at).total_seconds()<45,
        'last_seen_at':device.last_seen_at}
