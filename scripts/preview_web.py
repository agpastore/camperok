# Avvia la dashboard web sintetica usata dalle prove browser.
"""Isolated web preview: SQLite synthetic account/events + existing local CH fixture.
Run only with WEB_DEV_TEST=1; never connects to the production database.
"""
import json, os, sys
from pathlib import Path
ROOT = Path(__file__).resolve().parents[1]
if os.getenv('WEB_DEV_TEST') != '1': raise SystemExit('Development opt-in required')
sys.path.insert(0, str(ROOT / 'server'))
os.environ['DJANGO_SETTINGS_MODULE'] = 'camperok.test_settings'
import django
django.setup()
from django.conf import settings
output = ROOT / 'artifacts/web-redesign'
output.mkdir(parents=True, exist_ok=True)
settings.DATABASES['default']['NAME'] = str(output / 'preview.sqlite3')
settings.ALLOWED_HOSTS = ['127.0.0.1', 'localhost']
settings.DEBUG = True
# No external services or credentials needed for a local UI preview.
settings.GOOGLE_MAPS_WEB_KEY = ''
from django.core.management import call_command
call_command('migrate', verbosity=0)
from django.contrib.auth import get_user_model
from django.utils import timezone
from fleet.models import Device, EventLog, PinGrant
user, _ = get_user_model().objects.get_or_create(username='web-demo')
user.set_password('local-fixture-only-not-real'); user.save()
fixture = json.loads((ROOT / 'artifacts/telemetry-fixture.json').read_text())
device, _ = Device.objects.get_or_create(pk=fixture['device'], defaults={'name': 'Il mio camper'})
device.armed = False; device.state_version = 26; device.tracking_state_version = 26
# Leave the synthetic device offline so local preview cannot submit commands.
device.last_seen_at = timezone.now() - timezone.timedelta(minutes=10)
device.movement_status = {'phase': 'off', 'radius_m': 50}; device.save()
PinGrant.objects.get_or_create(device=device, user=user, defaults={'created_revision': 1, 'installed': True})
for n, (kind, title) in enumerate([('disarmed','Sistema disattivato'), ('movement_started','Spostamento rilevato'), ('online','Telefono online'), ('armed','Sistema attivato')]):
    EventLog.objects.get_or_create(device=device, source_key='web-preview-'+kind, defaults={
        'kind':kind, 'title':title, 'occurred_at':timezone.now()-timezone.timedelta(hours=n+1),
        'details': {'origin':'local', 'distance_m':78, 'radius_m':50}, 'latitude':45.46, 'longitude':9.18,
        'position_at':timezone.now()-timezone.timedelta(hours=n+1), 'accuracy_m':12})
print('Synthetic preview: http://127.0.0.1:8018/ device='+str(device.pk), flush=True)
call_command('runserver','0.0.0.0:8018',use_reloader=False,verbosity=0)
