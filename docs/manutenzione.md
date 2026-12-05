# Manutenzione operativa

## Controlli ordinari

Eseguire i comandi Compose dalla release attiva sul server.

```sh
cd /opt/camperok/current
sh infra/prod/compose.sh ps
sh infra/prod/compose.sh logs --tail=100 web worker broker notifications
sh infra/prod/compose.sh exec -T web python manage.py migrate --check
sh infra/prod/compose.sh exec -T web python manage.py check --deploy
```

Verificare il certificato HTTPS, il rinnovo e il funzionamento di `/mqtt`. `/api/v1/health/live` verifica la risposta del processo web. Per un controllo end-to-end servono anche login, lettura dal database, stato del telefono, un evento acquisito e relativa ricevuta. Con un dispositivo di prova, inviare un comando e verificarne l’esito. Controllare periodicamente spazio libero, crescita dei volumi, errori dei worker, batch e notifiche in attesa, data dell’ultimo backup e risultato del ripristino di prova.

| Sintomo | Controllo |
| --- | --- |
| Web inaccessibile | TLS, Nginx, container `web`, MySQL, host e origine CSRF. Verificare che gli asset statici della release siano nella directory servita da Nginx. |
| Telefono scollegato o MQTT connesso senza conferma | Ora del telefono, HTTPS/WSS, stato del broker e del worker, ACL del dispositivo e snapshot `broker-auth/current`. In un rinnovo controllare se il telefono ha confermato le nuove credenziali. |
| Posizioni o energia in attesa | Consultare l’icona Cloud, il worker e ClickHouse. I batch restano in attesa sulla coda locale se il salvataggio non è confermato. Controllare anche spazio locale e quota della coda prima di intervenire sul telefono. |
| GPS presente ma percorso incompleto | Verificare accuratezza, continuità dei fix, intervallo scelto e limiti della ricerca. Le misure dell’icona GPS, l’allarme spostamento e la ricostruzione delle tratte applicano criteri diversi. |
| Energia assente | Verificare che il servizio acquisisca, il Bluetooth sia autorizzato, il profilo corrisponda al modello e le misure siano aggiornate sul telefono. Per Orion XS la vista disponibile è quella Android. |
| Notifiche assenti | Controllare regola, destinatario, stato in **Ultimi invii**, configurazione provider e coda. Per Web Push verificare sottoscrizione e permesso. In caso di timeout o errore temporaneo, esaminare i tentativi prima di ripetere una prova. |

## Backup e ripristino

- Salvare MySQL, le tabelle ClickHouse `positions_raw`, `solar_raw`, `charger_raw` e `bms_raw`, configurazione e stato persistente del broker, modelli `current`, catalogo OTA e APK firmati. Conservare separatamente `.env`, credenziali, chiave VAPID e chiave di firma Android, cifrati e con accesso ristretto. I backup possono contenere GPS, recapiti e identificativi.
- Eseguire backup consistenti delle due basi dati, registrando release/schema, tabella e ora. Per mantenere coerenza a livello applicativo, pianificare una finestra in cui fermare ingestione, invii e scritture web oppure usare un piano di snapshot coordinato. Conservare almeno una copia cifrata fuori host, con checksum e durata coerente con la politica di conservazione.
- Provare il ripristino su un ambiente isolato. Ricreare schema e versioni compatibili, ripristinare MySQL e ClickHouse, verificare conteggi e query campione. Ripristinare la configurazione privata e rigenerare lo snapshot di autenticazione dalla base ripristinata e dai privilegi correnti. Tenere disabilitati gli invii durante la prova. Prima di riaprire un’istanza ripristinata verificare credenziali revocate, richieste di cancellazione da riapplicare e lavori di notifica già consegnati.

## Aggiornamenti server

1. Creare una nuova directory `/opt/camperok/releases/<release>`, includere `server/`, `infra/` e `scripts/`, quindi trasferire la configurazione privata corrente alla nuova release con permessi restrittivi e identità dei servizi invariata dove serve. Aggiornare `CAMPEROK_RELEASE`, verificare i digest e costruire l’immagine con `sh infra/prod/compose.sh build web`. Provare le migrazioni su una copia prima di attivare.
2. Sull’installazione con il layout atteso, eseguire dalla nuova directory `python3 scripts/upgrade_prod.py` con privilegi amministrativi. Lo script presuppone che `/opt/camperok/current` punti già a una release, esegue dump privati, applica lo schema additivo ClickHouse e le migrazioni Django, prepara ACL e template, riavvia i servizi, copia gli asset e aggiorna il collegamento `current`.
3. Verificare salute, login, posizione, MQTT, comandi e worker notifiche. Tenere la release precedente e i backup. Su errore, lo script tenta di riavviare il codice precedente e lascia le migrazioni applicate. Verificare compatibilità prima di un rollback e ripristinare anche gli asset statici se necessario. Per schemi incompatibili serve il ripristino coordinato con i backup.

Le modifiche a Nginx, TLS o rete vanno gestite con il loro ciclo operativo. I modelli delle notifiche correnti sono esterni alla release e i file esistenti vengono conservati dall’aggiornamento. [Riferimento dei modelli](../server/notification_templates/README.md)

## Aggiornamenti Android

1. Creare un APK universale firmato con lo stesso certificato della distribuzione e `versionCode` maggiore. `camperokVersionCode` e `camperokVersionName` sono proprietà Gradle. Impostare `CAMPEROK_OTA_BASE_URL` prima della build e provare aggiornamento e conservazione dati su un dispositivo dedicato.
2. Con le dipendenze Python del server e i tool Android `aapt` e `apksigner`, preparare il candidato in una directory di prova. Il comando calcola hash e metadati a partire dall’APK firmato.

   ```sh
   python3 scripts/stage_android_update.py --apk /path/app-release.apk \
     --destination /path/ota-staging --base-url https://camperok.example.org \
     --notes-file /path/note-versione.txt --aapt /path/aapt --apksigner /path/apksigner
   ```

3. Trasferire il candidato e il relativo file sotto `apks/` nella directory OTA del server. Attivarlo con `python3 scripts/publish_android_update.py --directory /opt/camperok/android-updates --base-url https://camperok.example.org --candidate /opt/camperok/android-updates/candidate.json`, usando l’origine HTTPS dell’istanza. La pubblicazione sostituisce il manifest attivo e rimuove gli altri APK dalla directory pubblica. Conservare altrove l’APK firmato e il suo manifest per diagnosi e recupero. Per distribuire un ripristino correttivo produrre una build compatibile con dati e firma e con un `versionCode` crescente.
4. Verificare `/updates/android/manifest.json`, il download dell’APK per hash e un aggiornamento dal telefono di prova. Il telefono controlla origine, versione, dimensione, SHA-256 e firma. In base al telefono e ai permessi può comparire una conferma Android. Controllare riapertura, stato GPS/cloud e PIN dopo l’installazione.

## Risorse grafiche e audio

I disegni vettoriali sono in [SVG web](../server/fleet/static/fleet/) e nei [drawable Android](../android/app/src/main/res/drawable/). I file PNG della PWA e i WAV Android sono già nel repository. Per rigenerarli dalla radice, eseguire i comandi seguenti. Pillow serve per il solo generatore PNG.

```sh
python -m pip install Pillow
python scripts/generate_web_icons.py
python scripts/generate_app_sounds.py
```

## Verifiche ripetibili

Dalla radice del progetto, in un ambiente Python locale con le dipendenze di [requirements-test.txt](../server/requirements-test.txt), eseguire i test server, il controllo dei contratti e le prove JavaScript autonome.

```sh
python server/manage.py test fleet --settings=camperok.test_settings
python server/export_contracts.py --check
python -m unittest discover -s scripts -p 'test_*.py'
node scripts/test_telemetry_chart.cjs
node scripts/test_web_theme.cjs
node scripts/test_webpush_worker.cjs
```

Per una prova con broker e database reali, avviare lo [stack di sviluppo](deployment.md#ambiente-locale) e usare `python scripts/smoke_mqtt.py`. Impiega fixture sintetiche e include una prova di indisponibilità temporanea di ClickHouse. Per le prove strumentali Android avviare un emulatore dedicato, poi lanciare `./gradlew :app:connectedDebugAndroidTest` da `android/`.

Per la prova web con Playwright e Chromium, generare la fixture ClickHouse sintetica e avviare l’anteprima dalla radice con lo stack locale attivo. Eseguire `node scripts/test_web_ui.cjs` da un secondo terminale mentre l’anteprima è in esecuzione.

```sh
docker compose --env-file infra/dev/.env -f infra/dev/compose.yaml run --rm --no-deps \
  --user "$(id -u):$(id -g)" -v "$PWD:/project" -e TELEMETRY_DEV_TEST=1 web python /project/scripts/verify_telemetry_storage.py
docker compose --env-file infra/dev/.env -f infra/dev/compose.yaml run --rm --no-deps \
  --user "$(id -u):$(id -g)" -v "$PWD:/project" -e WEB_DEV_TEST=1 -p 127.0.0.1:8018:8018 web python /project/scripts/preview_web.py
```

Per diagnosi su una build debug già aperta, `python scripts/inspect_android.py --serial SERIALE_ADB --output artifacts/report.json` raccoglie contatori locali. `scripts/decode_jbd_probe.py` interpreta il report generato dal modulo BLE di diagnosi.

Le [simulazioni Postman](../postman/simulations) servono per provare le dipendenze HTTP con fixture sintetiche. Con le dipendenze Python di test e Postman CLI installate, avviare il mock in un terminale e il verificatore nell’altro.

| Dipendenza | Avvio | Verifica |
| --- | --- | --- |
| Telegram e SMTP | `postman simulation run postman/simulations/notifications.sim.yaml --port 4917` | `python scripts/verify_notifications_simulation.py`. Telegram usa il mock e SMTP un ricevitore loopback. |
| Geocoding | `postman simulation run postman/simulations/geocoding.sim.yaml --port 4918` | `python scripts/verify_geocoding_simulation.py`. Usa un sottoinsieme del contratto Google e una chiave di test. |
| Web Push | `postman simulation run postman/simulations/webpush.sim.yaml --port 4918` | `python scripts/verify_webpush_simulation.py`. Eseguire separatamente dal geocoding, che usa la stessa porta. |

I mock coprono risposta valida ed errori del trasporto o del provider a seconda del caso. Le prove con credenziali reali vanno condotte nell’istanza di test, con destinatari autorizzati. Per verifiche BLE sul camper confrontare misure e unità con l’app del produttore, quindi verificare una perdita di Bluetooth e una di rete. Conservare eventuali log di diagnosi fuori dai sorgenti, evitando dati GPS, PIN e chiavi.
