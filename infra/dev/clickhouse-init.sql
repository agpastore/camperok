-- Tabelle delle serie storiche. Le viste FINAL leggono le righe deduplicate per identità di evento.
-- Position storage for the MQTT ingestion worker; logical queries use the FINAL view.
-- Fix GPS con ora osservata, accuratezza e identità del telefono.
CREATE TABLE IF NOT EXISTS camperok.positions_raw
(
    device_id UUID,
    event_id UUID,
    observed_at DateTime64(3, 'UTC'),
    received_at DateTime64(3, 'UTC'),
    boot_id String,
    elapsed_realtime_ns UInt64,
    latitude Float64,
    longitude Float64,
    accuracy_m Float32,
    armed Bool,
    state_version UInt64,
    config_version UInt64,
    ingest_version UInt64
)
ENGINE = ReplacingMergeTree(ingest_version)
PARTITION BY toYYYYMM(observed_at)
ORDER BY (device_id, event_id);

-- Same event_id must have immutable observed_at/payload on every retry.
-- Queries use FINAL so that counts do not depend on background merge timing.
CREATE VIEW IF NOT EXISTS camperok.positions AS
SELECT * FROM camperok.positions_raw FINAL;

-- Misure SmartSolar associate all’identificativo della sorgente.
CREATE TABLE IF NOT EXISTS camperok.solar_raw
(
    device_id UUID,
    event_id UUID,
    source_id UUID,
    observed_at DateTime64(3, 'UTC'),
    received_at DateTime64(3, 'UTC'),
    boot_id String,
    elapsed_realtime_ns UInt64,
    model_id UInt16,
    counter UInt16,
    rssi Int16,
    voltage Nullable(Float64),
    charge_current Nullable(Float64),
    yield_kwh Nullable(Float64),
    pv_power Nullable(UInt16),
    load_current Nullable(Float64),
    state Nullable(UInt8),
    error Nullable(UInt8),
    ingest_version UInt64
)
ENGINE = ReplacingMergeTree(ingest_version)
PARTITION BY toYYYYMM(observed_at)
ORDER BY (device_id, event_id);

CREATE VIEW IF NOT EXISTS camperok.solar AS SELECT * FROM camperok.solar_raw FINAL;

-- Misure del caricabatterie IP22 con valori per le uscite disponibili.
CREATE TABLE IF NOT EXISTS camperok.charger_raw
(
    device_id UUID,
    event_id UUID,
    source_id UUID,
    observed_at DateTime64(3, 'UTC'),
    received_at DateTime64(3, 'UTC'),
    boot_id String,
    elapsed_realtime_ns UInt64,
    model_id UInt16,
    counter UInt16,
    rssi Int16,
    voltage_1 Nullable(Float64),
    current_1 Nullable(Float64),
    voltage_2 Nullable(Float64),
    current_2 Nullable(Float64),
    voltage_3 Nullable(Float64),
    current_3 Nullable(Float64),
    temperature Nullable(Float64),
    ac_current Nullable(Float64),
    state Nullable(UInt8),
    error Nullable(UInt8),
    ingest_version UInt64
)
ENGINE = ReplacingMergeTree(ingest_version)
PARTITION BY toYYYYMM(observed_at)
ORDER BY (device_id, event_id);

CREATE VIEW IF NOT EXISTS camperok.charger AS SELECT * FROM camperok.charger_raw FINAL;

-- Letture BMS della batteria servizi normalizzate dal telefono.
CREATE TABLE IF NOT EXISTS camperok.bms_raw
(
    device_id UUID, event_id UUID, source_id UUID,
    observed_at DateTime64(3, 'UTC'), received_at DateTime64(3, 'UTC'),
    boot_id String, elapsed_realtime_ns UInt64,
    protocol LowCardinality(String), rssi Nullable(Int16),
    voltage Float64, current Float64, charge_percent UInt8,
    remaining_ah Float64, capacity_ah Float64, cycles UInt16,
    temperature Nullable(Float64), temperatures Array(Float64),
    cell_count UInt8, software_version Nullable(UInt8),
    protection_bits UInt16, fet_bits Nullable(UInt8), balance_bits UInt32,
    ingest_version UInt64
)
ENGINE = ReplacingMergeTree(ingest_version)
PARTITION BY toYYYYMM(observed_at)
ORDER BY (device_id, event_id);

-- Upgrade existing installations while retaining all JBD samples.
ALTER TABLE camperok.bms_raw
    MODIFY COLUMN software_version Nullable(UInt8),
    MODIFY COLUMN fet_bits Nullable(UInt8);

CREATE OR REPLACE VIEW camperok.bms AS SELECT * FROM camperok.bms_raw FINAL;
