# Convalida i messaggi MQTT e coordina persistenza, deduplicazione, ricevute e comandi remoti.
"""Application receipts are emitted only after durable storage, never on PUBACK."""
import base64
import hashlib
import json
from datetime import timedelta
from urllib.parse import urlencode
from urllib.request import Request, urlopen

from django.conf import settings
from django.db import transaction
from django.utils import timezone
from contracts import DeliveryBatch, DeviceStatus, CommandResult, Receipt
from .models import Device, IngestBatch, EventIdentity, OperationalEvent, RemoteCommand


# Rappresenta un rifiuto definitivo di un messaggio del telefono con motivo applicativo.
class Rejected(ValueError):
    pass


# Calcola l’impronta per confrontare il contenuto canonico durante una riconsegna.
def digest(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode()).hexdigest()


# Costruisce la ricevuta applicativa con riferimento, esito e ora server.
def receipt(device_id, reference_id, status, reason=""):
    return Receipt(device_id=device_id, reference_id=reference_id, status=status,
                   reason=reason, server_time=timezone.now()).model_dump(mode="json")


# Scrive le righe validate nella tabella ClickHouse prevista usando il formato d’ingestione.
def clickhouse_insert(batch, created_at):
    # Each table can commit independently. Identical event identities and the
    # original received_at/version make retry after a partial write idempotent.
    for kind, table in (("position", "positions_raw"), ("solar_reading", "solar_raw"), ("charger_reading", "charger_raw"), ("bms_reading", "bms_raw")):
        rows = []
        for event in batch.events:
            if event.type != kind:
                continue
            rows.append({**event.payload.model_dump(mode="json"), "device_id": str(batch.device_id),
                         "event_id": str(event.event_id), "boot_id": event.boot_id,
                         "observed_at": event.observed_at.strftime("%Y-%m-%d %H:%M:%S.%f")[:-3],
                         "received_at": created_at.strftime("%Y-%m-%d %H:%M:%S.%f")[:-3],
                         "ingest_version": int(created_at.timestamp() * 1_000_000)})
        if not rows:
            continue
        params = urlencode({"query": f"INSERT INTO camperok.{table} FORMAT JSONEachRow",
                            "async_insert": "0", "wait_end_of_query": "1"})
        request = Request(settings.CLICKHOUSE_URL + "/?" + params,
                          data=("\n".join(json.dumps(row) for row in rows) + "\n").encode(), method="POST")
        auth = base64.b64encode(f"{settings.CLICKHOUSE_USER}:{settings.CLICKHOUSE_PASSWORD}".encode()).decode()
        request.add_header("Authorization", "Basic " + auth)
        with urlopen(request, timeout=10) as response:
            response.read()


# Valida il batch, effettua la deduplicazione e aggiorna i relativi esiti rispettando lo stato della persistenza.
def ingest_batch(device_id, lane, payload, writer=clickhouse_insert):
    batch = DeliveryBatch.model_validate(payload)
    if batch.device_id != device_id or batch.lane != lane:
        raise Rejected("identity_mismatch")
    content_hash = digest(batch.model_dump(mode="json"))
    # Riserva identità immutabili in MySQL prima di scrivere su ClickHouse.
    # Il lock per dispositivo serializza i batch concorrenti e un conflitto annulla tutte le prenotazioni del batch.
    with transaction.atomic():
        Device.objects.select_for_update().get(id=device_id, enabled=True)
        stored, _ = IngestBatch.objects.get_or_create(id=batch.batch_id, defaults={
            "device_id": device_id, "lane": lane, "digest": content_hash})
        if stored.device_id != device_id or stored.digest != content_hash or stored.lane != lane:
            raise Rejected("batch_id_reused")
        for event in batch.events:
            normalized = event.model_dump(mode="json")
            identity, _ = EventIdentity.objects.get_or_create(device_id=device_id, event_id=event.event_id,
                                                             defaults={"digest": digest(normalized)})
            if identity.digest != digest(normalized):
                raise Rejected("event_id_reused")
            if event.type not in ("position", "solar_reading", "charger_reading", "bms_reading"):
                if event.type in ("arming_changed", "configuration_changed") and event.payload.access_revision is not None:
                    from .access import valid_historical_grant
                    if not valid_historical_grant(device_id, event.payload.actor_user_id,
                            event.payload.pin_credential_id, event.payload.access_revision):
                        raise Rejected("unknown_pin_policy")
                if event.type == "arming_changed" and event.payload.origin == "remote":
                    if not RemoteCommand.objects.filter(id=event.payload.command_id, device_id=device_id,
                            actor_id=event.payload.actor_user_id, armed=event.payload.armed).exists():
                        raise Rejected("unknown_remote_actor")
                operational_event, _ = OperationalEvent.objects.get_or_create(identity=identity,
                    defaults={"kind": event.type, "payload": normalized})
                from .event_history import operational
                operational(operational_event)
        # Per gli eventi operativi la scrittura MySQL basta per confermare la consegna anche se ClickHouse è indisponibile.
        if lane == "events":
            stored.status = "event_recorded"
            stored.stored_at = timezone.now()
            stored.save(update_fields=["status", "stored_at"])
        if stored.status != "pending":
            return receipt(device_id, batch.batch_id, stored.status)
    # Se il processo si arresta in questa finestra, il retry usa gli stessi eventi e la stessa partizione di ClickHouse.
    writer(batch, stored.created_at)
    with transaction.atomic():
        stored = IngestBatch.objects.select_for_update().get(id=batch.batch_id)
        stored.status = "stored"
        stored.stored_at = timezone.now()
        stored.save(update_fields=["status", "stored_at"])
    return receipt(device_id, batch.batch_id, "stored")


# Consolida lo snapshot più recente e le revisioni riportate dal telefono per una sessione MQTT.
def accept_state(device_id, payload):
    state = DeviceStatus.model_validate(payload)
    now = timezone.now()
    if state.device_id != device_id:
        raise Rejected("identity_mismatch")
    if abs((now - state.observed_at).total_seconds()) > 30 or state.session_started_at > state.observed_at:
        raise Rejected("stale_state_or_clock")
    with transaction.atomic():
        device = Device.objects.select_for_update().get(id=device_id, enabled=True)
        if device.session_id == state.session_id:
            if state.sequence <= device.state_sequence:
                raise Rejected("old_sequence")
        elif device.session_started_at and state.session_started_at <= device.session_started_at:
            raise Rejected("old_session")
        if device.state_version is not None and (state.state_version < device.state_version or
                (state.state_version == device.state_version and state.armed != device.armed)):
            raise Rejected("state_regression")
        device.armed, device.state_version = state.armed, state.state_version
        device.config_version = state.config_version
        device.tracking_active, device.tracking_state_version = state.tracking_active, state.tracking_state_version
        device.queue_count = state.queue_count
        device.movement_status = state.movement_status.model_dump(mode="json") if state.movement_status else None
        device.phone_power_status = state.phone_power_status.model_dump(mode="json") if state.phone_power_status else None
        device.session_id, device.session_started_at = state.session_id, state.session_started_at
        device.state_sequence, device.last_seen_at = state.sequence, now
        device.save()
        from .notifications import contact
        contact(device, now)
    return receipt(device_id, state.message_id, "state_recorded")


# Associa l’esito al comando corretto e aggiorna lo storico evitando doppi effetti.
def accept_result(device_id, payload):
    result = CommandResult.model_validate(payload)
    if result.device_id != device_id:
        raise Rejected("identity_mismatch")
    normalized = result.model_dump(mode="json")
    with transaction.atomic():
        command = RemoteCommand.objects.select_for_update().get(id=result.command_id, device_id=device_id)
        if result.revision != command.revision:
            raise Rejected("revision_mismatch")
        if result.outcome == "applied":
            expected_version = command.expected_state_version + (result.reason == "changed")
            if result.reason not in ("changed", "unchanged") or result.armed != command.armed or result.state_version != expected_version:
                raise Rejected("invalid_applied_result")
        elif result.reason in ("changed", "unchanged"):
            raise Rejected("invalid_rejection")
        if command.result is not None and command.result != normalized:
            raise Rejected("result_changed")
        command.result, command.status = normalized, result.outcome
        command.save(update_fields=["result", "status"])
        from .event_history import command as journal_command
        journal_command(command)
        # Results never update Device: a delayed result must not undo newer state.
    return receipt(device_id, result.command_id, "command_result_recorded")


# Registra un comando per un dispositivo abilitato dopo il controllo della revisione di stato.
def create_command(device_id, actor, armed, expected_version):
    now = timezone.now()
    with transaction.atomic():
        device = Device.objects.select_for_update().get(id=device_id, enabled=True)
        if not actor.is_active:
            raise Rejected("Utente non abilitato")
        if device.last_seen_at is None or now - device.last_seen_at > timedelta(seconds=45):
            raise Rejected("Telefono non confermato online")
        if not device.tracking_active or device.tracking_state_version != device.state_version:
            raise Rejected("Servizio GPS non ancora confermato")
        if device.state_version != expected_version:
            raise Rejected("Lo stato è cambiato: aggiorna e riprova")
        device.command_revision += 1
        device.save(update_fields=["command_revision"])
        # This row IS the durable publication job: no DB/broker dual-write gap.
        command = RemoteCommand.objects.create(device=device, actor=actor, revision=device.command_revision,
            expected_state_version=expected_version, armed=armed, issued_at=now, expires_at=now + timedelta(seconds=60))
        from .event_history import command as journal_command
        journal_command(command)
        return command


# Serializza il comando con i campi e la scadenza richiesti dal protocollo MQTT.
def command_payload(command):
    return {"schema_version": 1, "command_id": str(command.id), "device_id": str(command.device_id),
            "actor_user_id": str(command.actor_id), "revision": command.revision,
            "expected_state_version": command.expected_state_version,
            "issued_at": command.issued_at.isoformat(), "expires_at": command.expires_at.isoformat(),
            "type": "set_armed", "parameters": {"armed": command.armed}}
