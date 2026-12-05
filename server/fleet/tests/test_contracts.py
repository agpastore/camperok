# Prove di regressione per validazione e compatibilità del protocollo.
import copy
import unittest
from jsonschema import Draft202012Validator, FormatChecker
from pydantic import ValidationError
from contracts import EventAdapter, GpsConfig, SetArmedCommand
from export_contracts import EXAMPLES, MODELS, artifacts

# Suite di regressione dedicata a validazione e compatibilità del protocollo.
class ContractTests(unittest.TestCase):
    # Verifica la corrispondenza tra rappresentazione dei dati e contratto atteso.
    def test_examples_validate_as_json_schema_and_application_models(self):
        schemas = artifacts()
        for name, example in EXAMPLES.items():
            kind = name if name in MODELS else "event"
            Draft202012Validator(schemas[f"schemas/{kind}.schema.json"], format_checker=FormatChecker()).validate(example)
            if kind == "event": EventAdapter.validate_python(example)
            else: MODELS[kind].model_validate(example)

    # Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse.
    def test_invalid_gps_frequency_is_rejected(self):
        for armed, disarmed in ((0, 30000), (30000, 5000), (5000, 5000), (True, 30000)):
            with self.assertRaises(ValidationError):
                GpsConfig(config_version=1, armed_interval_ms=armed, disarmed_interval_ms=disarmed)

    # Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse.
    def test_location_and_secret_fields_are_rejected(self):
        for field, value in (("latitude", 100), ("longitude", -190), ("accuracy_m", -1), ("latitude", float("nan")), ("pin", "012345")):
            event = copy.deepcopy(EXAMPLES["position"])
            event["payload"][field] = value
            with self.assertRaises(ValidationError):
                EventAdapter.validate_python(event)

    # Verifica la gestione di scadenze, durata e freschezza dei dati e la compatibilità con versioni, schemi o dati precedenti.
    def test_commands_require_explicit_state_version_and_expiry(self):
        for field in ("expected_state_version", "expires_at", "actor_user_id"):
            command = copy.deepcopy(EXAMPLES["set_armed"])
            del command[field]
            with self.assertRaises(ValidationError):
                SetArmedCommand.model_validate(command)

    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_command_must_not_toggle_or_use_truthy_strings(self):
        command = copy.deepcopy(EXAMPLES["set_armed"])
        command["parameters"]["armed"] = "false"
        with self.assertRaises(ValidationError): SetArmedCommand.model_validate(command)
        command = copy.deepcopy(EXAMPLES["set_armed"])
        command["type"] = "toggle"
        with self.assertRaises(ValidationError): SetArmedCommand.model_validate(command)

    # Verifica lo stato della finestra e la gestione delle interazioni con la dashboard.
    def test_time_window_is_ordered_and_utc(self):
        for expires in ("2026-10-18T09:00:00Z", "2026-10-18T12:01:00+02:00", "2026-10-18T10:01:00"):
            command = copy.deepcopy(EXAMPLES["set_armed"])
            command["expires_at"] = expires
            with self.assertRaises(ValidationError): SetArmedCommand.model_validate(command)
