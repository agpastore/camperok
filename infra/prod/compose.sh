#!/bin/sh
# Esegue Compose dalla directory della release usando i segreti locali e i digest delle immagini.
set -eu
cd "$(dirname "$0")"
exec docker compose --env-file .env --env-file images.lock.env -f compose.yaml "$@"
