# Genera o conserva le credenziali del broker locale e l’eventuale configurazione del dispositivo di prova.
"""Create/reuse per-device credentials, never in source/APKs or command arguments.

Default: initialize the worker. --device-id UUID additionally creates a private
Android cloud.json for that existing device. Registration/USB import is separate.
"""
import argparse
import json
import os
from pathlib import Path
import secrets
import subprocess
from uuid import UUID

ROOT = Path(__file__).resolve().parents[1]


# Scrive il risultato in un file privato limitando i permessi all’utente che esegue lo script.
def private_write(path, content):
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    os.chmod(path, 0o600)
    with os.fdopen(fd, "w") as stream:
        stream.write(content)


# Prepara credenziali nuove o esistenti per il broker locale e il dispositivo di test.
def configure(device_id=None):
    directory = ROOT / "infra/dev/secrets"
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    environment = ROOT / "infra/dev/.env"
    values = dict(line.split("=", 1) for line in environment.read_text().splitlines() if line and not line.startswith("#"))
    if "MQTT_WORKER_PASSWORD" not in values:
        values["MQTT_WORKER_PASSWORD"] = secrets.token_urlsafe(36)
        with environment.open("a") as stream:
            stream.write("\nMQTT_WORKER_PASSWORD=" + values["MQTT_WORKER_PASSWORD"] + "\n")
    registry_path = directory / "mqtt-clients.json"
    clients = json.loads(registry_path.read_text()) if registry_path.exists() else {}
    clients["worker"] = values["MQTT_WORKER_PASSWORD"]
    if device_id:
        device_id = str(UUID(device_id))
        clients.setdefault(device_id, secrets.token_urlsafe(36))
    private_write(registry_path, json.dumps(clients, indent=2) + "\n")
    # Password conversion happens inside a temporary container; stdin/stdout are
    # captured, no password in process arguments or tool output.
    plaintext = "".join(f"{user}:{password}\n" for user, password in clients.items()).encode()
    result = subprocess.run(["docker", "run", "--rm", "-i", "--entrypoint", "sh", "eclipse-mosquitto:2.0.22",
        "-c", "umask 077; cat > /tmp/passwords; mosquitto_passwd -U /tmp/passwords; cat /tmp/passwords"],
        input=plaintext, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True)
    hashed = directory / "mqtt-passwords"
    private_write(hashed, result.stdout.decode())
    # The broker bootstrap copies this private file and assigns container ownership.
    if device_id:
        private_write(directory / f"{device_id}-cloud.json", json.dumps({"device_id": device_id,
            "url": "ws://127.0.0.1:9001/mqtt", "username": device_id, "password": clients[device_id]}, indent=2))
    print("Credenziali MQTT locali predisposte; nessun segreto stampato.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--device-id", type=UUID)
    args = parser.parse_args()
    configure(str(args.device_id) if args.device_id else None)
