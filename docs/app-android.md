# App Android a bordo

## Installazione

Aprire `android/` con Android Studio. La configurazione corrente usa Java 17, Android SDK 37 e supporta Android 8 (API 26) o superiore. Gradle Wrapper e [configurazione dell’app](../android/app/build.gradle.kts) fissano le versioni. Per vedere la cartografia, impostare `CAMPEROK_MAPS_API_KEY` oppure copiare [secrets.properties.example](../android/secrets.properties.example) in `android/secrets.properties` e compilare `MAPS_API_KEY`. La chiave Android va limitata a Maps SDK, al package e al certificato di firma della build. L’acquisizione GPS e la coda locale funzionano anche se la cartografia è indisponibile.

```sh
cd android
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Usare un telefono di prova o un emulatore per la build debug. Se è già installato un APK con lo stesso package, l’aggiornamento in sede richiede la stessa firma. Disinstallare l’app o cancellarne i dati elimina archivio locale, configurazione e PIN. Le build di esercizio vanno firmate e distribuite secondo la [procedura OTA](manutenzione.md#aggiornamenti-android).

La sezione **Licenza e sorgente**, in fondo alla colonna del pannello, è accessibile senza PIN e mostra il testo dell’[AGPLv3](../LICENSE) anche offline. Per una build da distribuire, impostare `CAMPEROK_SOURCE_URL` oppure `SOURCE_URL` in `android/secrets.properties` con l’URL del sorgente corrispondente alla build. Rendere disponibile il sorgente secondo le modalità della sezione 6 della licenza.

## Primo avvio e uso quotidiano

1. Aprire CamperOk, abilitare la posizione precisa e avviare il GPS dal dettaglio dell’icona **GPS** se il servizio è fermo. Abilitare le notifiche Android per vedere lo stato del servizio e gli avvisi locali.
2. Per una prova senza cloud, la build debug consente **Crea PIN locale di prova**. Per l’uso con il server aprire **Collega al cloud** dalla home oppure **Configurazione → Generale → Collegamento cloud**. Con il sistema **NON ATTIVO**, indicare l’origine HTTPS del proprio server e seguire l’[associazione del telefono](web.md#associazione-o-rinnovo-del-telefono).
3. Sul sito abilitare un utente sul dispositivo e generare il codice per il PIN. Nell’app usare **Associa PIN cloud** da **Utenti e PIN**, oppure **Recupera PIN cloud** dalla home se il telefono è privo di PIN utilizzabili. Inserire il codice temporaneo di otto cifre e seguire la scelta guidata del PIN locale di sei cifre. Le due procedure di associazione usano codici distinti.
4. Toccare **ATTIVO/NON ATTIVO** e inserire il PIN per cambiare lo stato della protezione. L’**ingranaggio** apre le impostazioni. Toccare **GPS** o **Cloud** per diagnosi, freschezza della posizione e stato della sincronizzazione. Controllare che sia il cloud a confermare il salvataggio, specialmente dopo un’interruzione.

Il PIN e il suo verificatore restano sul telefono. Una volta gestiti gli accessi dal cloud, i PIN già associati funzionano offline. La revoca ricevuta rimuove il PIN e chiude le eventuali operazioni protette ancora aperte. Il recupero richiede rete e l’intervento di un gestore web.

## GPS, allarmi e pannello

| Impostazione | Effetto |
| --- | --- |
| **Generale → GPS armato / disarmato** | Profili 2/15, 5/30 e 10/60 secondi. Il profilo iniziale è 5/30. Sono intervalli richiesti ad Android, quindi il numero dei fix effettivi può variare. Anche quando il sistema è **NON ATTIVO**, il servizio avviato continua a raccogliere posizioni con l’intervallo più lungo. |
| **Generale → Zoom iniziale della mappa** | Salva il livello di partenza. I gesti e i pulsanti nella home cambiano lo zoom della vista corrente. |
| **Allarme spostamento** | Da armato usa un riferimento GPS e un raggio configurabile. La qualità e la stabilità del fix influenzano l’apertura dell’episodio. |
| **Avvisi GPS** | Configura le soglie di accuratezza. Un fix assente, datato o impreciso può generare un avviso durante la protezione. Le cause includono schermatura e condizioni di ricezione. |
| **Batteria e suoni** | Configura i segnali locali e la soglia per tensione o carica della batteria servizi. Serve una lettura BMS valida per il criterio selezionato. |
| **Alimentazione telefono** | A protezione attiva, oltre 30 secondi senza alimentazione esterna aprono un episodio. La soglia della batteria del telefono è indipendente da quella dei servizi. Il ripristino dell’alimentazione chiude l’episodio. |
| **Pannello** | Mantiene il display acceso, può portarlo al nero a luminosità minima e ripropone la home al primo tocco. Consente di scegliere CamperOk come Home Android e di configurare la ripresa del servizio dopo riavvio o aggiornamento. |

Per la ripresa automatica, concedere **Consenti sempre** alla posizione dalle impostazioni Android e controllare le impostazioni di avvio e risparmio energetico del produttore. Su HyperOS verificare anche **Avvio automatico** e **Nessuna restrizione**. La ripresa avviene dopo il riavvio di Android. Il ritorno dell’alimentazione su un telefono spento richiede che l’hardware e il sistema operativo consentano l’accensione automatica. Prima del montaggio, provare spegnimento, riavvio, perdita della rete e ritorno della rete sul modello in uso.

## Bluetooth

| Profilo nell’app | Configurazione e visibilità |
| --- | --- |
| **SmartSolar Bluetooth** | Victron Instant Readout. Lettura locale e storico cloud. |
| **Blue Smart IP22 Bluetooth** | Victron Instant Readout. Lettura locale e storico cloud. |
| **Orion XS Bluetooth** | Victron Instant Readout. Misure DC-DC nella home Android. |
| **BMS batteria servizi** | Lettura GATT. Scegliere **Olalitio / JBD** o **LiTime** secondo il dispositivo supportato, indicare l’indirizzo Bluetooth e salvare. Il profilo LiTime accetta anche il nome BLE compatibile. Lettura locale e storico cloud. |

Avviare l’acquisizione e concedere il permesso Bluetooth richiesto. Per Victron, in VictronConnect abilitare **Instant Readout via Bluetooth**, aprire i dettagli Instant Readout e riportare in CamperOk l’indirizzo e la chiave di lettura a 32 caratteri esadecimali. La chiave è quella di lettura istantanea, distinta dal PIN Bluetooth. Dopo il salvataggio, controllare che le misure cambino e abbiano uno stato aggiornato. [Manuale VictronConnect](https://www.victronenergy.com/media/pg/VictronConnect_app/en/stored-trends---instant-readout.html)

Per il BMS, usare **Metti in pausa** quando si apre l’app del produttore, quindi riprendere la lettura dopo averla chiusa. Verificare che corrente, tensione, carica e segno della corrente siano plausibili prima di abilitare avvisi basati sulle misure. Una voce nell’app identifica un protocollo implementato. La compatibilità dipende dal modello e dal firmware.

Per gli aggiornamenti aprire **Ingranaggio → Aggiornamenti app**. Il download richiede alimentazione esterna e stato **NON ATTIVO**. L’installazione richiede i permessi Android e può richiedere conferma sul telefono. Dopo l’aggiornamento controllare versione, PIN e ripresa del servizio.
