# Prove di regressione per il manifest e la distribuzione OTA.
import hashlib,json,tempfile
from pathlib import Path
from django.test import SimpleTestCase,override_settings
from fleet.update_manifest import AndroidUpdateManifest

# Suite di regressione dedicata a aggiornamento Android.
class UpdateCatalogTests(SimpleTestCase):
    # Predispone fixture e stato iniziale isolati per ciascuna prova.
    def setUp(self):
        self.directory=tempfile.TemporaryDirectory();self.addCleanup(self.directory.cleanup)
        self.root=Path(self.directory.name);(self.root/'apks').mkdir()
        self.override=override_settings(ANDROID_UPDATE_DIR=str(self.root),PUBLIC_BASE_URL='https://camperok.example.org')
        self.override.enable();self.addCleanup(self.override.disable)
        self.content=b'synthetic bytes only; not an APK';self.digest=hashlib.sha256(self.content).hexdigest()
        self.data=dict(schema_version=1,package_name='cc.pastore.camperok',version_code=22,version_name='0.10.0-prototype',
            min_sdk=26,size_bytes=len(self.content),sha256=self.digest,signer_sha256='b'*64,
            download_url='https://camperok.example.org/updates/android/apks/'+self.digest+'.apk',release_notes='Test')
    # Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per aggiornamento Android.
    def publish_fixture(self):
        (self.root/'latest.json').write_text(json.dumps(self.data))
        (self.root/'apks'/(self.digest+'.apk')).write_bytes(self.content)
    # Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse e l’applicazione della modifica e i suoi effetti sullo stato successivo.
    def test_no_active_catalog_is_not_a_failed_update_or_an_offer(self):
        response=self.client.get('/updates/android/manifest.json')
        self.assertEqual(response.status_code,204);self.assertEqual(response['Cache-Control'],'no-store')
        self.assertEqual(self.client.post('/updates/android/manifest.json').status_code,405)
    # Verifica la corrispondenza tra rappresentazione dei dati e contratto atteso.
    def test_public_catalog_and_immutable_download_have_no_device_information(self):
        self.publish_fixture();response=self.client.get('/updates/android/manifest.json')
        self.assertEqual(response.status_code,200);self.assertEqual(response.json(),self.data)
        apk=self.client.get('/updates/android/apks/'+self.digest+'.apk')
        self.assertEqual(apk.status_code,200);self.assertIn('immutable',apk['Cache-Control'])
        self.assertEqual(b''.join(apk.streaming_content),self.content);apk.close()
    # Verifica la distinzione fra zero, valore mancante e dato non disponibile.
    def test_bad_metadata_origin_and_missing_or_wrong_size_apk_do_not_get_offered(self):
        for change in [{'package_name':'other'},{'download_url':'https://evil.example/app.apk'},{'size_bytes':0},{'sha256':'no'}]:
            self.publish_fixture();(self.root/'latest.json').write_text(json.dumps({**self.data,**change}))
            self.assertEqual(self.client.get('/updates/android/manifest.json').status_code,503)
        self.publish_fixture();(self.root/'apks'/(self.digest+'.apk')).unlink()
        self.assertEqual(self.client.get('/updates/android/manifest.json').status_code,503)
    # Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse.
    def test_rejects_traversal_symlink_and_invalid_digest(self):
        self.assertEqual(self.client.get('/updates/android/apks/not-a-digest.apk').status_code,404)
        self.assertEqual(self.client.get('/updates/android/apks/%2e%2e%2flatest.json.apk').status_code,404)
        target=self.root/'elsewhere';target.write_bytes(self.content)
        (self.root/'apks'/(self.digest+'.apk')).symlink_to(target)
        self.assertEqual(self.client.get('/updates/android/apks/'+self.digest+'.apk').status_code,404)
