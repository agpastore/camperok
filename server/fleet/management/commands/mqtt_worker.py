# Avvia la sessione MQTT del cloud, gestisce la ricezione e pubblica ricevute, comandi e credenziali del broker.
"""One bounded worker; all recoverable work is in Room/MySQL, not RAM."""
import json
import math
import queue
import signal
import threading
import time
from datetime import timedelta
from uuid import UUID

import paho.mqtt.client as mqtt
from paho.mqtt.packettypes import PacketTypes
from paho.mqtt.properties import Properties
from pydantic import ValidationError
from django.conf import settings
from django.core.management.base import BaseCommand
from django.db import close_old_connections
from django.utils import timezone
from fleet.ingestion import ingest_batch, accept_state, accept_result, receipt, command_payload, Rejected
from fleet.models import Device, RemoteCommand

PREFIX = "camperok/v1/devices/"


# Comando Django usato dagli operatori. Avvia la sessione MQTT del cloud, gestisce la ricezione e pubblica ricevute, comandi e credenziali del broker.
class Command(BaseCommand):
    help = "Run the authenticated MQTT 5 ingestion/command worker (single instance in dev)."

    # Avvia la sessione MQTT del cloud, gestisce la ricezione e pubblica ricevute, comandi e credenziali del broker.
    def handle(self, *args, **options):
        messages = queue.Queue(maxsize=128)
        stopping = threading.Event()
        client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id="worker", protocol=mqtt.MQTTv5)
        client.username_pw_set(settings.MQTT_USER, settings.MQTT_PASSWORD)
        client.max_inflight_messages_set(16)
        client.max_queued_messages_set(128)
        client.reconnect_delay_set(1, 30)

        # Sottoscrive le corsie MQTT previste e ripristina la ricezione dopo una riconnessione.
        def on_connect(c, userdata, flags, reason, properties):
            if not reason.is_failure:
                c.subscribe([(PREFIX + "+/" + lane, 1) for lane in ("telemetry", "events", "state", "command-results")])

        # Consegna alla pipeline MQTT solo i messaggi ricevuti sul topic e nell’intervallo di lavoro previsto.
        def on_message(c, userdata, message):
            if len(message.payload) > 131072 or message.retain:
                return
            try:
                messages.put_nowait((message.topic, message.payload))
            except queue.Full:
                pass  # No application receipt: Room will retry even after PUBACK.

        client.on_connect, client.on_message = on_connect, on_message
        signal.signal(signal.SIGTERM, lambda *_: stopping.set())
        signal.signal(signal.SIGINT, lambda *_: stopping.set())
        client.connect_async(settings.MQTT_HOST, settings.MQTT_PORT, keepalive=30, clean_start=True)
        client.loop_start()
        next_commands = 0.0
        next_auth = 0.0
        self.stdout.write("MQTT worker started; payloads and credentials are not logged.")
        try:
            while not stopping.is_set():
                close_old_connections()
                if time.monotonic() >= next_auth:
                    try:
                        from fleet.broker_credentials import publish
                        publish()
                    except Exception as exc:
                        self.stderr.write("Credential publication retry: " + type(exc).__name__)
                    next_auth = time.monotonic() + 2
                try:
                    topic, raw = messages.get(timeout=.25)
                except queue.Empty:
                    pass
                else:
                    self.process(client, topic, raw)
                if time.monotonic() >= next_commands and client.is_connected():
                    try:
                        self.publish_commands(client)
                    except Exception as exc:
                        self.stderr.write("Command dispatcher retry: " + type(exc).__name__)
                    next_commands = time.monotonic() + 2
        finally:
            client.disconnect()
            client.loop_stop()

    # Smista il messaggio validato per corsia e prepara la ricevuta applicativa corrispondente.
    def process(self, client, topic, raw):
        try:
            prefix, device_text, lane = topic.rsplit("/", 2)
            if prefix != PREFIX.rstrip("/") or lane not in ("telemetry", "events", "state", "command-results"):
                return
            device_id = UUID(device_text)
            if str(device_id) != device_text or not Device.objects.filter(id=device_id, enabled=True).exists():
                return
            payload = json.loads(raw)
            if not isinstance(payload, dict):
                return
            ref_key = "batch_id" if lane in ("events", "telemetry") else ("message_id" if lane == "state" else "command_id")
            reference = UUID(payload[ref_key])
        except (ValueError, KeyError, TypeError):
            return
        except Exception as exc:
            self.stderr.write("Identity lookup retry: " + type(exc).__name__)
            return
        try:
            if lane in ("telemetry", "events"):
                response = ingest_batch(device_id, lane, payload)
            elif lane == "state":
                response = accept_state(device_id, payload)
            else:
                response = accept_result(device_id, payload)
        except (Rejected, ValidationError) as exc:
            reason = str(exc) if isinstance(exc, Rejected) else "invalid_schema"
            response = receipt(device_id, reference, "rejected", reason)
        except Exception as exc:
            self.stderr.write("Storage retry: " + type(exc).__name__)
            response = receipt(device_id, reference, "retryable_error", "storage_unavailable")
        props = Properties(PacketTypes.PUBLISH)
        props.MessageExpiryInterval = 30
        client.publish(PREFIX + device_text + "/receipts", json.dumps(response), qos=1, retain=False, properties=props)

    # Trasmette i comandi ancora validi e aggiorna lo stato di quelli che scadono senza conferma.
    def publish_commands(self, client):
        now = timezone.now()
        RemoteCommand.objects.filter(status__in=["queued", "published"], expires_at__lte=now).update(status="unconfirmed")
        commands = RemoteCommand.objects.filter(status__in=["queued", "published"], expires_at__gt=now,
                                                device__enabled=True).order_by("issued_at")[:64]
        for command in commands:
            if command.last_published_at and now - command.last_published_at < timedelta(seconds=5):
                continue
            props = Properties(PacketTypes.PUBLISH)
            props.MessageExpiryInterval = max(1, math.ceil((command.expires_at - now).total_seconds()))
            info = client.publish(PREFIX + str(command.device_id) + "/commands", json.dumps(command_payload(command)),
                                  qos=1, retain=False, properties=props)
            info.wait_for_publish(timeout=5)
            if info.is_published():
                RemoteCommand.objects.filter(id=command.id, status__in=["queued", "published"]).update(
                    status="published", last_published_at=timezone.now())
