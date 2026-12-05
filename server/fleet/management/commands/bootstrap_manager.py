# Predispone un gestore da un input riservato e richiede una scelta esplicita per ruotarne la password.
"""Explicit operator provisioning; credentials arrive on stdin, never in argv."""
import json
import sys

from django.contrib.auth import get_user_model, password_validation
from django.core.management.base import BaseCommand, CommandError
from django.db import transaction


# Comando Django usato dagli operatori. Predispone un gestore da un input riservato e richiede una scelta esplicita per ruotarne la password.
class Command(BaseCommand):
    help = "Provision a manager from stdin; existing passwords are preserved unless explicitly rotated."

    # Dichiara le opzioni che Django deve convalidare prima di eseguire il comando.
    def add_arguments(self, parser):
        parser.add_argument("--rotate-password", action="store_true")

    # Predispone un gestore da un input riservato e richiede una scelta esplicita per ruotarne la password.
    @transaction.atomic
    def handle(self, *args, **options):
        data = json.load(sys.stdin)
        User = get_user_model()
        username = data["username"]
        if not username or len(username) > 150:
            raise CommandError("Invalid username")
        user = User.objects.filter(username=username).first()
        if user and user.check_password(data["password"]):
            self.stdout.write("Existing manager preserved.")
            return
        if user and not options["rotate_password"]:
            raise CommandError("Existing password differs; explicit rotation required.")
        user = user or User(username=username)
        password_validation.validate_password(data["password"], user)
        user.set_password(data["password"])
        user.is_active = True
        user.save()
        self.stdout.write("Manager provisioned; credentials not printed.")
