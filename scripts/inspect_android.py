# Raccoglie un riepilogo diagnostico dal database di un’app debug senza inviare i dati al cloud.
"""Read-only measurements for CamperOk debug on an explicitly selected device.

Uses run-as to read a live database snapshot into a private temporary directory,
deleted on exit. Output contains counts, timing and accuracy, never coordinates,
PIN verifiers or user/device identifiers. Does not install, stop or modify apps.
Live snapshots may lag an in-flight transaction; use repeated measurements.
"""
import argparse
from contextlib import closing
from datetime import datetime, timezone
import io
import json
import math
from pathlib import Path
import re
import sqlite3
import statistics
import subprocess
import tarfile
import tempfile
import time
import xml.etree.ElementTree as ET

PACKAGE = "cc.pastore.camperok"
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--serial", required=True)
parser.add_argument("--package", default=PACKAGE, choices=(PACKAGE, "it.camperok.app.debug"), help="Legacy package is read-only for migration checks")
parser.add_argument("--since-uptime", type=float, default=0,
                    help="Include positions since this device uptime in seconds (same Android boot only)")
parser.add_argument("--output", type=Path, help="Save the aggregate JSON report as well as printing it")
args = parser.parse_args()
PACKAGE = args.package
if not math.isfinite(args.since_uptime) or args.since_uptime < 0:
    parser.error("--since-uptime must be finite and non-negative")
adb = ["adb", "-s", args.serial]


# Esegue l’operazione locale tramite ADB e restituisce l’output atteso dalla prova.
def call(*parts):
    return subprocess.check_output(adb + list(parts), timeout=20)


# Ricava il valore da usare nel passaggio successivo del flusso.
def preferences(name, allowed):
    path = f"shared_prefs/{name}.xml"
    present = subprocess.run(adb + ["shell", "run-as", PACKAGE, "test", "-f", path], capture_output=True).returncode == 0
    if not present:
        return None
    try:
        root = ET.fromstring(call("exec-out", "run-as", PACKAGE, "cat", path))
        values = {}
        for item in root:
            key = item.get("name")
            if key not in allowed:
                continue
            raw = item.get("value") if item.get("value") is not None else item.text
            values[key] = raw == "true" if item.tag == "boolean" else int(raw) if item.tag in ("int", "long") else raw
        return values
    except ET.ParseError:
        return None  # A concurrent atomic preferences write can be measured again.


# Ricava il valore da usare nel passaggio successivo del flusso.
def measure():
    uptime = float(call("shell", "cat", "/proc/uptime").split()[0])
    boot_count = int(call("shell", "settings", "get", "global", "boot_count").strip())
    package_info = call("shell", "dumpsys", "package", PACKAGE).decode()
    version = re.search(r"\bversionName=(\S+)", package_info)
    power = call("shell", "dumpsys", "power").decode()
    wakefulness = re.search(r"\bmWakefulness=(\w+)", power)
    services = call("shell", "dumpsys", "activity", "services", PACKAGE).decode()
    listing = call("shell", "run-as", PACKAGE, "ls", "databases").decode().split()
    names = [name for name in ("camperok.db", "camperok.db-wal") if name in listing]
    if "camperok.db" not in names:
        raise RuntimeError("CamperOk database not initialized; open the app first")
    raw = call("exec-out", "run-as", PACKAGE, "tar", "-cf", "-",
               *(f"databases/{name}" for name in names))
    with tempfile.TemporaryDirectory(prefix="camperok-inspect-") as folder:
        with tarfile.open(fileobj=io.BytesIO(raw)) as archive:
            for name in names:
                member = archive.getmember(f"databases/{name}")
                if not member.isfile():
                    raise RuntimeError("Unexpected database archive entry")
                with archive.extractfile(member) as source:
                    Path(folder, name).write_bytes(source.read())
        with closing(sqlite3.connect(Path(folder, "camperok.db").as_uri() + "?mode=ro", uri=True)) as db:
            db.execute("PRAGMA query_only=ON")
            if db.execute("PRAGMA quick_check").fetchone()[0] != "ok":
                raise sqlite3.DatabaseError("Inconsistent live snapshot; retry required")
            state = db.execute("SELECT armed, version, configVersion, armedIntervalMs, disarmedIntervalMs, initialMapZoom FROM device_state WHERE id=1").fetchone()
            if state is None:
                raise RuntimeError("CamperOk state not initialized")
            # Filter by the current Android boot, using only the local boot counter.
            rows = db.execute("SELECT armed, stateVersion, configVersion, elapsedNanos, accuracyM FROM positions WHERE bootId LIKE ? AND elapsedNanos>=? ORDER BY elapsedNanos",
                              (f"%:{boot_count}", int(args.since_uptime * 1e9))).fetchall()
            report = {
                "captured_at_utc": datetime.now(timezone.utc).isoformat(),
                "device_uptime_seconds": uptime,
                "android_boot_count": boot_count,
                "app_package": PACKAGE,
                "app_version": version.group(1) if version else None,
                "wakefulness": wakefulness.group(1) if wakefulness else None,
                "foreground_service": "isForeground=true" in services,
                "since_uptime_seconds": args.since_uptime,
                "armed": bool(state[0]), "state_version": state[1], "config_version": state[2],
                "requested_interval_seconds": state[3 if state[0] else 4] / 1000,
                "initial_map_zoom": state[5],
                "credential_count": db.execute("SELECT count(*) FROM pin_credentials").fetchone()[0],
                "positions_total": db.execute("SELECT count(*) FROM positions").fetchone()[0],
                "positions_in_window": len(rows),
                "outbox_by_kind": dict(db.execute("SELECT kind, count(*) FROM outbox GROUP BY kind")),
                "latest_fix_age_seconds": round(max(0, uptime - rows[-1][3] / 1e9), 2) if rows else None,
                "segments": [],
            }
            report["panel"] = preferences("panel", {"enabled", "idle_seconds", "auto_start"})
            report["automatic_start"] = preferences("startup", {"source", "result", "boot_count", "recorded_at"})
            diagnostics = preferences("gps_diagnostics", {"current", "history"})
            try:
                report["gps_diagnostics"] = ({key: json.loads(value) for key, value in diagnostics.items()}
                                             if diagnostics else None)
            except (TypeError, json.JSONDecodeError):
                report["gps_diagnostics"] = None
                report["gps_diagnostics_read_error"] = "invalid_json"
            tables = {r[0] for r in db.execute("SELECT name FROM sqlite_master WHERE type='table'")}
            report["database_schema_version"] = db.execute("PRAGMA user_version").fetchone()[0]
            if "access_policy" in tables:
                policy = db.execute("SELECT revision, managed, syncedAtMs FROM access_policy WHERE id=1").fetchone()
                report["cloud_access"] = dict(zip(("revision", "managed", "last_sync_ms"), policy)) if policy else None
                report["cloud_grant_count"] = db.execute("SELECT count(*) FROM access_grants").fetchone()[0]
            if "battery_alarm_settings" in tables:
                battery = db.execute("SELECT mode, voltageMv, chargePercent, latched FROM battery_alarm_settings WHERE id=1").fetchone()
                report["battery_alarm"] = (dict(zip(("mode", "voltage_mv", "charge_percent", "latched"), battery)) if battery else None)
            if "movement_protection" in tables:
                movement = db.execute("SELECT radiusM, session FROM movement_protection WHERE id=1").fetchone()
                if movement:
                    state = json.loads(movement[1]) if movement[1] else {}
                    report["movement_protection"] = {"radius_m": movement[0], "phase": state.get("phase", "OFF"),
                        "state_version": state.get("version", 0), "has_reference": state.get("reference") is not None,
                        "confirmation_count": state.get("count", 0)}
            if "deliveries" in tables:
                report["deliveries_by_status"] = dict(db.execute("SELECT status, count(*) FROM deliveries GROUP BY status"))
            if "remote_results" in tables:
                report["remote_results_total"] = db.execute("SELECT count(*) FROM remote_results").fetchone()[0]
                report["remote_results_unacknowledged"] = db.execute("SELECT count(*) FROM remote_results WHERE acknowledged=0").fetchone()[0]
            groups = {}
            for armed, version, config_version, elapsed_ns, accuracy in rows:
                groups.setdefault((armed, version, config_version), []).append((elapsed_ns / 1e9, accuracy))
            for (armed, version, config_version), points in groups.items():
                intervals = [b[0] - a[0] for a, b in zip(points, points[1:])]
                report["segments"].append({
                    "armed": bool(armed), "state_version": version, "config_version": config_version,
                    "count": len(points), "span_seconds": round(points[-1][0] - points[0][0], 2),
                    "interval_median_seconds": round(statistics.median(intervals), 2) if intervals else None,
                    "interval_min_seconds": round(min(intervals), 2) if intervals else None,
                    "interval_max_seconds": round(max(intervals), 2) if intervals else None,
                    "accuracy_min_m": round(min(p[1] for p in points), 2),
                    "accuracy_max_m": round(max(p[1] for p in points), 2),
                })
            return report


for attempt in range(3):
    try:
        result = measure()
        break
    except (sqlite3.DatabaseError, tarfile.TarError, subprocess.CalledProcessError):
        if attempt == 2:
            raise
        time.sleep(.5)
encoded = json.dumps(result, indent=2) + "\n"
if args.output:
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(encoded)
print(encoded, end="")
