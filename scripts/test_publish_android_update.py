# Prove di regressione per la pubblicazione e la verifica dei candidati OTA.
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from publish_android_update import publish

PUBLIC_ORIGIN = "https://camperok.example.org"


# Suite di regressione dedicata a aggiornamento Android.
class RetentionTests(unittest.TestCase):
    # Predispone fixture e stato iniziale isolati per ciascuna prova.
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(); self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name); (self.root/'apks').mkdir()

    # Costruisce i campioni sintetici richiesti dalla verifica o dall’anteprima.
    def fixture(self, version, manifest):
        content = f'synthetic-{version}'.encode(); digest = hashlib.sha256(content).hexdigest()
        apk = self.root/'apks'/f'{digest}.apk'; apk.write_bytes(content)
        data = dict(package_name='cc.pastore.camperok',version_code=version,sha256=digest,
                    size_bytes=len(content),signer_sha256='a'*64,
                    download_url=f'{PUBLIC_ORIGIN}/updates/android/apks/{digest}.apk')
        path=self.root/manifest; path.write_text(json.dumps(data))
        return path, apk

    # Verifica la compatibilità con versioni, schemi o dati precedenti.
    def test_publish_prunes_old_only_after_activation(self):
        _, old = self.fixture(25, 'latest.json'); candidate, new = self.fixture(26, 'candidate.json')
        result = publish(self.root, candidate, base_url=PUBLIC_ORIGIN)
        self.assertEqual(result['removed_apks'],1); self.assertFalse(old.exists()); self.assertTrue(new.exists())
        self.assertEqual(json.loads((self.root/'latest.json').read_text())['version_code'],26)
        self.assertEqual(publish(self.root, base_url=PUBLIC_ORIGIN)['removed_apks'],0)

    # Verifica la conservazione dei dati e dello stato già registrati e il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse.
    def test_invalid_candidate_keeps_current_apk_and_catalog(self):
        active, old = self.fixture(25,'latest.json'); before=active.read_bytes()
        candidate, bad = self.fixture(26,'candidate.json'); bad.write_bytes(b'corrupt')
        with self.assertRaises(ValueError): publish(self.root, candidate, base_url=PUBLIC_ORIGIN)
        self.assertTrue(old.exists()); self.assertEqual(active.read_bytes(),before)

    # Un candidato di un’altra istanza non può sostituire il catalogo attivo.
    def test_candidate_from_different_origin_is_rejected(self):
        active, old = self.fixture(25, 'latest.json')
        candidate, _ = self.fixture(26, 'candidate.json')
        data = json.loads(candidate.read_text())
        data['download_url'] = data['download_url'].replace(PUBLIC_ORIGIN, 'https://other.example.org')
        candidate.write_text(json.dumps(data))
        with self.assertRaisesRegex(ValueError, 'Invalid download URL'):
            publish(self.root, candidate, base_url=PUBLIC_ORIGIN)
        self.assertEqual(json.loads(active.read_text())['version_code'], 25)
        self.assertTrue(old.exists())

    # Verifica la consistenza tra lo stato e le scritture correlate in caso di guasto e il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse.
    def test_invalid_active_refuses_cleanup_and_rejects_rollback(self):
        _, current = self.fixture(25,'latest.json'); candidate, old=self.fixture(24,'candidate.json')
        with self.assertRaises(ValueError): publish(self.root, candidate, base_url=PUBLIC_ORIGIN)
        current.write_bytes(b'corrupt')
        with self.assertRaises(ValueError): publish(self.root, base_url=PUBLIC_ORIGIN)
        self.assertTrue(old.exists())

    # Confronta il risultato osservato con quello atteso per i dati di questo scenario.
    def test_symlink_and_unrelated_files_not_deleted(self):
        self.fixture(25,'latest.json')
        outside=self.root/'backup.apk'; outside.write_bytes(b'preserve')
        link=self.root/'apks'/('b'*64+'.apk'); link.symlink_to(outside)
        publish(self.root, base_url=PUBLIC_ORIGIN)
        self.assertTrue(link.is_symlink()); self.assertEqual(outside.read_bytes(),b'preserve')

if __name__ == '__main__': unittest.main()
