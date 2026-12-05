# Organizza gli schemi e gli esempi del protocollo in modo riproducibile e verifica gli artefatti tracciati.
"""Run from the project root. --check verifies that committed schemas are current."""
import argparse
import json
from pathlib import Path
from contracts import EventAdapter, GpsConfig, SetArmedCommand, DeliveryBatch, DeviceStatus, CommandResult, Receipt

from fleet.update_manifest import AndroidUpdateManifest

ROOT = Path(__file__).resolve().parents[1]
DEVICE = "11111111-1111-4111-8111-111111111111"
ACTOR = "22222222-2222-4222-8222-222222222222"
BASE = {
    "schema_version": 1, "event_id": "33333333-3333-4333-8333-333333333333",
    "device_id": DEVICE, "boot_id": f"{DEVICE}:1", "observed_at": "2026-10-18T10:00:00Z",
}
EXAMPLES = {
    "position": {**BASE, "type": "position", "payload": {
        "latitude": 45.0, "longitude": 9.0, "accuracy_m": 4.5, "elapsed_realtime_ns": 123000000000,
        "armed": True, "state_version": 1, "config_version": 1,
    }},
    "solar_reading": {**BASE, "event_id": "12345678-1234-4234-8234-123456789012", "type": "solar_reading", "payload": {
        "source_id": "abcdefab-cdef-4abc-8def-abcdefabcdef", "model_id": 41858, "counter": 42,
        "elapsed_realtime_ns": 123000000000, "rssi": -65, "voltage": 13.42, "charge_current": 8.5,
        "yield_kwh": 1.23, "pv_power": 120, "load_current": None, "state": 3, "error": 0,
    }},
    "charger_reading": {**BASE, "event_id": "13572468-1357-4357-8357-123456789012", "type": "charger_reading", "payload": {
        "source_id": "bcbcbcbc-bcbc-4cbc-8cbc-bcbcbcbcbcbc", "model_id": 1234, "counter": 43,
        "elapsed_realtime_ns": 123000000000, "rssi": -60, "voltage_1": 14.2, "current_1": 12.3,
        "voltage_2": None, "current_2": None, "voltage_3": None, "current_3": None,
        "temperature": 25.0, "ac_current": 1.0, "state": 3, "error": 0,
    }},
    "bms_reading": {**BASE, "event_id": "24682468-2468-4468-8468-246824682468", "type": "bms_reading", "payload": {
        "source_id": "cdcdcdcd-cdcd-4cdc-8dcd-cdcdcdcdcdcd", "protocol": "jbd",
        "elapsed_realtime_ns": 123000000000, "rssi": None, "voltage": 13.2, "current": -2.5,
        "charge_percent": 80, "remaining_ah": 120.0, "capacity_ah": 150.0, "cycles": 22,
        "temperature": 15.4, "temperatures": [15.4], "cell_count": 4, "software_version": 102,
        "protection_bits": 0, "fet_bits": 3, "balance_bits": 0,
    }},
    "arming_changed": {**BASE, "event_id": "66666666-6666-4666-8666-666666666666", "type": "arming_changed", "payload": {
        "armed": True, "state_version": 1, "actor_user_id": ACTOR,
        "pin_credential_id": "44444444-4444-4444-8444-444444444444", "origin": "local_pin",
    }},
    "configuration_changed": {**BASE, "event_id": "77777777-7777-4777-8777-777777777777", "type": "configuration_changed", "payload": {
        "config_version": 2, "actor_user_id": ACTOR,
    }},
    "movement_alarm": {**BASE, "event_id": "abababab-abab-4bab-8bab-abababababab", "type": "movement_alarm", "payload": {
        "episode_id": "cccccccc-cccc-4ccc-8ccc-cccccccccccc", "phase": "started", "reason": "displacement",
        "armed_state_version": 3, "state_version": 3, "radius_m": 50, "distance_m": 85.0,
        "reference_accuracy_m": 8.0, "accuracy_m": 12.0,
    }},
    "gps_config": {"config_version": 1, "armed_interval_ms": 5000, "disarmed_interval_ms": 30000},
    "set_armed": {
        "schema_version": 1, "command_id": "55555555-5555-4555-8555-555555555555",
        "device_id": DEVICE, "actor_user_id": ACTOR, "revision": 1, "expected_state_version": 0,
        "issued_at": "2026-10-18T10:00:00Z", "expires_at": "2026-10-18T10:01:00Z",
        "type": "set_armed", "parameters": {"armed": True},
    },
}

EXAMPLES.update({
    "batch": {"schema_version": 1, "batch_id": "88888888-8888-4888-8888-888888888888", "device_id": DEVICE,
              "lane": "telemetry", "events": [EXAMPLES["position"]]},
    "state": {"schema_version": 1, "device_id": DEVICE, "message_id": "99999999-9999-4999-8999-999999999999",
              "session_id": "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", "session_started_at": "2026-10-18T09:59:00Z",
              "sequence": 1, "observed_at": "2026-10-18T10:00:00Z", "armed": True, "state_version": 1,
              "config_version": 1, "tracking_active": True, "tracking_state_version": 1, "queue_count": 1},
    "command_result": {"schema_version": 1, "device_id": DEVICE, "command_id": EXAMPLES["set_armed"]["command_id"],
                       "revision": 1, "outcome": "applied", "reason": "changed", "armed": True, "state_version": 1},
    "receipt": {"schema_version": 1, "device_id": DEVICE, "reference_id": "88888888-8888-4888-8888-888888888888",
                "status": "stored", "server_time": "2026-10-18T10:00:01Z", "reason": ""},
})
EXAMPLES['phone_power_alarm'] = {**BASE, 'type':'phone_power_alarm', 'payload':{
    'episode_id':'abcdefab-cdef-4abc-8def-abcdefabcdef','phase':'lost','armed':True,
    'state_version':1,'armed_state_version':1,'external_power':False,'battery_percent':65,
    'threshold_percent':20,'delay_seconds':30}}
EXAMPLES['service_battery_low'] = {**BASE, 'event_id':'abcdefab-1234-4123-8123-abcdefabcdef',
    'type':'service_battery_low','payload':{'source':'bms','mode':'charge','voltage_v':12.6,'charge_percent':19,
    'threshold_voltage_mv':12000,'threshold_charge_percent':20,'elapsed_realtime_ms':123000,
    'armed':False,'state_version':0}}
EXAMPLES['gps_watch_alarm'] = {**BASE,'event_id':'abcdefab-4567-4567-8567-abcdefabcdef','type':'gps_watch_alarm','payload':{
    'episode_id':'abcdefab-cdef-4abc-8def-abcdefabcdef','phase':'started','reason':'absent','armed':True,
    'state_version':1,'armed_state_version':1,'last_fix_age_seconds':60,'accuracy_m':8.0,'max_accuracy_m':20.0,
    'absent_seconds':60,'degraded_seconds':120,'acquisition_seconds':120,'recovery_seconds':30}}
EXAMPLES['gps_watch_escalated'] = {**EXAMPLES['gps_watch_alarm'],
    'event_id':'abcdefab-6789-4567-8567-abcdefabcdef',
    'payload':{**EXAMPLES['gps_watch_alarm']['payload'],'phase':'escalated','reason':'severe',
        'accuracy_m':150.0,'last_fix_age_seconds':0,'max_accuracy_m':50.0,'severe_accuracy_m':100,
        'movement_max_accuracy_m':20.0,'severity':'severe','severe_seconds':120,
        'moderate_cooldown_seconds':3600,'notify_recovery':True,
        'degraded_seconds':300,'acquisition_seconds':300,'recovery_seconds':300}}
EXAMPLES['android_update'] = {'schema_version':1,'package_name':'cc.pastore.camperok',
    'version_code':22,'version_name':'0.10.0-prototype','min_sdk':26,'size_bytes':20000000,
    'sha256':'a'*64,'signer_sha256':'b'*64,
    'download_url':'https://camperok.example.org/updates/android/apks/'+'a'*64+'.apk',
    'release_notes':'Esempio sintetico; non è una release scaricabile.'}
MODELS = {"android_update": AndroidUpdateManifest, "gps_config": GpsConfig, "set_armed": SetArmedCommand, "batch": DeliveryBatch,
          "state": DeviceStatus, "command_result": CommandResult, "receipt": Receipt}

# Genera in memoria schemi JSON ed esempi da confrontare con gli artefatti tracciati del protocollo.
def artifacts():
    schemas = {"android_update": AndroidUpdateManifest.model_json_schema(), "event": EventAdapter.json_schema(), "gps_config": GpsConfig.model_json_schema(),
               "set_armed": SetArmedCommand.model_json_schema(), "batch": DeliveryBatch.model_json_schema(),
               "state": DeviceStatus.model_json_schema(), "command_result": CommandResult.model_json_schema(),
               "receipt": Receipt.model_json_schema()}
    result = {}
    for name, schema in schemas.items():
        schema["$schema"] = "https://json-schema.org/draft/2020-12/schema"
        result[f"schemas/{name}.schema.json"] = schema
    for name, example in EXAMPLES.items():
        result[f"examples/{name}.json"] = example
    return result

if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    for relative, content in artifacts().items():
        path = ROOT / "contracts" / "v1" / relative
        serialized = json.dumps(content, indent=2, ensure_ascii=False, sort_keys=True) + "\n"
        if args.check:
            if not path.exists() or path.read_text() != serialized:
                raise SystemExit(f"Schema/example not synchronized: {path}")
        else:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(serialized)
    print("Contratti verificati" if args.check else "Contratti esportati")
