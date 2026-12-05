# API per consultare le letture energetiche con filtri, limiti e risposte coerenti agli errori di archivio.
from datetime import date
from uuid import UUID
from django.http import HttpResponse
from ninja import Router
from .models import Device
from . import telemetry
from .routes import date_window, HistoryUnavailable, HistoryTooLarge
from .telemetry_schemas import Kind, TelemetryLatest, TelemetryHistory, TelemetryRows

router=Router(tags=['Telemetrie'])
ERRORS={400:dict,404:dict,413:dict,503:dict}


# Controlla che tipo di sorgente e intervallo corrispondano alle opzioni previste dall’API.
def selection(first,last):
    a,b=date.fromisoformat(first),date.fromisoformat(last)
    if a.isoformat()!=first or b.isoformat()!=last:raise ValueError('Usa date nel formato AAAA-MM-GG.')
    date_window(a,b)
    return a,b


# Convalida il dispositivo e prepara la selezione prima di interrogare l’archivio.
def prepare(response,device_id):
    response['Cache-Control']='private, no-store'
    return Device.objects.filter(pk=device_id,enabled=True).exists()


# Restituisce una fotografia delle misure recenti per la dashboard del dispositivo.
@router.get('/{device_id}/telemetry/latest',response={200:TelemetryLatest,**ERRORS})
def latest(request,response:HttpResponse,device_id:UUID):
    """Latest observation per apparatus, independent of upload order. Poll every 15 s or slower."""
    if not prepare(response,device_id):return 404,{'error':'Dispositivo non disponibile'}
    try:return telemetry.read_latest(device_id)
    except HistoryTooLarge:return 413,{'error':'Troppe sorgenti di telemetria per questa vista.'}
    except HistoryUnavailable:return 503,{'error':'Telemetrie temporaneamente non disponibili. Riprova tra poco.'}


# Espone la serie aggregata da tracciare per una sorgente e un intervallo selezionati.
@router.get('/{device_id}/telemetry/{kind}/{source_id}/history',response={200:TelemetryHistory,**ERRORS})
def history(request,response:HttpResponse,device_id:UUID,kind:Kind,source_id:UUID,from_date:str,to_date:str):
    """Inclusive Europe/Rome dates (1–31 days); segmented averages, never interpolate gaps or NULLs."""
    if not prepare(response,device_id):return 404,{'error':'Dispositivo non disponibile'}
    try:first,last=selection(from_date,to_date)
    except ValueError:return 400,{'error':'Seleziona date valide e un intervallo da 1 a 31 giorni.'}
    try:return telemetry.read_history(device_id,kind,source_id,first,last)
    except HistoryTooLarge:return 413,{'error':'Troppi intervalli per il grafico: riduci il periodo. Nessun risultato parziale mostrato.'}
    except HistoryUnavailable:return 503,{'error':'Storico telemetrie temporaneamente non disponibile. Riprova tra poco.'}


# Espone le letture puntuali di una sorgente con paginazione stabile.
@router.get('/{device_id}/telemetry/{kind}/{source_id}/rows',response={200:TelemetryRows,**ERRORS})
def rows(request,response:HttpResponse,device_id:UUID,kind:Kind,source_id:UUID,from_date:str,to_date:str,cursor:str|None=None):
    """100 raw readings per page, newest first; signed cursor fixes filters and ingestion snapshot for 1 h."""
    if not prepare(response,device_id):return 404,{'error':'Dispositivo non disponibile'}
    try:first,last=selection(from_date,to_date)
    except ValueError:return 400,{'error':'Seleziona date valide e un intervallo da 1 a 31 giorni.'}
    try:return telemetry.read_rows(device_id,kind,source_id,first,last,cursor)
    except ValueError as exc:return 400,{'error':str(exc)}
    except HistoryTooLarge:return 413,{'error':'Pagina troppo estesa: riprova con un periodo più breve.'}
    except HistoryUnavailable:return 503,{'error':'Letture temporaneamente non disponibili. Riprova tra poco.'}
