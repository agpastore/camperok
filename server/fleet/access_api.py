# API del telefono per attivazione, lettura e conferma delle abilitazioni PIN.
from uuid import UUID
from typing import Annotated
from django.core.exceptions import ValidationError
from django.http import HttpResponse
from ninja import Router, Schema
from ninja.security import HttpBearer
from pydantic import Field, StrictInt, ConfigDict
from .models import Device
from .access import token_hash, policy, acknowledge, redeem_activation


# Autentica le API del telefono con il token di accesso assegnato al singolo dispositivo.
class DeviceAccessAuth(HttpBearer):
    # Confronta il token del dispositivo con l’impronta valida e scarta credenziali revocate o dispositivi disabilitati.
    def authenticate(self, request, token):
        if not 40 <= len(token) <= 128 or not token.isascii():
            return None
        return Device.objects.filter(access_token_hash=token_hash(token), enabled=True).first()


router = Router(auth=DeviceAccessAuth())


# Payload con revisione di accesso e identificativi delle concessioni applicate sul telefono.
class PolicyAck(Schema):
    model_config = ConfigDict(extra="forbid")
    revision: Annotated[StrictInt, Field(ge=0)]
    installed: Annotated[list[UUID], Field(max_length=20)]


# Richiesta di riscatto contenente il codice temporaneo e l’identità della richiesta.
class ActivationRequest(Schema):
    model_config = ConfigDict(extra="forbid")
    # Accept already-issued legacy tickets until their original expiry.
    code: Annotated[str, Field(pattern=r"^(?:[0-9]{8}|[0-9]{12})$")]
    request_id: UUID


# Riscatta per il dispositivo autenticato il codice di attivazione della concessione PIN.
@router.post("/activate", response={200: dict, 403: dict})
def activate_pin(request, payload: ActivationRequest, response: HttpResponse):
    response["Cache-Control"] = "no-store"
    result = redeem_activation(request.auth.id, payload.code, payload.request_id)
    return result if result else (403, {"error": "Codice non valido, scaduto o troppi tentativi. Attendi e riprova."})


# Consegna al dispositivo autenticato la revisione corrente delle abilitazioni PIN.
@router.get("/policy")
def get_policy(request, response: HttpResponse):
    response["Cache-Control"] = "no-store"
    return policy(request.auth.id)


# Registra la conferma di applicazione della revisione e gestisce i conflitti di versione.
@router.post("/ack", response={200: dict, 409: dict})
def ack_policy(request, payload: PolicyAck):
    try:
        acknowledge(request.auth.id, payload.revision, payload.installed)
    except ValidationError:
        return 409, {"error": "policy_changed"}
    return {"status": "recorded"}
