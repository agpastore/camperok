#!/bin/sh
# Prepara i file del broker e, in produzione, ricarica password e ACL quando cambia la generazione pubblicata.
set -eu
mkdir -p /mosquitto/config /mosquitto/data
cp /bootstrap/mosquitto.conf /mosquitto/config/mosquitto.conf
# Sostituisce le copie leggibili dal broker solo dopo aver preparato entrambi i file della nuova generazione.
copy_auth() {
    auth_source="$1"
    cp "$auth_source/acl" /mosquitto/config/acl.next &&
    cp "$auth_source/passwords" /mosquitto/config/passwords.next &&
    chmod 600 /mosquitto/config/acl.next /mosquitto/config/passwords.next &&
    chown mosquitto:mosquitto /mosquitto/config/acl.next /mosquitto/config/passwords.next &&
    mv /mosquitto/config/acl.next /mosquitto/config/acl &&
    mv /mosquitto/config/passwords.next /mosquitto/config/passwords
}
if [ "${CAMPEROK_DYNAMIC_AUTH:-0}" != 1 ]; then
    cp /bootstrap/acl /mosquitto/config/acl
    cp /bootstrap/passwords /mosquitto/config/passwords
    chmod 600 /mosquitto/config/acl /mosquitto/config/passwords
    chown -R mosquitto:mosquitto /mosquitto/config /mosquitto/data
    exec mosquitto -c /mosquitto/config/mosquitto.conf
fi
# Fail closed if the durable snapshot is missing. Never restore revoked bootstrap keys.
auth_generation=$(readlink /auth/current)
copy_auth "/auth/$auth_generation"
chown -R mosquitto:mosquitto /mosquitto/config /mosquitto/data
mosquitto -c /mosquitto/config/mosquitto.conf &
broker_pid=$!
(
    while kill -0 "$broker_pid" 2>/dev/null; do
        sleep 1
        next_generation=$(readlink /auth/current) || continue
        if [ "$next_generation" != "$auth_generation" ]; then
            if copy_auth "/auth/$next_generation"; then
                kill -HUP "$broker_pid"
                auth_generation="$next_generation"
            fi
        fi
    done
) &
watcher_pid=$!
trap 'kill "$watcher_pid" "$broker_pid" 2>/dev/null || true' INT TERM
set +e
wait "$broker_pid"
result=$?
kill "$watcher_pid" 2>/dev/null
wait "$watcher_pid" 2>/dev/null
exit "$result"
