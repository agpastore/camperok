# Contribuire a CamperOk

## Proporre una modifica

Per un bug, cerca prima tra le issue esistenti. Se ne apri una, indica le versioni coinvolte, i passaggi per riprodurre il problema, il risultato atteso e quello osservato. Per nuovi profili Bluetooth, includi produttore, modello, firmware e documentazione del protocollo, se disponibile. Per cambiamenti che coinvolgono più componenti, upgrade dei dati o nuovi dispositivi, discuti prima la proposta in una issue.

Per una vulnerabilità, usa **Report a vulnerability** nella scheda **Security** se le segnalazioni private sono abilitate. Altrimenti contatta privatamente un maintainer. Usa dati sintetici o oscurati anche nelle segnalazioni private. Prima di allegare log, screenshot, acquisizioni BLE o database, rimuovi segreti, indirizzi MAC, identificativi dei dispositivi, coordinate GPS e recapiti reali.

## Inviare una pull request

1. Crea un fork e apri un branch a partire da `main`.
2. Mantieni la modifica focalizzata. Segui lo stile del codice circostante e documenta in italiano i comportamenti che richiedono un chiarimento. Se cambia la configurazione, aggiorna gli esempi con valori fittizi e la guida pertinente.
3. Esegui le verifiche pertinenti. Se cambi i messaggi scambiati tra server e telefono, verifica la compatibilità con versioni già installate e controlla gli schemi in [`contracts/v1/`](contracts/v1/).
4. Apri una pull request verso `main`. Descrivi il problema, la soluzione e le prove eseguite. Collega l’eventuale issue. Per modifiche visive, includi schermate con dati sintetici. Per un profilo Bluetooth, elenca i modelli e i firmware verificati.

## Ambiente e verifiche

- **Server e web.** Segui la [guida al deploy locale](docs/deployment.md#ambiente-locale). Con le [dipendenze di test](server/requirements-test.txt), esegui `python server/manage.py test fleet --settings=camperok.test_settings` e, per i contratti, `python server/export_contracts.py --check`.
- **Android.** Segui la [guida alla build debug](docs/app-android.md#installazione). Da `android/` esegui `./gradlew :app:testDebugUnitTest :app:lintDebug`. Per modifiche a GPS, Bluetooth o sincronizzazione, indica se la prova usa un emulatore o un dispositivo reale e indica i casi verificati.
- **Script e integrazioni.** Per le prove JavaScript, MQTT, OTA e sugli script consulta le [verifiche ripetibili](docs/manutenzione.md#verifiche-ripetibili).

## Licenza dei contributi

Inviando una pull request accetti che il tuo contributo originale sia distribuito secondo la [GNU Affero General Public License, versione 3](LICENSE). Conserva le attribuzioni esistenti. Se proponi materiale di terzi, indica prima origine, licenza e condizioni di riutilizzo nella pull request e verifica di avere il diritto di includerlo.
