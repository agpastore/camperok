# Prove di regressione per la rimozione dell’utente e la revoca degli accessi correlati.
import json
import uuid
from unittest.mock import patch

from django.contrib.admin.sites import AdminSite
from django.core.exceptions import ValidationError
from django.test import Client, RequestFactory, TestCase
from django.utils import timezone

from fleet.access import (acknowledge, activation_code, delete_user, grant_pin,
                          policy, redeem_activation, token_hash, valid_historical_grant)
from fleet.admin import GlobalUserAdmin
from fleet.models import (AccessAudit, Device, EventLog, NotificationJob,
                          NotificationPolicy, NotificationTarget, PinActivation,
                          PinGrant, RemoteCommand, User, WebPushSubscription)


# Suite di regressione dedicata a ciclo di vita dell’account.
class UserDeletionTests(TestCase):
    # Predispone fixture e stato iniziale isolati per ciascuna prova.
    def setUp(self):
        self.owner = User.objects.create_user('owner', password='owner-test-only')
        self.target = User.objects.create_user('former', password='former-test-only',
                                              first_name='Nome', last_name='Prova', email='former@example.invalid')
        self.token = 'device-test-only-' + 'a' * 48
        self.device = Device.objects.create(name='Fixture', armed=False, state_version=7,
                                            access_token_hash=token_hash(self.token))
        self.grant = grant_pin(self.device.pk, self.target.pk, self.owner)
        acknowledge(self.device.pk, 1, [self.grant.pk])
        self.code = activation_code_after_pending(self.grant, self.owner)
        self.url = f'/users/{self.target.pk}/delete/'
        self.client.force_login(self.owner)

    # Verifica la conservazione dei dati e dello stato già registrati e le transizioni in caso di interruzione e successiva ripresa del collegamento.
    def test_erases_profile_and_session_but_preserves_history_and_offline_grants(self):
        previous_session = Client()
        previous_session.force_login(self.target)
        stale_user = User.objects.get(pk=self.target.pk)
        now = timezone.now()
        command = RemoteCommand.objects.create(device=self.device, actor=self.target, revision=1,
            expected_state_version=7, armed=True, issued_at=now, expires_at=now, status='applied')
        event = EventLog.objects.create(device=self.device, source_key='retained-event', kind='armed',
            title='Attivato', occurred_at=now, details={'actor_user_id': str(self.target.pk)})
        original_details = event.details.copy()
        response = self.client.post(self.url, {'confirm': 'on'})
        self.assertRedirects(response, '/users/')
        self.target.refresh_from_db()
        self.assertIsNotNone(self.target.deleted_at)
        self.assertFalse(self.target.is_active or self.target.is_staff or self.target.is_superuser)
        self.assertFalse(self.target.has_usable_password())
        self.assertEqual((self.target.first_name, self.target.last_name, self.target.email), ('', '', ''))
        self.assertNotEqual(self.target.username, 'former')
        self.assertEqual(str(self.target), 'Utente eliminato')
        self.assertEqual(previous_session.get('/users/').status_code, 302)
        self.assertFalse(Client().login(username='former', password='former-test-only'))
        command.refresh_from_db(); event.refresh_from_db()
        self.assertEqual(command.actor_id, self.target.pk)
        self.assertEqual(event.details, original_details)
        self.assertContains(self.client.get(f'/devices/{self.device.pk}/events/{event.pk}/'), 'Utente eliminato')
        self.assertTrue(valid_historical_grant(self.device.pk, self.target.pk, self.grant.pk, 1))
        self.assertFalse(valid_historical_grant(self.device.pk, self.target.pk, self.grant.pk, 2))
        self.assertEqual(policy(self.device.pk)['grants'], [])
        self.assertEqual(policy(self.device.pk)['revision'], 2)
        self.grant.refresh_from_db(); self.device.refresh_from_db()
        self.assertTrue(self.grant.installed)
        self.assertEqual(self.device.access_applied_revision, 1)
        self.assertEqual(self.device.state_version, 7)
        page = self.client.get(f'/devices/{self.device.pk}/access/')
        self.assertContains(page, 'Utente eliminato')
        self.assertContains(page, 'rimozione in attesa del telefono')
        self.assertNotContains(page, 'former')
        self.assertFalse(PinActivation.objects.filter(grant=self.grant).exists())
        self.assertIsNone(redeem_activation(self.device.pk, self.code, uuid.uuid4()))
        stale_user.is_active = True
        with self.assertRaises(ValidationError):
            stale_user.save()
        with self.assertRaises(ValidationError):
            stale_user.save(update_fields=['password'])
        self.assertEqual(self.client.get(f'/users/{self.target.pk}/').status_code, 404)
        self.assertNotContains(self.client.get('/users/'), 'former')
        request = RequestFactory().get('/admin/'); request.user = self.owner
        self.assertFalse(GlobalUserAdmin(User, AdminSite()).get_queryset(request).filter(pk=self.target.pk).exists())
        User.objects.create_user('former', password='a-new-identity')
        self.assertNotEqual(User.objects.get(username='former').pk, self.target.pk)

    # Verifica la conservazione dei dati e dello stato già registrati e la revoca delle autorizzazioni e dei riferimenti collegati.
    def test_phone_api_keeps_same_contract_and_acknowledges_revocation(self):
        delete_user(self.target.pk, self.owner)
        headers = {'HTTP_AUTHORIZATION': 'Bearer ' + self.token}
        response = self.client.get('/api/v1/device-access/policy', **headers)
        self.assertEqual(response.json(), {'schema_version': 1, 'device_id': str(self.device.pk),
                         'revision': 2, 'offline_mode': 'until_sync', 'grants': []})
        for revision, installed in [(1, [str(self.grant.pk)]), (2, [str(self.grant.pk)])]:
            response = self.client.post('/api/v1/device-access/ack', json.dumps({'revision': revision, 'installed': installed}),
                                        content_type='application/json', **headers)
            self.assertEqual(response.status_code, 409)
        response = self.client.post('/api/v1/device-access/ack', json.dumps({'revision': 2, 'installed': []}),
                                    content_type='application/json', **headers)
        self.assertEqual(response.status_code, 200)
        self.grant.refresh_from_db()
        self.assertFalse(self.grant.installed)
        self.assertContains(self.client.get(f'/devices/{self.device.pk}/access/'), 'rimozione confermata')

    # Verifica il controllo dei permessi e dell’identità associata all’operazione.
    def test_requires_authentication_csrf_and_explicit_confirmation(self):
        self.assertEqual(Client().post(self.url, {'confirm': 'on'}).status_code, 302)
        client = Client(enforce_csrf_checks=True); client.force_login(self.owner)
        page = client.get(self.url)
        self.assertEqual(page.status_code, 200)
        self.assertIn('no-store', page['Cache-Control'])
        self.assertContains(page, 'Elimina definitivamente')
        self.assertEqual(client.post(self.url, {'confirm': 'on'}).status_code, 403)
        self.assertEqual(self.client.post(self.url, {}).status_code, 400)
        self.assertEqual(self.client.put(self.url).status_code, 405)
        self.target.refresh_from_db(); self.assertIsNone(self.target.deleted_at)
        response = client.post(self.url, {'confirm': 'on'}, HTTP_X_CSRFTOKEN=client.cookies['csrftoken'].value)
        self.assertEqual(response.status_code, 302)

    # Verifica il comportamento quando l’operazione viene interrotta o disabilitata.
    def test_cannot_delete_self_last_manager_or_act_as_disabled_user(self):
        for user in (self.owner, self.target):
            with self.assertRaises(ValidationError):
                delete_user(user.pk, user)
        self.assertEqual(self.client.post(f'/users/{self.owner.pk}/delete/', {'confirm': 'on'}).status_code, 400)
        self.target.is_active = False; self.target.save()
        with self.assertRaises(ValidationError):
            delete_user(self.owner.pk, self.target)
        self.owner.refresh_from_db(); self.assertIsNone(self.owner.deleted_at)
        self.assertTrue(self.owner.is_active)

    # Verifica la revoca delle autorizzazioni e dei riferimenti collegati e l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata.
    def test_deletes_disabled_user_without_rebumping_revocation_and_is_idempotent(self):
        self.target.is_active = False; self.target.save()
        self.assertEqual(policy(self.device.pk)['revision'], 2)
        delete_user(self.target.pk, self.owner)
        count = AccessAudit.objects.filter(action='user_deleted').count()
        delete_user(self.target.pk, self.owner)
        self.assertEqual(AccessAudit.objects.filter(action='user_deleted').count(), count)
        self.assertEqual(policy(self.device.pk)['revision'], 2)
        self.assertTrue(valid_historical_grant(self.device.pk, self.target.pk, self.grant.pk, 1))

    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_multiple_devices_and_other_users_remain_independent(self):
        other_grant = grant_pin(self.device.pk, self.owner.pk, self.owner)
        second = Device.objects.create(name='Second', enabled=True)
        grant_pin(second.pk, self.target.pk, self.owner)
        second.enabled = False; second.save(update_fields=['enabled'])
        delete_user(self.target.pk, self.owner)
        second.refresh_from_db()
        self.assertEqual(second.access_revision, 2)
        self.assertEqual(policy(self.device.pk)['grants'][0]['id'], str(other_grant.pk))
        self.assertEqual(AccessAudit.objects.filter(action='user_deleted', target_user=self.target).count(), 3)

    # Verifica la conservazione dei dati e dello stato già registrati e il controllo dei permessi e dell’identità associata all’operazione.
    def test_push_credentials_removed_pending_jobs_cancelled_history_retained(self):
        sub = WebPushSubscription.objects.create(user=self.target, label='Private phone', endpoint='https://push.invalid/private',
            endpoint_hash='a'*64, p256dh='private-key', auth='private-auth')
        settings = NotificationPolicy.objects.create(device=self.device)
        target = NotificationTarget.objects.create(policy=settings, channel='webpush', address=str(sub.pk))
        email = NotificationTarget.objects.create(policy=settings, channel='email', address=self.target.email)
        now = timezone.now()
        jobs = [NotificationJob.objects.create(target=target, generation=settings.generation, key=status, kind='test',
            channel='webpush', destination=str(sub.pk), subject='Fixture', body='Fixture', status=status,
            occurred_at=now, next_attempt_at=now) for status in ('pending', 'retry', 'sent')]
        delete_user(self.target.pk, self.owner)
        self.assertFalse(WebPushSubscription.objects.filter(pk=sub.pk).exists())
        target.refresh_from_db(); email.refresh_from_db()
        self.assertFalse(target.enabled)
        self.assertTrue(email.enabled)  # Global recipient, not owned by the account.
        for job, expected in zip(jobs, ('cancelled', 'cancelled', 'sent')):
            job.refresh_from_db(); self.assertEqual(job.status, expected)

    # Verifica la revoca delle autorizzazioni e dei riferimenti collegati e il controllo dei permessi e dell’identità associata all’operazione.
    def test_failure_rolls_back_profile_and_pin_revocations(self):
        sub = WebPushSubscription.objects.create(user=self.target, label='Fixture', endpoint='fixture', endpoint_hash='b'*64)
        with patch('fleet.webpush.disable', side_effect=RuntimeError('synthetic failure')):
            with self.assertRaises(RuntimeError):
                delete_user(self.target.pk, self.owner)
        self.target.refresh_from_db(); self.grant.refresh_from_db()
        self.assertIsNone(self.target.deleted_at)
        self.assertTrue(self.target.is_active)
        self.assertIsNone(self.grant.revoked_revision)
        self.assertEqual(policy(self.device.pk)['revision'], 1)
        self.assertTrue(WebPushSubscription.objects.filter(pk=sub.pk).exists())


# Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per ciclo di vita dell’account.
def activation_code_after_pending(grant, actor):
    PinGrant.objects.filter(pk=grant.pk).update(installed=False)
    code = activation_code(grant.pk, actor)
    PinGrant.objects.filter(pk=grant.pk).update(installed=True)
    return code
