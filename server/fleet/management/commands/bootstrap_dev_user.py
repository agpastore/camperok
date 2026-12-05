# Crea o ripristina il gestore necessario all’ambiente di sviluppo.
import json
import sys
from django.contrib.auth import get_user_model
from django.core.management.base import BaseCommand, CommandError


# Comando Django usato dagli operatori. Crea o ripristina il gestore necessario all’ambiente di sviluppo.
class Command(BaseCommand):
    help = "Create a local development manager once; credentials are read from stdin."

    # Crea o ripristina il gestore necessario all’ambiente di sviluppo.
    def handle(self, *args, **options):
        data = json.load(sys.stdin)
        User = get_user_model()
        existing = User.objects.filter(username=data["username"]).first()
        if existing is not None:
            if not existing.check_password(data["password"]):
                raise CommandError("Existing account has different credentials; no changes made.")
            self.stdout.write("Existing user preserved.")
            return
        User.objects.create_user(username=data["username"], password=data["password"])
        self.stdout.write("Local manager created.")
