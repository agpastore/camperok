# Definisce la risposta HTTP dello storico percorsi e la rappresentazione delle sue lacune.
from datetime import date, datetime
from typing import Literal
from ninja import Schema


# Riepilogo dei chilometri, della copertura e degli orari osservati durante una data civile.
class HistoryDay(Schema):
    date: str
    samples: int
    usable_samples: int
    distance_m: float | None
    covered_seconds: float
    first_at: datetime | None
    last_at: datetime | None
    excluded_pairs: int
    suppressed_pairs: int
    status: Literal['no_data','insufficient','partial']


# Tratta costruita da fix tra loro plausibili e utilizzabili per mostrare il percorso.
class HistorySegment(Schema):
    date: str
    start_at: datetime
    end_at: datetime
    points: list[list[float]]
    distance_m: float


# Punto del percorso storico con tempo osservato, coordinate e accuratezza.
class HistoryPosition(Schema):
    lat: float
    lng: float
    accuracy_m: float
    observed_at: datetime


# Risposta della pagina percorsi con giornate, tratte, limiti e informazioni sulla copertura.
class HistoryResponse(Schema):
    algorithm: str
    timezone: str
    from_date: date
    to_date: date
    start_utc: datetime
    end_utc_exclusive: datetime
    distance_m: float | None
    samples: int
    usable_samples: int
    accepted_pairs: int
    reasons: dict[str,int]
    days: list[HistoryDay]
    segments: list[HistorySegment]
    last_usable_position: HistoryPosition | None
    limits: dict[str,int]
    notice: str
