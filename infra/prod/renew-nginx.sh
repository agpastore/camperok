#!/bin/sh
# Convalida e ricarica Nginx quando Certbot rinnova il certificato in uso dall’istanza.
set -eu
# Certbot imposta RENEWED_LINEAGE dopo il rinnovo di un certificato.
if [ -n "${RENEWED_LINEAGE:-}" ]; then
    /usr/sbin/nginx -t
    if /usr/bin/systemctl is-active --quiet nginx; then
        /usr/bin/systemctl reload nginx
    fi
fi
