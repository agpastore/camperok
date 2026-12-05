# Crea i segreti minimi per Compose in sviluppo preservando eventuali valori già configurati.
"""Generate development secrets locally, without printing or overwriting them."""
import os
from pathlib import Path
import secrets

path = Path(__file__).resolve().parents[1] / "infra" / "dev" / ".env"
keys = ("MYSQL_PASSWORD", "MYSQL_ROOT_PASSWORD", "CLICKHOUSE_PASSWORD", "DJANGO_SECRET_KEY")
try:
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
except FileExistsError:
    raise SystemExit("File .env già presente: nessuna modifica.")
with os.fdopen(fd, "w") as stream:
    for key in keys:
        stream.write(f"{key}={secrets.token_urlsafe(36)}\n")
print("Creato infra/dev/.env con permessi 0600. Nessun segreto stampato.")
