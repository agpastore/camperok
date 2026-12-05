# Prove di regressione per API e autorizzazioni web.
from django.contrib.auth import get_user_model
from django.test import TestCase
from fleet.models import Device

# Suite di regressione dedicata a API e autorizzazioni web.
class ApiTests(TestCase):
    # Verifica il controllo dei permessi e dell’identità associata all’operazione.
    def test_management_requires_login(self):
        self.assertEqual(self.client.get("/api/v1/devices").status_code, 401)
        self.assertEqual(self.client.get("/").status_code, 302)

    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_global_role_is_the_same_for_each_enabled_user(self):
        device = Device.objects.create(name="Camper di prova")
        for username in ("gestore1", "gestore2"):
            user = get_user_model().objects.create_user(username=username, password="only-for-tests")
            self.assertTrue(user.is_staff)
            self.assertTrue(user.is_superuser)
            self.client.force_login(user)
            response = self.client.get("/api/v1/devices")
            self.assertEqual(response.status_code, 200)
            self.assertEqual(response.json()[0]["id"], str(device.id))
            self.assertIsNone(response.json()[0]["armed"])
            self.assertContains(self.client.get("/"), "Camper di prova")
            self.client.logout()

    # Verifica il comportamento quando l’operazione viene interrotta o disabilitata.
    def test_disabled_user_cannot_manage(self):
        user = get_user_model().objects.create_user(username="revocato", is_active=False)
        self.client.force_login(user)
        self.assertEqual(self.client.get("/api/v1/devices").status_code, 401)

    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_liveness_does_not_claim_cloud_readiness(self):
        response = self.client.get("/api/v1/health/live")
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.json()["scope"], "web_process")
