# Punti di accesso HTTPS usati dal telefono per iniziare, controllare e completare l’associazione.
from uuid import UUID
from typing import Annotated
from django.core.exceptions import ValidationError
from django.http import HttpResponse
from ninja import Router, Schema
from pydantic import ConfigDict, Field
from . import device_enrollment as enrollment
from .models import Device

router=Router(auth=None)
# Riferimento alla richiesta di associazione e segreto noto soltanto al telefono che l’ha creata.
class Ticket(Schema):
    model_config=ConfigDict(extra='forbid')
    request_id: UUID
    request_secret: Annotated[str,Field(pattern=r'^[0-9a-f]{64}$')]
# Messaggio di apertura con identità del dispositivo, richiesta e segreto indipendente dal codice breve.
class Start(Ticket):
    device_id: UUID
# Richiesta finale con credenziale che il telefono ha appena provato.
class Complete(Ticket):
    access_token: Annotated[str,Field(min_length=40,max_length=128,pattern=r'^[A-Za-z0-9_-]+$')]

# Converte il rifiuto della richiesta di associazione nella risposta HTTP prevista dal contratto.
def result(response, operation):
    response['Cache-Control']='no-store'
    try:return operation()
    except (ValidationError, Device.DoesNotExist):return 403, {'error':'Richiesta non valida, scaduta o limite temporaneo raggiunto.'}

# Riceve la richiesta iniziale del telefono e applica i controlli previsti per l’apertura del ticket.
@router.post('/start',response={200:dict,403:dict})
def start(request,payload:Start,response:HttpResponse):
    return result(response,lambda:enrollment.start(payload.request_id,payload.device_id,payload.request_secret,request.META.get('REMOTE_ADDR','unknown')))

# Consegna al telefono autenticato dal segreto del ticket lo stato della registrazione.
@router.post('/status',response={200:dict,403:dict})
def status(request,payload:Ticket,response:HttpResponse):
    return result(response,lambda:enrollment.status(payload.request_id,payload.request_secret))

# Completa l’associazione con i dati di conferma forniti dal telefono.
@router.post('/complete',response={200:dict,403:dict})
def complete(request,payload:Complete,response:HttpResponse):
    return result(response,lambda:enrollment.complete(payload.request_id,payload.request_secret,payload.access_token))
