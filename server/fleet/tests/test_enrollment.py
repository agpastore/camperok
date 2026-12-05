# Prove di regressione per l’associazione del telefono e il rinnovo delle credenziali.
import json
import tempfile
import uuid
from unittest.mock import patch
from pathlib import Path
from datetime import timedelta
from django.test import TestCase, Client, override_settings
from django.core.exceptions import ValidationError
from django.utils import timezone
from fleet.models import Device, User, DeviceEnrollment, DeviceCredential, PinGrant
from fleet.access import token_hash, grant_pin
from fleet import device_enrollment as e
from fleet.broker_credentials import publish

# Suite di regressione dedicata a associazione del telefono.
@override_settings(PUBLIC_BASE_URL='https://camperok.example')
class EnrollmentTests(TestCase):
    # Predispone fixture e stato iniziale isolati per ciascuna prova.
    def setUp(self):
        self.owner=User.objects.create_user('owner',password='test-only')
        self.device=Device.objects.create(name='Existing',access_token_hash=token_hash('old-'+'a'*48),state_version=12,access_revision=4)
        self.grant=grant_pin(self.device.pk,self.owner.pk,self.owner)
        self.rid=uuid.uuid4();self.secret='b'*64
        self.start=e.start(self.rid,self.device.pk,self.secret,'fixture')
    # Autorizza il telefono, prepara credenziali provvisorie e le collega al ticket senza revocare subito quelle precedenti.
    def approve(self):
        return e.approve(self.rid,self.owner,'Ignored','Ignored')
    # Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per associazione del telefono.
    def config(self):return e.status(self.rid,self.secret)['config']
    # Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata.
    def test_start_is_idempotent_and_does_not_register_or_rotate(self):
        self.assertRegex(self.start['code'], r'^[0-9]{8}$')
        self.assertEqual(e.start(self.rid,self.device.pk,self.secret,'fixture'),self.start)
        self.assertEqual(e.lookup(self.start['code']).pk,self.rid)
        self.assertEqual(e.status(self.rid,self.secret),{'status':'waiting'})
        self.assertEqual(DeviceCredential.objects.count(),0)
        with self.assertRaises(ValidationError):e.start(self.rid,uuid.uuid4(),self.secret,'fixture')
        with self.assertRaises(ValidationError):e.status(self.rid,'c'*64)
    # Verifica la conservazione dei dati e dello stato già registrati e la distinzione fra zero, valore mancante e dato non disponibile.
    def test_eight_digit_code_preserves_leading_zero_and_retries_collision(self):
        replacement='01234567' if self.start['code']!='01234567' else '07654321'
        digits=[int(x) for x in self.start['code']+replacement]
        with patch('fleet.device_enrollment.secrets.randbelow',side_effect=digits):
            result=e.start(uuid.uuid4(),uuid.uuid4(),'c'*64,'fixture')
        self.assertEqual(result['code'],replacement)
        self.client.force_login(self.owner)
        response=self.client.post('/enrollment/',{'code':replacement})
        self.assertRedirects(response,f'/enrollment/{e.lookup(replacement).pk}/')
    # Verifica la gestione di scadenze, durata e freschezza dei dati.
    def test_existing_twelve_digit_ticket_remains_usable_until_expiry(self):
        legacy='012345678901'
        DeviceEnrollment.objects.filter(pk=self.rid).update(code_hash=e.fingerprint(legacy),code_cipher=e.cipher().encrypt(legacy.encode()).decode())
        self.assertEqual(e.start(self.rid,self.device.pk,self.secret,'fixture')['code'],legacy)
        self.client.force_login(self.owner)
        self.assertRedirects(self.client.post('/enrollment/',{'code':legacy}),f'/enrollment/{self.rid}/')
        DeviceEnrollment.objects.filter(pk=self.rid).update(expires_at=timezone.now()-timedelta(seconds=1))
        self.assertIsNone(e.lookup(legacy))
    # Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse.
    def test_web_rejects_wrong_code_lengths_and_non_ascii_digits(self):
        self.client.force_login(self.owner)
        for code in ('123456','1234567','123456789','12345678901','１２３４５６７８'):
            self.assertEqual(self.client.post('/enrollment/',{'code':code}).status_code,200)
        self.assertEqual(DeviceCredential.objects.count(),0)
    # Verifica la conservazione dei dati e dello stato già registrati e il controllo dei permessi e dell’identità associata all’operazione.
    def test_two_phase_commit_preserves_identity_pins_and_old_credentials_until_complete(self):
        self.approve();config=self.config()
        self.device.refresh_from_db()
        self.assertEqual(self.device.access_token_hash,token_hash('old-'+'a'*48))
        self.assertFalse(self.device.legacy_mqtt_revoked)
        self.assertEqual(config['device_id'],str(self.device.pk))
        self.assertNotEqual(config['username'],str(self.device.pk))
        self.assertEqual(self.config(),config)
        e.complete(self.rid,self.secret,config['access_token'])
        e.complete(self.rid,self.secret,config['access_token'])
        self.device.refresh_from_db()
        self.assertEqual(self.device.name,'Existing');self.assertEqual(self.device.state_version,12)
        self.assertEqual(self.device.access_revision,5)
        self.assertTrue(PinGrant.objects.filter(pk=self.grant.pk,revoked_revision=None).exists())
        self.assertEqual(self.device.access_token_hash,token_hash(config['access_token']))
        self.assertTrue(self.device.legacy_mqtt_revoked)
        self.assertEqual(e.status(self.rid,self.secret),{'status':'completed'})
        self.assertEqual(DeviceCredential.objects.get().config_cipher,'')
    # Verifica la revoca delle autorizzazioni e dei riferimenti collegati e la gestione di scadenze, durata e freschezza dei dati.
    def test_expiry_and_cancellation_never_revoke_old_key(self):
        self.approve();config=self.config()
        e.cancel(self.rid,self.owner)
        self.assertEqual(e.status(self.rid,self.secret),{'status':'expired'})
        with self.assertRaises(ValidationError):e.complete(self.rid,self.secret,config['access_token'])
        self.device.refresh_from_db();self.assertFalse(self.device.legacy_mqtt_revoked)
        self.assertEqual(self.device.access_token_hash,token_hash('old-'+'a'*48))
    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_new_phone_created_only_after_web_approval(self):
        device_id=uuid.uuid4();request_id=uuid.uuid4()
        e.start(request_id,device_id,self.secret,'fixture')
        self.assertFalse(Device.objects.filter(pk=device_id).exists())
        e.approve(request_id,self.owner,'New camper','Panel')
        self.assertEqual(Device.objects.get(pk=device_id).phone_name,'Panel')
        self.assertFalse(Device.objects.get(pk=device_id).access_token_hash)
    # Verifica la gestione di scadenze, durata e freschezza dei dati.
    def test_expired_request_cannot_create_device(self):
        DeviceEnrollment.objects.filter(pk=self.rid).update(expires_at=timezone.now()-timedelta(seconds=1))
        with self.assertRaises(ValidationError):self.approve()
        self.assertEqual(e.status(self.rid,self.secret),{'status':'expired'})
        self.assertIsNone(e.lookup(self.start['code']))
    # Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata e il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse.
    def test_duplicate_pending_approval_rejected_and_repeated_approval_idempotent(self):
        self.approve();self.approve();self.assertEqual(DeviceCredential.objects.count(),1)
        other=uuid.uuid4();e.start(other,self.device.pk,'c'*64,'fixture')
        with self.assertRaises(ValidationError):e.approve(other,self.owner,'Ignored','')
    # Verifica il comportamento quando l’operazione viene interrotta o disabilitata.
    def test_disabled_manager_or_device_cannot_complete(self):
        self.approve();config=self.config()
        User.objects.filter(pk=self.owner.pk).update(is_active=False)
        self.assertEqual(e.status(self.rid,self.secret),{'status':'expired'})
        with self.assertRaises(ValidationError):e.complete(self.rid,self.secret,config['access_token'])
    # Verifica il controllo dei permessi e dell’identità associata all’operazione e le risposte del trasporto e gli esiti prodotti per il chiamante.
    def test_http_contract_public_poll_needs_secret_and_commit_needs_new_token(self):
        url='/api/v1/enrollment/'
        body={'request_id':str(self.rid),'request_secret':self.secret}
        response=self.client.post(url+'status',json.dumps(body),content_type='application/json')
        self.assertEqual(response.json(),{'status':'waiting'});self.assertEqual(response['Cache-Control'],'no-store')
        response=self.client.post(url+'status',json.dumps({**body,'request_secret':'f'*64}),content_type='application/json')
        self.assertEqual(response.status_code,403)
        self.approve();config=self.config()
        self.assertEqual(self.client.get('/api/v1/device-access/policy',HTTP_AUTHORIZATION='Bearer '+config['access_token']).status_code,401)
        response=self.client.post(url+'complete',json.dumps({**body,'access_token':'z'*64}),content_type='application/json')
        self.assertEqual(response.status_code,403)
        response=self.client.post(url+'complete',json.dumps({**body,'access_token':config['access_token']}),content_type='application/json')
        self.assertEqual(response.status_code,200)
        self.assertEqual(self.client.get('/api/v1/device-access/policy',HTTP_AUTHORIZATION='Bearer '+config['access_token']).status_code,200)
        self.assertEqual(self.client.get('/api/v1/device-access/policy',HTTP_AUTHORIZATION='Bearer old-'+'a'*48).status_code,401)
    # Verifica il controllo dei permessi e dell’identità associata all’operazione.
    def test_web_requires_login_csrf_and_confirmation(self):
        url=f'/enrollment/{self.rid}/'
        self.assertEqual(self.client.get(url).status_code,302)
        client=Client(enforce_csrf_checks=True);client.force_login(self.owner)
        page=client.get(url);self.assertContains(page,'Rinnova il collegamento')
        self.assertEqual(client.post(url,{'confirm':'on'}).status_code,403)
        self.client.force_login(self.owner)
        self.assertContains(self.client.post(url,{}),'Questo campo è obbligatorio')
        self.assertEqual(DeviceCredential.objects.count(),0)
        self.assertEqual(self.client.post(url,{'confirm':'on'}).status_code,302)
        self.assertEqual(DeviceCredential.objects.count(),1)
    # Verifica la conservazione dei dati e dello stato già registrati e la revoca delle autorizzazioni e dei riferimenti collegati.
    def test_broker_snapshot_preserves_bootstrap_and_revokes_acl_after_commit(self):
        with tempfile.TemporaryDirectory() as folder:
            seed=Path(folder)/'seed';seed.write_text('worker:'+e.password_hash('worker-secret')+'\n'+str(self.device.pk)+':'+e.password_hash('old-secret')+'\n')
            root=Path(folder)/'auth'
            with override_settings(MQTT_AUTH_DIRECTORY=str(root),MQTT_AUTH_SEED=str(seed)):
                publish();initial=(root/'current/passwords').read_text()
                self.assertIn(str(self.device.pk)+':',initial)
                self.approve();config=self.config();publish()
                self.assertIn(config['username']+':',(root/'current/passwords').read_text())
                self.assertIn(str(self.device.pk)+':',(root/'current/passwords').read_text())
                e.complete(self.rid,self.secret,config['access_token']);publish()
                self.assertNotIn(str(self.device.pk)+':',(root/'current/passwords').read_text())
                acl=(root/'current/acl').read_text()
                self.assertNotIn('user '+str(self.device.pk)+'\n',acl)
                self.assertNotIn('pattern ',acl)
                self.assertIn('user '+config['username'],acl)
                self.assertNotIn(config['password'],(root/'current/passwords').read_text())
    # Verifica la revoca delle autorizzazioni e dei riferimenti collegati e lo stato iniziale e i valori prodotti durante la preparazione.
    def test_second_rotation_revokes_first_generation_only_on_confirmation(self):
        self.approve();first=self.config();e.complete(self.rid,self.secret,first['access_token'])
        rid=uuid.uuid4();e.start(rid,self.device.pk,'c'*64,'fixture');e.approve(rid,self.owner,'','')
        second=e.status(rid,'c'*64)['config']
        self.assertIsNone(DeviceCredential.objects.get(pk=first['credential_id']).revoked_at)
        e.complete(rid,'c'*64,second['access_token'])
        self.assertIsNotNone(DeviceCredential.objects.get(pk=first['credential_id']).revoked_at)
        with self.assertRaises(ValidationError):e.complete(self.rid,self.secret,first['access_token'])

    # Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata e il corretto rispetto dei limiti configurati.
    def test_rate_limit_bounds_new_requests_but_allows_retry_of_existing_ticket(self):
        for _ in range(29):e.start(uuid.uuid4(),uuid.uuid4(),'c'*64,'fixture')
        with self.assertRaises(ValidationError):e.start(uuid.uuid4(),uuid.uuid4(),'d'*64,'fixture')
        self.assertEqual(e.start(self.rid,self.device.pk,self.secret,'fixture'),self.start)
