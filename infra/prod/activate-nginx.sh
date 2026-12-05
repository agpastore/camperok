#!/bin/sh
# Attiva il virtual host dell’istanza dopo aver convalidato configurazione e percorsi installati.
set -eu
if [ "$#" -ne 1 ] || [ ! -f "$1" ]; then
    echo "Uso: $0 /percorso/camperok.conf" >&2
    exit 2
fi
source_file=$1
site=$(basename -- "$source_file")
case "$site" in
    camperok*.conf) ;;
    *) echo "Il nome del virtual host deve avere il formato camperok*.conf." >&2; exit 2 ;;
esac
available=/etc/nginx/sites-available/$site
enabled=/etc/nginx/sites-enabled/$site
renew_script=$(dirname "$0")/renew-nginx.sh
hook=/etc/letsencrypt/renewal-hooks/deploy/camperok-nginx
if [ -e "$available" ]; then
    cmp "$source_file" "$available"
else
    install -m 0644 "$source_file" "$available"
fi
if [ -e "$enabled" ]; then
    test "$(readlink -f "$enabled")" = "$available"
else
    ln -s "$available" "$enabled"
    if ! nginx -t; then
        rm "$enabled"
        exit 1
    fi
fi
nginx -t
if [ -e "$hook" ]; then
    cmp "$renew_script" "$hook"
else
    install -d -m 0755 "$(dirname "$hook")"
    install -m 0755 "$renew_script" "$hook"
fi
systemctl reload nginx
