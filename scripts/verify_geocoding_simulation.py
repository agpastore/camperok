# Verifiche operative per gli esiti HTTP del geocoding simulato.
"""Real HTTP adapter checks against the local Postman contract subset; no real coordinates or key."""
import os,sys
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'server'))
os.environ['DJANGO_SETTINGS_MODULE']='camperok.test_settings'
import django
django.setup()
from django.test import override_settings
from fleet.event_location import reverse_geocode
with override_settings(GOOGLE_GEOCODING_API_KEY='TEST_ONLY',NOTIFICATION_ALLOW_LOCAL_MOCK=True,
        GOOGLE_GEOCODING_URL='http://127.0.0.1:4918/google/maps/api/geocode/json'):
    for latitude,expected in [(0,'resolved'),(1,'not_found'),(2,'provider_unavailable'),(3,'provider_unavailable'),
                              (4,'provider_unavailable'),(5,'provider_unavailable'),(6,'provider_unavailable')]:
        address,status=reverse_geocode(latitude,0)
        assert status==expected,(latitude,status)
        assert bool(address)==(status=='resolved')
    with override_settings(GOOGLE_GEOCODING_URL='http://127.0.0.1:1/google/maps/api/geocode/json'):
        assert reverse_geocode(0,0)==('','provider_unavailable')
    with override_settings(GOOGLE_GEOCODING_API_KEY=''):
        assert reverse_geocode(0,0)==('','not_configured')
print('PASS: success, no result, quota error, HTTP error, redirect rejection, invalid JSON, timeout, unreachable, missing key.')
