# Contratti versionati dei messaggi MQTT e dei relativi payload.
"""Versioned MQTT payloads. Application validators supplement JSON Schema."""
from datetime import timedelta
from typing import Annotated, Literal
from uuid import UUID
from pydantic import AwareDatetime, BaseModel, ConfigDict, Field, StrictBool, StrictInt, TypeAdapter, field_validator, model_validator, model_serializer

# Modello di base che rifiuta i campi sconosciuti e controlla i tipi al confine del protocollo.
class StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid", allow_inf_nan=False)

# Definisce gli intervalli MQTT del profilo GPS armato e disarmato con i relativi limiti.
class GpsConfig(StrictModel):
    config_version: Annotated[StrictInt, Field(ge=1)]
    armed_interval_ms: Annotated[StrictInt, Field(ge=1000, le=3_600_000)]
    disarmed_interval_ms: Annotated[StrictInt, Field(ge=2000, le=3_600_000)]

    # Verifica che gli intervalli GPS siano ordinati secondo lo stato di protezione.
    @model_validator(mode="after")
    def ordered(self):
        if self.armed_interval_ms >= self.disarmed_interval_ms:
            raise ValueError("armed_interval_ms must be lower than disarmed_interval_ms")
        return self

# Coordinate, accuratezza e altri metadati GPS ammessi per una posizione.
class PositionPayload(StrictModel):
    latitude: Annotated[float, Field(ge=-90, le=90)]
    longitude: Annotated[float, Field(ge=-180, le=180)]
    accuracy_m: Annotated[float, Field(ge=0)]
    elapsed_realtime_ns: Annotated[StrictInt, Field(ge=0)]
    armed: StrictBool
    state_version: Annotated[StrictInt, Field(ge=0)]
    config_version: Annotated[StrictInt, Field(ge=1)]

# Misure SmartSolar normalizzate prima della persistenza in ClickHouse.
class SolarPayload(StrictModel):
    source_id: UUID
    model_id: Annotated[StrictInt, Field(ge=0, le=65535)]
    counter: Annotated[StrictInt, Field(ge=0, le=65535)]
    elapsed_realtime_ns: Annotated[StrictInt, Field(ge=0)]
    rssi: Annotated[StrictInt, Field(ge=-127, le=127)]
    voltage: Annotated[float, Field(ge=-327.68, le=327.66)] | None
    charge_current: Annotated[float, Field(ge=-3276.8, le=3276.6)] | None
    yield_kwh: Annotated[float, Field(ge=0, le=655.34)] | None
    pv_power: Annotated[StrictInt, Field(ge=0, le=65534)] | None
    load_current: Annotated[float, Field(ge=0, le=51.0)] | None
    state: Annotated[StrictInt, Field(ge=0, le=254)] | None
    error: Annotated[StrictInt, Field(ge=0, le=254)] | None

# Misure e stato del caricabatterie IP22, comprese le uscite disponibili.
class ChargerPayload(StrictModel):
    source_id: UUID
    model_id: Annotated[StrictInt, Field(ge=0, le=65535)]
    counter: Annotated[StrictInt, Field(ge=0, le=65535)]
    elapsed_realtime_ns: Annotated[StrictInt, Field(ge=0)]
    rssi: Annotated[StrictInt, Field(ge=-127, le=127)]
    voltage_1: Annotated[float, Field(ge=0, le=81.90)] | None
    current_1: Annotated[float, Field(ge=0, le=204.6)] | None
    voltage_2: Annotated[float, Field(ge=0, le=81.90)] | None
    current_2: Annotated[float, Field(ge=0, le=204.6)] | None
    voltage_3: Annotated[float, Field(ge=0, le=81.90)] | None
    current_3: Annotated[float, Field(ge=0, le=204.6)] | None
    temperature: Annotated[float, Field(ge=-40, le=86)] | None
    ac_current: Annotated[float, Field(ge=0, le=51.0)] | None
    state: Annotated[StrictInt, Field(ge=0, le=254)] | None
    error: Annotated[StrictInt, Field(ge=0, le=254)] | None

# Letture BMS normalizzate, con profilo, celle e metadati compatibili con le versioni esistenti.
class BmsPayload(StrictModel):
    source_id: UUID
    protocol: Literal["jbd", "litime"]
    elapsed_realtime_ns: Annotated[StrictInt, Field(ge=0)]
    rssi: Annotated[StrictInt, Field(ge=-127, le=127)] | None
    voltage: Annotated[float, Field(gt=0, le=200)]
    current: Annotated[float, Field(ge=-327.68, le=327.67)]
    charge_percent: Annotated[StrictInt, Field(ge=0, le=100)]
    remaining_ah: Annotated[float, Field(ge=0, le=655.35)]
    capacity_ah: Annotated[float, Field(gt=0, le=655.35)]
    cycles: Annotated[StrictInt, Field(ge=0, le=65535)]
    temperature: Annotated[float, Field(ge=-100, le=200)] | None
    temperatures: Annotated[list[Annotated[float, Field(ge=-100, le=200)]], Field(max_length=16)]
    cell_count: Annotated[StrictInt, Field(ge=1, le=32)]
    software_version: Annotated[StrictInt, Field(ge=0, le=255)] | None
    protection_bits: Annotated[StrictInt, Field(ge=0, le=65535)]
    fet_bits: Annotated[StrictInt, Field(ge=0, le=255)] | None
    balance_bits: Annotated[StrictInt, Field(ge=0, le=4294967295)]

    # Fa corrispondere la temperatura principale al primo valore ammesso nel payload BMS.
    @model_validator(mode="after")
    def primary_temperature(self):
        if self.temperature != (self.temperatures[0] if self.temperatures else None):
            raise ValueError("Primary temperature must match first available sensor")
        if self.protocol == "jbd" and (self.software_version is None or self.fet_bits is None):
            raise ValueError("JBD readings require software version and FET state")
        return self

# Intestazione comune degli eventi, con identificativi, versione di schema e tempo osservato.
class Event(StrictModel):
    schema_version: Literal[1]
    event_id: UUID
    device_id: UUID
    boot_id: Annotated[str, Field(min_length=1, max_length=128)]
    observed_at: AwareDatetime

    # Accetta soltanto un’ora osservata espressa in UTC per lo scambio dei messaggi.
    @field_validator("observed_at")
    @classmethod
    def utc_only(cls, value):
        if value.utcoffset() != timedelta(0):
            raise ValueError("UTC timestamp required")
        return value

# Messaggio che unisce i riferimenti del telefono al campione GPS da archiviare.
class PositionEvent(Event):
    type: Literal["position"]
    payload: PositionPayload

# Messaggio di telemetria che contiene una misura del regolatore solare.
class SolarEvent(Event):
    type: Literal["solar_reading"]
    payload: SolarPayload

# Messaggio di telemetria che contiene una misura del caricabatterie IP22.
class ChargerEvent(Event):
    type: Literal["charger_reading"]
    payload: ChargerPayload

# Messaggio di telemetria con misura della batteria servizi.
class BmsEvent(Event):
    type: Literal["bms_reading"]
    payload: BmsPayload

# Stato di protezione, revisione e dati che attribuiscono l’operazione locale o remota.
class ArmingPayload(StrictModel):
    armed: StrictBool
    state_version: Annotated[StrictInt, Field(ge=1)]
    actor_user_id: UUID
    pin_credential_id: UUID | None = None
    command_id: UUID | None = None
    origin: Literal["local_pin", "remote"]
    access_revision: Annotated[StrictInt, Field(ge=1)] | None = None

    # Mantiene la rappresentazione canonica compatibile evitando di aggiungere campi opzionali equivalenti al valore predefinito.
    @model_serializer(mode="wrap")
    def compatible_dump(self, handler):
        result = handler(self)
        if self.access_revision is None:
            result.pop("access_revision")
        return result

    # Controlla la coerenza tra l’origine dell’armamento e i riferimenti all’attore o al comando.
    @model_validator(mode="after")
    def actor_source(self):
        if self.origin == "local_pin" and (self.pin_credential_id is None or self.command_id is not None):
            raise ValueError("Local action requires a PIN credential only")
        if self.origin == "remote" and (self.command_id is None or self.pin_credential_id is not None or self.access_revision is not None):
            raise ValueError("Remote action requires a command only")
        return self

# Evento con l’esito di un cambiamento effettivo della protezione del camper.
class ArmingEvent(Event):
    type: Literal["arming_changed"]
    payload: ArmingPayload

# Intervalli e versione della configurazione GPS dopo una modifica da parte dell’utente.
class ConfigPayload(StrictModel):
    config_version: Annotated[StrictInt, Field(ge=1)]
    actor_user_id: UUID
    pin_credential_id: UUID | None = None
    access_revision: Annotated[StrictInt, Field(ge=1)] | None = None

    # Richiede che identità della credenziale e revisione di accesso siano fornite insieme.
    @model_validator(mode="after")
    def access_pair(self):
        if (self.pin_credential_id is None) != (self.access_revision is None):
            raise ValueError("Cloud PIN identity and access revision must be supplied together")
        return self

    # Mantiene la rappresentazione canonica compatibile evitando di aggiungere campi opzionali equivalenti al valore predefinito.
    @model_serializer(mode="wrap")
    def compatible_dump(self, handler):
        result = handler(self)
        if self.access_revision is None:
            result.pop("access_revision")
            result.pop("pin_credential_id")
        return result

# Evento con la configurazione GPS risultante dal salvataggio sul telefono.
class ConfigEvent(Event):
    type: Literal["configuration_changed"]
    payload: ConfigPayload

# Dati del rilevamento spostamento, con episodio, raggio e stato della protezione al momento dell’evento.
class MovementPayload(StrictModel):
    episode_id: UUID
    phase: Literal["started", "ended"]
    reason: Literal["displacement", "disarmed"]
    armed_state_version: Annotated[StrictInt, Field(ge=1)]
    state_version: Annotated[StrictInt, Field(ge=1)]
    radius_m: Annotated[StrictInt, Field(ge=10, le=500)]
    distance_m: Annotated[float, Field(ge=0)]
    reference_accuracy_m: Annotated[float, Field(gt=0, le=20)]
    accuracy_m: Annotated[float, Field(gt=0, le=20)]

    # Controlla che i campi collegati identifichino una combinazione compatibile con le regole del modello.
    @model_validator(mode="after")
    def coherent(self):
        if self.phase == "started":
            if self.reason != "displacement" or self.state_version != self.armed_state_version:
                raise ValueError("Invalid movement start")
        elif self.reason != "disarmed" or self.state_version <= self.armed_state_version:
            raise ValueError("Invalid movement end")
        if max(self.accuracy_m, self.reference_accuracy_m) > self.radius_m / 2:
            raise ValueError("Accuracy exceeds configured limit")
        if self.distance_m <= self.radius_m + self.accuracy_m + self.reference_accuracy_m:
            raise ValueError("Displacement does not exceed uncertainty margin")
        return self

# Evento che descrive apertura o chiusura dell’allarme di spostamento.
class MovementEvent(Event):
    type: Literal["movement_alarm"]
    payload: MovementPayload

# Dati dell’episodio GPS, incluse fase, causa, gravità e soglie trasmesse dal telefono.
class GpsWatchPayload(StrictModel):
    episode_id: UUID
    phase: Literal["started", "escalated", "restored", "closed"]
    reason: Literal["absent", "degraded", "severe", "acquisition", "stable", "disarmed"]
    armed: StrictBool
    state_version: Annotated[StrictInt, Field(ge=0)]
    armed_state_version: Annotated[StrictInt, Field(ge=1)]
    last_fix_age_seconds: Annotated[StrictInt, Field(ge=0)] | None
    accuracy_m: Annotated[float, Field(gt=0)] | None
    max_accuracy_m: Annotated[float, Field(gt=0, le=500)]
    severe_accuracy_m: Annotated[StrictInt, Field(ge=15, le=1000)] | None = None
    severe_seconds: Annotated[StrictInt, Field(ge=30, le=900)] | None = None
    movement_max_accuracy_m: Annotated[float, Field(gt=0, le=20)] | None = None
    severity: Literal["moderate", "severe"] | None = None
    moderate_cooldown_seconds: Annotated[StrictInt, Field(ge=0, le=86400)] | None = None
    notify_recovery: StrictBool | None = None
    absent_seconds: Annotated[StrictInt, Field(ge=30, le=900)]
    degraded_seconds: Annotated[StrictInt, Field(ge=30, le=900)]
    acquisition_seconds: Annotated[StrictInt, Field(ge=30, le=900)]
    recovery_seconds: Annotated[StrictInt, Field(ge=15, le=300)]

    # Controlla che i campi collegati identifichino una combinazione compatibile con le regole del modello.
    @model_validator(mode="after")
    def coherent(self):
        options = (self.severe_accuracy_m, self.severe_seconds, self.movement_max_accuracy_m,
                   self.severity, self.moderate_cooldown_seconds, self.notify_recovery)
        if any(x is not None for x in options):
            if any(x is None for x in options) or self.max_accuracy_m < 10 or self.severe_accuracy_m <= self.max_accuracy_m:
                raise ValueError("GPS thresholds require a complete ordered configuration")
        elif self.max_accuracy_m > 20 or self.phase == "escalated" or self.reason == "severe":
            raise ValueError("New GPS severity requires thresholds")
        if self.reason == "severe" and (self.accuracy_m is None or self.severe_accuracy_m is None
                or self.accuracy_m <= self.severe_accuracy_m):
            raise ValueError("Severe GPS accuracy must exceed its threshold")
        if self.phase == "escalated" and (self.severity != "severe" or self.reason not in ("severe", "absent")):
            raise ValueError("GPS escalation requires severe loss")
        if self.phase in ("started", "escalated") and self.severity is not None:
            expected = "severe" if self.reason in ("severe", "absent") else "moderate"
            if self.severity != expected:
                raise ValueError("GPS severity does not match reason")
        if self.phase == "closed":
            if self.reason != "disarmed" or self.state_version <= self.armed_state_version:
                raise ValueError("GPS closure requires end of armed session")
        else:
            if not self.armed or self.state_version != self.armed_state_version:
                raise ValueError("GPS notifications require matching armed session")
            if self.phase in ("started", "escalated") and self.reason not in ("absent","degraded","severe","acquisition"):
                raise ValueError("Invalid GPS start reason")
            if self.phase == "restored" and (self.reason != "stable" or self.accuracy_m is None
                    or self.accuracy_m > self.max_accuracy_m or self.last_fix_age_seconds is None or self.last_fix_age_seconds > 15):
                raise ValueError("GPS recovery requires useful recent position")
        return self

# Evento di apertura, escalation, recupero o chiusura della sorveglianza GPS.
class GpsWatchEvent(Event):
    type: Literal["gps_watch_alarm"]
    payload: GpsWatchPayload

# Misura e soglia che hanno portato all’avviso separato della batteria servizi.
class ServiceBatteryLowPayload(StrictModel):
    source: Literal["bms"]
    mode: Literal["voltage", "charge"]
    voltage_v: Annotated[float, Field(gt=0, le=100)] | None
    charge_percent: Annotated[float, Field(ge=0, le=100)] | None
    threshold_voltage_mv: Annotated[StrictInt, Field(ge=1000, le=60000)]
    threshold_charge_percent: Annotated[StrictInt, Field(ge=1, le=95)]
    elapsed_realtime_ms: Annotated[StrictInt, Field(ge=0)]
    armed: StrictBool
    state_version: Annotated[StrictInt, Field(ge=0)]

    # Controlla che i campi collegati identifichino una combinazione compatibile con le regole del modello.
    @model_validator(mode="after")
    def coherent(self):
        if self.mode == "voltage" and (self.voltage_v is None or self.voltage_v > self.threshold_voltage_mv / 1000):
            raise ValueError("Service battery voltage is not at or below threshold")
        if self.mode == "charge" and (self.charge_percent is None or self.charge_percent > self.threshold_charge_percent):
            raise ValueError("Service battery charge is not at or below threshold")
        return self

# Evento separato per l’allarme della batteria servizi sotto soglia.
class ServiceBatteryLowEvent(Event):
    type: Literal["service_battery_low"]
    payload: ServiceBatteryLowPayload

# Dettagli della perdita o ripresa di alimentazione e dell’eventuale avviso di batteria bassa.
class PhonePowerPayload(StrictModel):
    episode_id: UUID
    phase: Literal["lost", "restored", "battery_low"]
    armed: StrictBool
    state_version: Annotated[StrictInt, Field(ge=0)]
    armed_state_version: Annotated[StrictInt, Field(ge=1)]
    external_power: StrictBool
    battery_percent: Annotated[StrictInt, Field(ge=0, le=100)] | None
    threshold_percent: Annotated[StrictInt, Field(ge=1, le=95)]
    delay_seconds: Literal[30]

    # Controlla che i campi collegati identifichino una combinazione compatibile con le regole del modello.
    @model_validator(mode="after")
    def coherent(self):
        if self.state_version < self.armed_state_version:
            raise ValueError("Power episode precedes armed session")
        if self.phase == "restored":
            if not self.external_power: raise ValueError("Recovery requires external power")
        else:
            if self.external_power or not self.armed: raise ValueError("Alarm requires armed device on battery")
            if self.phase == "lost" and self.state_version != self.armed_state_version:
                raise ValueError("Loss must belong to current armed session")
            if self.phase == "battery_low" and (self.battery_percent is None or self.battery_percent >= self.threshold_percent):
                raise ValueError("Battery is not below threshold")
        return self

# Evento distinto di perdita alimentazione, batteria bassa o ripristino.
class PhonePowerEvent(Event):
    type: Literal["phone_power_alarm"]
    payload: PhonePowerPayload

# Stato corrente dell’alimentazione, della batteria e dell’eventuale episodio aperto.
class PhonePowerStatus(StrictModel):
    external_power: StrictBool | None
    battery_percent: Annotated[StrictInt, Field(ge=0, le=100)] | None
    threshold_percent: Annotated[StrictInt, Field(ge=1, le=95)]
    loss_alarm: StrictBool
    low_alarm: StrictBool

EventAdapter = TypeAdapter(Annotated[PositionEvent | SolarEvent | ChargerEvent | BmsEvent | ArmingEvent | ConfigEvent | MovementEvent | PhonePowerEvent | ServiceBatteryLowEvent | GpsWatchEvent, Field(discriminator="type")])

# Parametri del comando di armamento, inclusi lo stato richiesto e la versione attesa.
class SetArmedParameters(StrictModel):
    armed: StrictBool

# Comando remoto con stato desiderato, revisione, scadenza e identificativo da confermare.
class SetArmedCommand(StrictModel):
    schema_version: Literal[1]
    command_id: UUID
    device_id: UUID
    actor_user_id: UUID
    revision: Annotated[StrictInt, Field(ge=1)]
    expected_state_version: Annotated[StrictInt, Field(ge=0)]
    issued_at: AwareDatetime
    expires_at: AwareDatetime
    type: Literal["set_armed"]
    parameters: SetArmedParameters

    # Verifica il rapporto fra emissione e scadenza del comando remoto.
    @model_validator(mode="after")
    def valid_window(self):
        if self.expires_at <= self.issued_at:
            raise ValueError("expires_at must follow issued_at")
        if self.issued_at.utcoffset() != timedelta(0) or self.expires_at.utcoffset() != timedelta(0):
            raise ValueError("UTC timestamps required")
        if self.expires_at - self.issued_at > timedelta(seconds=60):
            raise ValueError("Command TTL exceeds 60 seconds")
        return self

EventType = Annotated[PositionEvent | SolarEvent | ChargerEvent | BmsEvent | ArmingEvent | ConfigEvent | MovementEvent | PhonePowerEvent | ServiceBatteryLowEvent | GpsWatchEvent, Field(discriminator="type")]

# Batch di eventi di un dispositivo con intervallo, corsia e identificativo da confermare.
class DeliveryBatch(StrictModel):
    schema_version: Literal[1]
    batch_id: UUID
    device_id: UUID
    lane: Literal["telemetry", "events"]
    events: Annotated[list[EventType], Field(min_length=1, max_length=32)]

    # Controlla che i campi collegati identifichino una combinazione compatibile con le regole del modello.
    @model_validator(mode="after")
    def coherent(self):
        if len({e.event_id for e in self.events}) != len(self.events):
            raise ValueError("Repeated event ID")
        for event in self.events:
            if event.device_id != self.device_id or (event.type in ("position", "solar_reading", "charger_reading", "bms_reading")) != (self.lane == "telemetry"):
                raise ValueError("Event identity/lane mismatch")
        return self

# Stato sintetico del riferimento e dell’allarme di spostamento inviato nella fotografia del telefono.
class MovementStatus(StrictModel):
    phase: Literal["off", "acquiring", "ready", "degraded", "confirming", "alarm"]
    radius_m: Annotated[StrictInt, Field(ge=10, le=500)]
    armed_state_version: Annotated[StrictInt, Field(ge=1)] | None

# Snapshot del telefono con stato, revisioni e diagnostica della sessione corrente.
class DeviceStatus(StrictModel):
    schema_version: Literal[1]
    device_id: UUID
    message_id: UUID
    session_id: UUID
    session_started_at: AwareDatetime
    sequence: Annotated[StrictInt, Field(ge=1)]
    observed_at: AwareDatetime
    armed: StrictBool
    state_version: Annotated[StrictInt, Field(ge=0)]
    config_version: Annotated[StrictInt, Field(ge=1)]
    tracking_active: StrictBool
    tracking_state_version: Annotated[StrictInt, Field(ge=0)] | None
    queue_count: Annotated[StrictInt, Field(ge=0)]
    movement_status: MovementStatus | None = None
    phone_power_status: PhonePowerStatus | None = None

    # Controlla che l’episodio di spostamento rappresentato sia coerente con lo stato del dispositivo.
    @model_validator(mode="after")
    def movement_matches_state(self):
        m = self.movement_status
        if m is not None:
            if self.armed and (m.phase == "off" or m.armed_state_version != self.state_version):
                raise ValueError("Movement status does not match armed session")
            if not self.armed and (m.phase != "off" or m.armed_state_version is not None):
                raise ValueError("Inactive device cannot report active protection")
        return self

# Esito applicativo del comando remoto con identità del comando e stato riferito dal telefono.
class CommandResult(StrictModel):
    schema_version: Literal[1]
    device_id: UUID
    command_id: UUID
    revision: Annotated[StrictInt, Field(ge=1)]
    outcome: Literal["applied", "rejected"]
    reason: Literal["changed", "unchanged", "expired", "clock_unavailable", "future_command",
                    "stale_revision", "state_conflict", "queue_full"]
    armed: StrictBool
    state_version: Annotated[StrictInt, Field(ge=0)]

# Ricevuta applicativa che consente al telefono di riconciliare il relativo messaggio nella coda.
class Receipt(StrictModel):
    schema_version: Literal[1] = 1
    device_id: UUID
    reference_id: UUID
    status: Literal["stored", "event_recorded", "rejected", "retryable_error", "state_recorded", "command_result_recorded"]
    server_time: AwareDatetime
    reason: Annotated[str, Field(max_length=80)] = ""
