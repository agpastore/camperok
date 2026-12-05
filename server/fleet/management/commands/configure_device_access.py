# Configura le credenziali API del telefono per la sincronizzazione delle abilitazioni PIN.
"""Configure a dedicated random HTTPS device token from stdin, never from argv."""
import json
import sys
from uuid import UUID
from django.core.management.base import BaseCommand, CommandError
from django.db import transaction
from fleet.models import Device
from fleet.access import token_hash


# Comando Django usato dagli operatori. Configura le credenziali API del telefono per la sincronizzazione delle abilitazioni PIN.
class Command(BaseCommand):
    # Dichiara le opzioni che Django deve convalidare prima di eseguire il comando.
    def add_arguments(self, parser):
        parser.add_argument('--rotate', action='store_true')

    # Configura le credenziali API del telefono per la sincronizzazione delle abilitazioni PIN.
    def handle(self, *args, **options):
        data = json.load(sys.stdin)
        token = data['access_token']
        if not isinstance(token, str) or not 40 <= len(token) <= 128 or not token.isascii():
            raise CommandError('Expected a random device token of at least 40 characters')
        with transaction.atomic():
            device = Device.objects.select_for_update().get(id=UUID(data['device_id']), enabled=True)
            hashed = token_hash(token)
            if device.access_token_hash and device.access_token_hash != hashed and not options['rotate']:
                raise CommandError('Existing device token preserved; rotation must be explicit')
            if Device.objects.exclude(id=device.id).filter(access_token_hash=hashed).exists():
                raise CommandError('Token already assigned')
            device.access_token_hash = hashed
            device.save(update_fields=['access_token_hash'])
        self.stdout.write('Device HTTPS access configured; no secret printed.')
