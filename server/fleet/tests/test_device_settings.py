# Prove di regressione per le impostazioni web del dispositivo.
from django.test import TestCase, override_settings
from fleet.models import Device, User, NotificationPolicy


# Suite di regressione dedicata a le impostazioni web del dispositivo.
class DeviceSettingsTests(TestCase):
    # Predispone fixture e stato iniziale isolati per ciascuna prova.
    def setUp(self):
        self.device = Device.objects.create(name='Camper', phone_name='POCO F3', armed=True, state_version=4)
        self.user = User.objects.create_user(username='manager')
        self.url = f'/devices/{self.device.pk}/notifications/'
        self.data = {'device-name': 'Viaggi', 'device-phone_name': 'Pannello',
                     'armed_offline_seconds': 90, 'offline_seconds': 180, 'recovery_seconds': 30,
                     'targets-TOTAL_FORMS': 0, 'targets-INITIAL_FORMS': 0}

    # Verifica il controllo dei permessi e dell’identità associata all’operazione e l’applicazione della modifica e i suoi effetti sullo stato successivo.
    def test_names_require_login_and_save_without_changing_device_state(self):
        self.assertEqual(self.client.post(self.url, self.data).status_code, 302)
        self.device.refresh_from_db(); self.assertEqual(self.device.name, 'Camper')
        self.client.force_login(self.user)
        self.assertEqual(self.client.post(self.url, self.data).status_code, 302)
        self.device.refresh_from_db()
        self.assertEqual(self.device.display_name, 'Viaggi · Pannello')
        self.assertTrue(self.device.armed); self.assertEqual(self.device.state_version, 4)
        self.assertContains(self.client.get('/'), 'Viaggi · Pannello')

    # Verifica la consistenza tra lo stato e le scritture correlate in caso di guasto e il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse.
    def test_invalid_name_or_policy_is_atomic_and_names_are_escaped(self):
        self.client.force_login(self.user)
        for change in ({'device-name': ' '}, {'offline_seconds': 1}, {'device-phone_name': 'x'*121}):
            self.assertEqual(self.client.post(self.url, {**self.data, **change}).status_code, 200)
            self.device.refresh_from_db(); self.assertEqual(self.device.name, 'Camper')
            self.assertFalse(NotificationPolicy.objects.exists())
        self.client.post(self.url, {**self.data, 'device-name': '<script>alert(1)</script>', 'device-phone_name': ''})
        self.assertContains(self.client.get('/'), '&lt;script&gt;alert(1)&lt;/script&gt;')
        self.assertNotContains(self.client.get('/'), '<script>alert(1)</script>')

    # Verifica che il footer rimandi alla licenza prima e dopo l’accesso.
    @override_settings(WEB_VERSION='20261031-07')
    def test_footer_on_public_and_authenticated_pages(self):
        login = self.client.get('/accounts/login/')
        self.client.force_login(self.user)
        for response in (login, self.client.get(self.url)):
            self.assertContains(response, 'Web 20261031-07')
            self.assertContains(response, '<a href="/licenza/">Licenza e sorgente</a>', html=True)
            self.assertNotContains(response, 'Copyright © 2026 A.Pastore')

    # Verifica l’attribuzione e il sorgente della release sulla pagina pubblica.
    @override_settings(SOURCE_CODE_URL='https://example.org/camperok/tree/v1.0')
    def test_license_is_public_and_links_to_release_source(self):
        response = self.client.get('/licenza/')
        self.assertContains(response, 'Copyright © 2026 A.Pastore')
        self.assertContains(response, 'https://www.gnu.org/licenses/agpl-3.0.html')
        self.assertContains(response, 'href="https://example.org/camperok/tree/v1.0"')
        with override_settings(SOURCE_CODE_URL=''):
            self.assertNotContains(self.client.get('/licenza/'), 'Codice sorgente di questa versione')


# Suite di regressione dedicata a le impostazioni web del dispositivo.
class SectionedSettingsTests(TestCase):
    # Predispone fixture e stato iniziale isolati per ciascuna prova.
    def setUp(self):
        from fleet.models import NotificationTarget
        self.device = Device.objects.create(name='Camper')
        self.user = User.objects.create_user(username='sections')
        self.client.force_login(self.user)
        self.url = f'/devices/{self.device.pk}/notifications/'
        self.policy = NotificationPolicy.objects.create(device=self.device, enabled=False)
        self.target = NotificationTarget.objects.create(policy=self.policy, channel='email', address='a@example.invalid', enabled=True)
        self.policy_data = {'section': 'policy', 'enabled': 'on', 'movement': 'on',
                            'armed_offline_seconds': 120, 'offline_seconds': 600, 'recovery_seconds': 30}

    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_names_section_ignores_other_cards(self):
        response = self.client.post(self.url, {'section': 'names', 'device-name': 'Nuovo', 'device-phone_name': ''})
        self.assertEqual(response.status_code, 302)
        self.device.refresh_from_db(); self.policy.refresh_from_db()
        self.assertEqual(self.device.name, 'Nuovo'); self.assertFalse(self.policy.enabled)

    # Verifica l’applicazione della modifica e i suoi effetti sullo stato successivo.
    def test_policy_section_uses_saved_recipients(self):
        self.assertEqual(self.client.post(self.url, self.policy_data).status_code, 302)
        self.policy.refresh_from_db(); self.device.refresh_from_db()
        self.assertTrue(self.policy.enabled); self.assertEqual(self.policy.armed_offline_seconds, 120)
        self.assertEqual(self.device.name, 'Camper')
        self.target.enabled = False; self.target.save()
        self.policy.enabled = False; self.policy.save()
        response = self.client.post(self.url, self.policy_data)
        self.assertEqual(response.status_code, 200); self.assertContains(response, 'almeno un destinatario')
        self.policy.refresh_from_db(); self.assertFalse(self.policy.enabled)

    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_targets_section_cannot_remove_last_recipient_of_enabled_policy(self):
        self.policy.enabled = True; self.policy.save()
        data = {'section': 'targets', 'targets-TOTAL_FORMS': 1, 'targets-INITIAL_FORMS': 1, 'targets-0-id': self.target.pk,
                'targets-0-channel': 'email', 'targets-0-address': self.target.address}
        response = self.client.post(self.url, data)
        self.assertEqual(response.status_code, 200); self.assertContains(response, 'almeno un destinatario')
        self.target.refresh_from_db(); self.assertTrue(self.target.enabled)

    # Verifica le transizioni in caso di interruzione e successiva ripresa del collegamento.
    def test_offline_durations_offer_presets_and_keep_custom_value(self):
        self.policy.offline_seconds = 777; self.policy.save()
        page = self.client.get(self.url)
        self.assertContains(page, '<option value="777" selected>12 min 57 s</option>', html=True)
        self.assertContains(page, '<option value="3600">1 ora</option>', html=True)


# Suite di regressione dedicata a le impostazioni web del dispositivo.
class PresentationLabelTests(TestCase):
    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_codes_are_translated_and_unknown_codes_pass_through(self):
        from fleet.templatetags.fleet_ui import job_status, audit_action, origin, event_tone
        self.assertEqual(job_status('sent'), 'Inviata'); self.assertEqual(job_status('new_code'), 'new_code')
        self.assertEqual(audit_action('pin_granted'), 'PIN abilitato'); self.assertEqual(origin('remote'), 'comando dal web')
        self.assertEqual(event_tone('movement_started'), 'alarm'); self.assertEqual(event_tone('armed'), 'armed')
