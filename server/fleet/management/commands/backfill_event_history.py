# Completa lo storico esistente senza generare nuovi invii.
from django.core.management.base import BaseCommand
from fleet.history_sync import sync_history

# Comando Django usato dagli operatori. Completa lo storico esistente senza generare nuovi invii.
class Command(BaseCommand):
    help='Copy retained events into the durable journal without replaying notifications.'
    # Completa lo storico esistente senza generare nuovi invii.
    def handle(self,*args,**options):
        total=0
        while True:
            count=sync_history()
            total+=count
            if not count:break
        self.stdout.write(f'History backfill completed: {total} source records processed; no notifications sent.')
