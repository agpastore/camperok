# Prove di regressione per il bootstrap delle credenziali.
import io
import json
from unittest.mock import patch

from django.contrib.auth import get_user_model
from django.core.management import call_command
from django.core.management.base import CommandError
from django.test import TestCase


# Suite di regressione dedicata a bootstrap e registrazione del dispositivo.
class ManagerProvisioningTests(TestCase):
    # Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per bootstrap e registrazione del dispositivo.
    def provision(self, password, **options):
        with patch("sys.stdin", io.StringIO(json.dumps({"username": "gestore", "password": password}))):
            call_command("bootstrap_manager", stdout=io.StringIO(), **options)

    # Verifica la conservazione dei dati e dello stato già registrati.
    def test_existing_account_is_preserved_and_rotation_is_explicit(self):
        first = "Original-long-operator-secret-3279"
        second = "New-long-operator-secret-6824"
        self.provision(first)
        user = get_user_model().objects.get(username="gestore")
        original_id = user.id
        original_hash = user.password
        self.provision(first)
        user.refresh_from_db()
        self.assertEqual(user.password, original_hash)
        with self.assertRaises(CommandError):
            self.provision(second)
        user.refresh_from_db()
        self.assertTrue(user.check_password(first))
        self.provision(second, rotate_password=True)
        user.refresh_from_db()
        self.assertEqual(user.id, original_id)
        self.assertTrue(user.check_password(second))
        self.assertTrue(user.is_active)
