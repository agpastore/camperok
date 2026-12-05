# Prepara lo snapshot di autenticazione richiesto da Mosquitto prima del suo avvio.
from django.core.management.base import BaseCommand
from fleet.broker_credentials import publish
# Comando Django usato dagli operatori. Prepara lo snapshot di autenticazione richiesto da Mosquitto prima del suo avvio.
class Command(BaseCommand):
    # Prepara lo snapshot di autenticazione richiesto da Mosquitto prima del suo avvio.
    def handle(self,*args,**options):
        publish()
        self.stdout.write('Broker credential snapshot prepared; no secrets printed.')
