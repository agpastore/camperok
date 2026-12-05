# Schemi delle misure, delle sorgenti e delle aggregazioni energetiche esposte al browser.
from datetime import datetime, date
from typing import Literal
from uuid import UUID
from ninja import Schema
from pydantic import Field

Kind = Literal['solar', 'charger', 'bms']

# Etichetta, unità e identificativo condiviso per una misura rappresentabile nei grafici.
class TelemetryMetric(Schema):
    key: str
    label: str
    unit: str
    group: str

# Campione di una sorgente con orari, misure e dettagli associati.
class TelemetrySample(Schema):
    event_id: UUID
    observed_at: datetime
    received_at: datetime
    values: dict[str, float | None]
    state: int | None
    state_label: str
    error: int | None
    rssi: int | None
    details: dict = Field(default_factory=dict)

# Sorgente energetica con identità, metriche compatibili e ultima lettura rilevata.
class TelemetrySource(Schema):
    kind: Kind
    source_id: UUID
    label: str
    model_id: int | None
    age_seconds: float
    freshness: Literal['fresh', 'stale', 'future']
    metrics: list[TelemetryMetric]
    latest: TelemetrySample

# Riepilogo delle sorgenti e delle letture più recenti di un dispositivo.
class TelemetryLatest(Schema):
    checked_at: datetime
    fresh_seconds: int
    sources: list[TelemetrySource]

# Valori aggregati e numero di misurazioni valide in un intervallo.
class MetricAggregate(Schema):
    avg: float | None
    min: float | None
    max: float | None
    count: int

# Intervallo del grafico con aggregati, campioni e riferimenti temporali.
class TelemetryBucket(Schema):
    segment: int
    first_at: datetime
    last_at: datetime
    count: int
    values: dict[str, MetricAggregate]

# Risposta con sorgente, periodo, metriche e serie aggregata per il grafico.
class TelemetryHistory(Schema):
    kind: Kind
    source_id: UUID
    from_date: date
    to_date: date
    timezone: str
    start_utc: datetime
    end_utc_exclusive: datetime
    bucket_seconds: int
    gap_seconds: int
    samples: int
    metrics: list[TelemetryMetric]
    buckets: list[TelemetryBucket]

# Pagina di campioni di dettaglio con cursori per proseguire nella stessa ricerca.
class TelemetryRows(Schema):
    rows: list[TelemetrySample]
    next_cursor: str | None
    snapshot_at: datetime
