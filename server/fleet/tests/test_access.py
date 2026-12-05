# Prove di regressione per accessi, PIN e revisione delle concessioni.
import json
import uuid
from unittest.mock import patch
from datetime import timedelta
from django.contrib.auth import get_user_model
from django.core.exceptions import ValidationError
from django.test import TestCase, Client
from django.utils import timezone
from fleet.models import Device, PinGrant, PinActivation, AccessAudit
from fleet.access import grant_pin, revoke_pin, policy, acknowledge, token_hash, activation_code, activation_hash, redeem_activation, valid_historical_grant
from contracts import EventAdapter


# Suite di regressione dedicata a abilitazioni PIN.
class AccessTests(TestCase):
    # Predispone fixture e stato iniziale isolati per ciascuna prova.
    def setUp(self):
        self.manager = get_user_model().objects.create_user('manager', password='A-long-test-secret-942')
        self.other = get_user_model().objects.create_user('other', password='Another-long-test-secret-931')
        self.token = 'test-only-' + 'a' * 48
        self.device = Device.objects.create(name='Fixture', access_token_hash=token_hash(self.token))
        self.grant = grant_pin(self.device.id, self.manager.id, self.manager)

    # Verifica il controllo dei permessi e dell’identità associata all’operazione.
    def test_device_token_is_scoped_and_not_web_auth(self):
        Device.objects.create(name='Other device')
        self.assertEqual(self.client.get('/api/v1/device-access/policy').status_code, 401)
        headers = {'HTTP_AUTHORIZATION': 'Bearer ' + self.token}
        result = self.client.get('/api/v1/device-access/policy', **headers)
        self.assertEqual(result.status_code, 200)
        self.assertEqual(result['Cache-Control'], 'no-store')
        self.assertEqual(result.json()['device_id'], str(self.device.id))
        self.assertNotIn(self.token, result.content.decode())
        self.assertEqual(self.client.get('/api/v1/devices', **headers).status_code, 401)
        self.client.force_login(self.manager)
        self.assertEqual(self.client.get('/api/v1/device-access/policy').status_code, 401)

    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_ack_checks_revision_and_grant_scope(self):
        other_device = Device.objects.create(name='Other device')
        other_grant = grant_pin(other_device.id, self.other.id, self.manager)
        for revision, installed in [(0, []), (1, [other_grant.id])]:
            with self.assertRaises(ValidationError):
                acknowledge(self.device.id, revision, installed)
        acknowledge(self.device.id, 1, [self.grant.id])
        self.grant.refresh_from_db()
        self.assertTrue(self.grant.installed)
        revoke_pin(self.grant.id, self.manager)
        self.grant.refresh_from_db()
        self.assertTrue(self.grant.installed)  # Revocation is not falsely reported as applied.
        acknowledge(self.device.id, 2, [])
        self.grant.refresh_from_db()
        self.assertFalse(self.grant.installed)

    # Verifica la revoca delle autorizzazioni e dei riferimenti collegati e l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata.
    def test_revocation_is_idempotent_and_historical_offline_action_is_valid(self):
        revoke_pin(self.grant.id, self.manager)
        revoke_pin(self.grant.id, self.manager)
        self.device.refresh_from_db()
        self.assertEqual(self.device.access_revision, 2)
        self.assertTrue(valid_historical_grant(self.device.id, self.manager.id, self.grant.id, 1))
        self.assertFalse(valid_historical_grant(self.device.id, self.manager.id, self.grant.id, 2))
        self.assertFalse(valid_historical_grant(self.device.id, self.other.id, self.grant.id, 1))
        self.assertFalse(valid_historical_grant(self.device.id, self.manager.id, self.grant.id, 100))
        self.assertEqual(policy(self.device.id)['grants'], [])

    # Verifica la revoca delle autorizzazioni e dei riferimenti collegati e il controllo dei permessi e dell’identità associata all’operazione.
    def test_disabling_user_revokes_pins_and_reenabling_does_not_restore_them(self):
        self.manager.is_active = False
        self.manager.save()
        self.assertEqual(policy(self.device.id)['revision'], 2)
        self.assertEqual(policy(self.device.id)['grants'], [])
        self.manager.is_active = True
        self.manager.save()
        self.assertEqual(policy(self.device.id)['grants'], [])
        new = grant_pin(self.device.id, self.manager.id, self.other)
        self.assertNotEqual(new.id, self.grant.id)

    # Verifica il comportamento quando l’operazione viene interrotta o disabilitata.
    def test_last_manager_cannot_be_disabled(self):
        self.other.is_active = False
        self.other.save()
        self.manager.is_active = False
        with self.assertRaises(ValidationError):
            self.manager.save()
        self.manager.refresh_from_db()
        self.assertTrue(self.manager.is_active)

    # Verifica l’applicazione della modifica e i suoi effetti sullo stato successivo.
    def test_profile_change_updates_labels_and_bumps_policy(self):
        self.manager.first_name = 'Mario'
        self.manager.save()
        self.assertEqual(policy(self.device.id)['revision'], 2)
        self.assertEqual(policy(self.device.id)['grants'][0]['label'], 'Mario')
        with self.assertRaises(ValidationError):
            grant_pin(self.device.id, self.manager.id, self.manager)

    # Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata.
    def test_activation_is_one_use_and_retry_with_same_request_is_safe(self):
        code = activation_code(self.grant.id, self.manager)
        self.assertRegex(code, r'^[0-9]{8}$')
        request = uuid.uuid4()
        first = redeem_activation(self.device.id, code, request)
        self.assertEqual(first['grant_id'], str(self.grant.id))
        self.assertEqual(redeem_activation(self.device.id, code, request), first)
        self.assertIsNone(redeem_activation(self.device.id, code, uuid.uuid4()))
        self.assertNotIn(code, PinActivation.objects.get(grant=self.grant).code_hash)
        self.assertEqual(AccessAudit.objects.filter(action='activation_redeemed').count(), 1)

    # Verifica la conservazione dei dati e dello stato già registrati e la distinzione fra zero, valore mancante e dato non disponibile.
    def test_eight_digit_activation_keeps_leading_zero_and_avoids_other_user_collision(self):
        other_grant=grant_pin(self.device.id,self.other.id,self.manager)
        with patch('fleet.access.secrets.randbelow',side_effect=[int(x) for x in '012345670123456707654321']):
            first=activation_code(self.grant.id,self.manager)
            second=activation_code(other_grant.id,self.manager)
        self.assertEqual(first,'01234567');self.assertEqual(second,'07654321')
        headers={'HTTP_AUTHORIZATION':'Bearer '+self.token}
        for code,grant in [(first,self.grant),(second,other_grant)]:
            response=self.client.post('/api/v1/device-access/activate',json.dumps({'code':code,'request_id':str(uuid.uuid4())}),content_type='application/json',**headers)
            self.assertEqual(response.status_code,200)
            self.assertEqual(response.json()['grant_id'],str(grant.pk))

    # Verifica la compatibilità con versioni, schemi o dati precedenti.
    def test_legacy_activation_is_accepted_only_while_ticket_valid(self):
        activation_code(self.grant.id,self.manager)
        old='012345678901'
        PinActivation.objects.filter(grant=self.grant).update(code_hash=activation_hash(old))
        payload={'code':old,'request_id':str(uuid.uuid4())}
        headers={'HTTP_AUTHORIZATION':'Bearer '+self.token}
        self.assertEqual(self.client.post('/api/v1/device-access/activate',json.dumps(payload),content_type='application/json',**headers).status_code,200)
        PinActivation.objects.filter(grant=self.grant).update(expires_at=timezone.now()-timedelta(seconds=1))
        self.assertEqual(self.client.post('/api/v1/device-access/activate',json.dumps(payload),content_type='application/json',**headers).status_code,403)

    # Verifica il controllo dei permessi e dell’identità associata all’operazione e il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse.
    def test_activation_rejects_pin_length_and_wrong_code_lengths(self):
        headers={'HTTP_AUTHORIZATION':'Bearer '+self.token}
        for code in ('123456','1234567','123456789','１２３４５６７８'):
            response=self.client.post('/api/v1/device-access/activate',json.dumps({'code':code,'request_id':str(uuid.uuid4())}),content_type='application/json',**headers)
            self.assertEqual(response.status_code,422)

    # Verifica la revoca delle autorizzazioni e dei riferimenti collegati e la gestione di scadenze, durata e freschezza dei dati.
    def test_activation_expiry_revocation_and_persistent_throttle(self):
        code = activation_code(self.grant.id, self.manager)
        PinActivation.objects.filter(grant=self.grant).update(expires_at=timezone.now()-timedelta(seconds=1))
        self.assertIsNone(redeem_activation(self.device.id, code, uuid.uuid4()))
        code = activation_code(self.grant.id, self.manager)
        for _ in range(4):
            self.assertIsNone(redeem_activation(self.device.id, 'not-a-code', uuid.uuid4()))
        self.assertIsNone(redeem_activation(self.device.id, code, uuid.uuid4()))
        self.device.refresh_from_db()
        self.assertEqual(self.device.access_failures, 5)
        self.assertGreater(self.device.access_blocked_until, timezone.now())
        Device.objects.filter(pk=self.device.pk).update(access_blocked_until=None)
        revoke_pin(self.grant.id, self.manager)
        self.assertIsNone(redeem_activation(self.device.id, code, uuid.uuid4()))

    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_api_activation_and_ack(self):
        code = activation_code(self.grant.id, self.manager)
        headers = {'HTTP_AUTHORIZATION': 'Bearer '+self.token}
        result = self.client.post('/api/v1/device-access/activate', json.dumps({'code':code, 'request_id':str(uuid.uuid4())}), content_type='application/json', **headers)
        self.assertEqual(result.status_code, 200)
        self.assertEqual(result.json()['user_id'], str(self.manager.id))
        self.assertEqual(self.client.post('/api/v1/device-access/ack', json.dumps({'revision':1, 'installed':[str(self.grant.id)]}), content_type='application/json', **headers).status_code, 200)
        self.device.enabled = False
        self.device.save()
        self.assertEqual(self.client.get('/api/v1/device-access/policy', **headers).status_code, 401)

    # Verifica il controllo dei permessi e dell’identità associata all’operazione e l’applicazione della modifica e i suoi effetti sullo stato successivo.
    def test_web_changes_require_login_post_and_csrf(self):
        url = f'/pins/{self.grant.id}/revoke/'
        self.assertEqual(self.client.post(url).status_code, 302)
        client = Client(enforce_csrf_checks=True)
        client.force_login(self.manager)
        self.assertEqual(client.get(url).status_code, 405)
        self.assertEqual(client.post(url).status_code, 403)
        page = client.get(f'/devices/{self.device.id}/access/')
        self.assertContains(page, 'Codice di associazione')
        self.assertEqual(client.post(url, HTTP_X_CSRFTOKEN=client.cookies['csrftoken'].value).status_code, 302)

    # Verifica la compatibilità con versioni, schemi o dati precedenti e l’applicazione della modifica e i suoi effetti sullo stato successivo.
    def test_legacy_event_canonical_form_is_unchanged(self):
        base = {'schema_version':1, 'event_id':str(uuid.uuid4()), 'device_id':str(self.device.id), 'boot_id':'test', 'observed_at':'2026-10-19T10:00:00Z'}
        local = {**base, 'type':'arming_changed', 'payload':{'armed':True,'state_version':1,'actor_user_id':str(self.manager.id),'pin_credential_id':str(self.grant.id),'command_id':None,'origin':'local_pin'}}
        config = {**base, 'type':'configuration_changed', 'payload':{'config_version':2,'actor_user_id':str(self.manager.id)}}
        for event in (local, config):
            self.assertEqual(EventAdapter.validate_python(event).model_dump(mode='json')['payload'], event['payload'])


# Suite di regressione dedicata a abilitazioni PIN.
class AccessPageTests(TestCase):
    # Verifica il controllo dei permessi e dell’identità associata all’operazione e la selezione dei risultati e la coerenza di ordine e filtri.
    def test_enable_menu_lists_only_users_without_active_pin(self):
        manager = get_user_model().objects.create_user('holder')
        free = get_user_model().objects.create_user('free')
        device = Device.objects.create(name='Camper')
        grant = grant_pin(device.id, manager.id, manager)
        self.client.force_login(manager)
        page = self.client.get(f'/devices/{device.id}/access/')
        self.assertEqual([u.username for u in page.context['managers']], ['free'])
        self.assertContains(page, 'data-confirm="Revocare il PIN di holder?')
        revoke_pin(grant.id, manager)
        page = self.client.get(f'/devices/{device.id}/access/')
        self.assertEqual([u.username for u in page.context['managers']], ['free', 'holder'])
        self.assertContains(page, 'PIN revocato')
