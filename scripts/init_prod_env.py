# Prepara credenziali, riferimenti immutabili delle immagini e bootstrap MQTT di una release.
"""Initialize private production credentials and immutable base-image references.

Run on the deployment host from /opt/camperok/current. No credentials are printed.
Existing credentials are reused. Device provisioning is an explicit later step.
"""
import argparse
import json
import os
from pathlib import Path
import secrets
import subprocess
from urllib.parse import urlsplit
from uuid import UUID

ROOT = Path(__file__).resolve().parents[1]
DIRECTORY = ROOT / "infra/prod"


# Scrive il risultato in un file privato limitando i permessi all’utente che esegue lo script.
def private_write(path, content):
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    os.fchmod(fd, 0o600)
    with os.fdopen(fd, "w") as stream:
        stream.write(content)


# Legge i valori delle variabili da un file ambiente senza stampare le credenziali.
def env_read(path):
    return dict(line.split("=", 1) for line in path.read_text().splitlines()
                if line and not line.startswith("#")) if path.exists() else {}


# Prepara credenziali, riferimenti immutabili delle immagini e bootstrap MQTT di una release.
def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--release", required=True)
    parser.add_argument("--public-url", help="Origine HTTPS pubblica, richiesta al primo avvio")
    parser.add_argument("--device-id", type=UUID)
    args = parser.parse_args()
    if not args.release or any(c not in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._-" for c in args.release):
        parser.error("Release must be a valid image tag")
    values = env_read(DIRECTORY / ".env")
    public_url = (args.public_url or values.get("PUBLIC_BASE_URL", "")).rstrip("/")
    origin = urlsplit(public_url)
    if (origin.scheme != "https" or not origin.hostname or origin.username is not None
            or origin.path or origin.query or origin.fragment or public_url != f"https://{origin.netloc}"):
        parser.error("--public-url deve indicare un’origine HTTPS senza percorso o credenziali")
    directory = DIRECTORY / "secrets"
    directory.mkdir(parents=True, exist_ok=True, mode=0o700)
    os.chmod(directory, 0o700)
    for key in ("DJANGO_SECRET_KEY", "MYSQL_PASSWORD", "MYSQL_ROOT_PASSWORD", "CLICKHOUSE_PASSWORD", "MQTT_WORKER_PASSWORD"):
        values.setdefault(key, secrets.token_urlsafe(48))
    values["CAMPEROK_RELEASE"] = args.release
    values["PUBLIC_BASE_URL"] = public_url
    private_write(DIRECTORY / ".env", "".join(f"{k}={v}\n" for k, v in values.items()))
    lock_path = DIRECTORY / "images.lock.env"
    images = env_read(lock_path)
    for key, tag in {"PYTHON_IMAGE": "python:3.13-slim-trixie", "MYSQL_IMAGE": "mysql:8.4",
                     "CLICKHOUSE_IMAGE": "clickhouse/clickhouse-server:26.8", "MOSQUITTO_IMAGE": "eclipse-mosquitto:2.0.22"}.items():
        if key not in images:
            subprocess.run(["docker", "pull", tag], check=True)
            digests = json.loads(subprocess.check_output(["docker", "image", "inspect", tag, "--format", "{{json .RepoDigests}}"], text=True))
            if not digests or "@sha256:" not in digests[0]:
                raise RuntimeError("Missing immutable image digest")
            images[key] = digests[0]
            private_write(lock_path, "".join(f"{k}={v}\n" for k, v in images.items()))
    registry = directory / "mqtt-clients.json"
    clients = json.loads(registry.read_text()) if registry.exists() else {}
    clients["worker"] = values["MQTT_WORKER_PASSWORD"]
    if args.device_id:
        device = str(args.device_id)
        clients.setdefault(device, secrets.token_urlsafe(36))
        config_path = directory / f"{device}-cloud.json"
        config = json.loads(config_path.read_text()) if config_path.exists() else {}
        config.update({"device_id": device, "url": origin._replace(scheme="wss", path="/mqtt").geturl(),
                       "username": device, "password": clients[device]})
        private_write(config_path, json.dumps(config, indent=2))
    private_write(registry, json.dumps(clients, indent=2))
    plaintext = "".join(f"{user}:{password}\n" for user, password in clients.items()).encode()
    converted = subprocess.run(["docker", "run", "--rm", "-i", "--network", "none", "--memory", "64m", "--entrypoint", "sh", images["MOSQUITTO_IMAGE"],
        "-c", "umask 077; cat > /tmp/passwords; mosquitto_passwd -U /tmp/passwords; cat /tmp/passwords"],
        input=plaintext, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True)
    private_write(directory / "mqtt-passwords", converted.stdout.decode())
    access = directory / "accesso-web.json"
    web_access = json.loads(access.read_text()) if access.exists() else {
        "username": "gestore", "password": secrets.token_urlsafe(30),
    }
    web_access["url"] = public_url
    private_write(access, json.dumps(web_access, indent=2))
    print("Production credentials and image lock prepared; no secrets printed.")


if __name__ == "__main__":
    main()
