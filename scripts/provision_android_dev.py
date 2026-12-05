# Abbina via ADB la build debug allo stack MQTT di sviluppo senza sostituire Room o il PIN.
"""Bind an installed debug app to the local MQTT stack, preserving Room/PIN/state.

Only private cloud.json is installed; APK installation is a separate step. Traffic
uses adb reverse and loopback, never a plaintext connection over Wi-Fi.
"""
import argparse
from contextlib import closing
import io
import json
from pathlib import Path
import sqlite3
import subprocess
import tarfile
import tempfile
from uuid import UUID
from configure_mqtt_dev import configure, ROOT

PACKAGE = "cc.pastore.camperok"
COMPOSE = ["docker", "compose", "--env-file", str(ROOT / "infra/dev/.env"), "-f", str(ROOT / "infra/dev/compose.yaml")]


# Registra il dispositivo debug e configura tramite ADB il collegamento MQTT loopback.
def provision(serial, name):
    adb = ["adb", "-s", serial]
    listing = subprocess.check_output(adb + ["shell", "run-as", PACKAGE, "ls", "databases"], timeout=15).decode().split()
    names = [n for n in ("camperok.db", "camperok.db-wal") if n in listing]
    raw = subprocess.check_output(adb + ["exec-out", "run-as", PACKAGE, "tar", "-cf", "-"] +
                                  ["databases/" + n for n in names], timeout=20)
    with tempfile.TemporaryDirectory(prefix="camperok-enroll-") as folder:
        with tarfile.open(fileobj=io.BytesIO(raw)) as archive:
            for name_in_archive in names:
                with archive.extractfile("databases/" + name_in_archive) as stream:
                    Path(folder, name_in_archive).write_bytes(stream.read())
        with closing(sqlite3.connect(Path(folder, "camperok.db").as_uri() + "?mode=ro", uri=True)) as db:
            assert db.execute("PRAGMA quick_check").fetchone()[0] == "ok"
            device_id = str(UUID(db.execute("SELECT deviceId FROM device_state WHERE id=1").fetchone()[0]))
    configure(device_id)
    subprocess.run(COMPOSE + ["exec", "-T", "web", "python", "manage.py", "register_dev_device"],
                   input=json.dumps({"device_id": device_id, "name": name}).encode(), check=True)
    subprocess.run(COMPOSE + ["up", "-d", "broker"], check=True)
    subprocess.run(COMPOSE + ["restart", "broker"], check=True)
    subprocess.run(adb + ["reverse", "tcp:9001", "tcp:9001"], check=True, stdout=subprocess.DEVNULL)
    config = (ROOT / f"infra/dev/secrets/{device_id}-cloud.json").read_bytes()
    subprocess.run(adb + ["shell", "run-as", PACKAGE, "sh", "-c",
        "'umask 077; mkdir -p files; cat > files/cloud.json.tmp; mv files/cloud.json.tmp files/cloud.json'"],
        input=config, check=True)
    print("Associazione locale completata. PIN, stato e coda non modificati. Collegamento via USB.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", required=True)
    parser.add_argument("--name", required=True)
    args = parser.parse_args()
    provision(args.serial, args.name)
