# Registra un dispositivo di prova per l’ambiente di sviluppo.
import json
import sys
from uuid import UUID
from django.core.management.base import BaseCommand, CommandError
from fleet.models import Device


# Comando Django usato dagli operatori. Registra un dispositivo di prova per l’ambiente di sviluppo.
class Command(BaseCommand):
    help = "Bind the existing Android UUID for local development; JSON on stdin."

    # Registra un dispositivo di prova per l’ambiente di sviluppo.
    def handle(self, *args, **options):
        data = json.load(sys.stdin)
        device_id = UUID(data["device_id"])
        name = data["name"].strip()
        if not name or len(name) > 120:
            raise CommandError("Invalid name")
        _, created = Device.objects.get_or_create(id=device_id, defaults={"name": name})
        self.stdout.write("Device registered." if created else "Existing device preserved.")
