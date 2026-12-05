# Esegue il ciclo di valutazione delle notifiche, della presenza e degli invii in coda.
import signal
import threading
from django.core.management.base import BaseCommand
from django.db import close_old_connections
from fleet.models import Device, EventLog
from django.utils import timezone
from django.db.models import Q
from fleet.notifications import process_events, evaluate_presence, dispatch_one


# Comando Django usato dagli operatori. Esegue il ciclo di valutazione delle notifiche, della presenza e degli invii in coda.
class Command(BaseCommand):
    help = "Process persistent notification rules and deliveries; separate from MQTT."

    # Dichiara le opzioni che Django deve convalidare prima di eseguire il comando.
    def add_arguments(self, parser):
        parser.add_argument("--once", action="store_true")

    # Esegue il ciclo di valutazione delle notifiche, della presenza e degli invii in coda.
    def handle(self, *args, **options):
        stopping = threading.Event()
        if not options["once"]:
            signal.signal(signal.SIGTERM, lambda *_: stopping.set())
            signal.signal(signal.SIGINT, lambda *_: stopping.set())
        self.stdout.write("Notification worker started; message bodies and secrets are not logged.")
        while not stopping.is_set():
            close_old_connections()
            try:
                process_events()
                from fleet.history_sync import sync_history
                sync_history(limit=100)
                for device_id in Device.objects.filter(enabled=True).values_list("id", flat=True):
                    evaluate_presence(device_id)
                if not stopping.is_set():
                    dispatch_one()
                    from fleet.event_location import enrich
                    candidate = EventLog.objects.filter(latitude__isnull=True,position_attempts__lt=12).exclude(
                        position_status='not_applicable').filter(Q(position_next_attempt__isnull=True)|Q(position_next_attempt__lte=timezone.now())).order_by('-occurred_at').first()
                    if candidate: enrich(candidate)
            except Exception as exc:
                self.stderr.write("Notification worker retry: " + type(exc).__name__)
                if options["once"]:
                    raise
            if options["once"]:
                return
            stopping.wait(2)
