# Architettura di CamperOk

CamperOk usa un telefono Android dedicato come unità a bordo. Il telefono decide e registra lo stato della protezione, legge GPS e sensori BLE e invia i dati quando ha connettività. Il server rende consultabili i dati, inoltra comandi e distribuisce notifiche.

```mermaid
flowchart LR
    GPS[GPS e alimentazione] --> App[Telefono Android]
    BLE[Sensori BLE] --> App
    App <--> Room[(Room e coda locale)]
    App <-->|MQTT 5 su WSS| Proxy[Nginx]
    App <-->|HTTPS per associazione, PIN e OTA| Proxy
    Web[Browser] <-->|HTTPS| Proxy
    Proxy <--> Broker[Mosquitto]
    Proxy <--> Django[Django e Gunicorn]
    Broker <--> MQTT[Worker MQTT]
    MQTT --> SQL[(MySQL)]
    MQTT --> CH[(ClickHouse)]
    Django <--> SQL
    CH --> Django
    SQL <--> Notifiche[Worker notifiche]
    CH --> Notifiche
    Notifiche --> Canali[SMTP, Telegram e Web Push]
```

## Componenti e dati

| Componente | Responsabilità |
| --- | --- |
| [Android](../android/app/src/main/java/cc/pastore/camperok) | Dashboard Kotlin/Compose, servizio in primo piano per acquisizione, rilevazione di allarmi locali, coda Room, accesso Bluetooth e sincronizzazione. Android Keystore protegge il materiale usato per cifrare verificatori PIN e configurazioni sensibili. |
| [Django](../server/camperok/urls.py) | Pagine web, sessioni e API HTTP sotto `/api/v1/`. Gestisce associazione, policy dei PIN, comandi, consultazione e distribuzione dei file OTA. |
| [Mosquitto](../infra/dev/mosquitto) | Trasporto MQTT 5 con ACL per UUID del dispositivo. In produzione carica configurazioni di autenticazione generate dal server e aggiornate senza accesso del worker al socket Docker. |
| [Worker MQTT](../server/fleet/management/commands/mqtt_worker.py) | Valida i messaggi, elabora batch e stato, restituisce ricevute applicative, invia i comandi e gestisce la pubblicazione delle credenziali del broker. |
| [MySQL](../server/fleet/models.py) | Utenti, telefono/camper, credenziali e PIN abilitati, stato, comandi, eventi e audit, deduplicazione, regole e coda degli invii. |
| [ClickHouse](../infra/dev/clickhouse-init.sql) | Serie temporali GPS, SmartSolar, Blue Smart IP22 e BMS. Le tabelle sono partizionate per mese e usano `ReplacingMergeTree` con identità per dispositivo ed evento. |
| [Worker notifiche](../server/fleet/management/commands/notification_worker.py) | Elabora gli eventi, aggiorna lo storico e la presenza, spedisce la coda persistente via SMTP, Telegram o Web Push e gestisce i tentativi di consegna. |

## Telemetria, comandi e ricevute

Il servizio Android acquisisce il GPS con un intervallo richiesto più breve a sistema armato. L’app usa lo stesso flusso di posizione per mappa, protezione e raccolta, con criteri distinti per la visualizzazione del segnale e per l’allarme. I profili BLE leggono in sola lettura. I sensori sul cloud alimentano la sezione Energia, mentre l’Orion XS alimenta soltanto la dashboard locale. I percorsi web filtrano i fix e sommano i tratti plausibili. I chilometri sono una stima e lo storico può contenere interruzioni.

I topic usano il prefisso `camperok/v1/devices/<uuid>/`. Il telefono pubblica `telemetry`, `events`, `state` e `command-results` e riceve `commands` e `receipts`. Il trasporto usa QoS 1, con pubblicazioni senza retain. Gli [schemi JSON](../contracts/v1/schemas) e gli [esempi](../contracts/v1/examples) descrivono i payload v1. Le [specifiche HTTP](../postman/specs) coprono anche associazione e Web Push.

La coda Room distingue le posizioni e le misure dagli eventi operativi urgenti. Il telefono ritenta fino alla ricevuta applicativa. La conferma MQTT attesta la ricezione del broker, mentre la ricevuta applicativa indica l’esito di elaborazione. UUID di batch ed eventi supportano la deduplicazione. In caso di ClickHouse indisponibile, i batch delle serie temporali restano in attesa. Gli eventi operativi possono continuare via MySQL se disponibile, e il dettaglio può essere completato con le coordinate quando i dati arrivano.

Un comando remoto specifica lo stato desiderato e la versione di stato attesa. Il server lo accoda e lo invia via broker. Il telefono verifica identità, revisione e scadenza, applica il comando e invia l’esito. La conferma in interfaccia va letta dopo la risposta del telefono. Con rete assente si può usare il PIN locale già associato e i nuovi eventi restano in coda finché c’è spazio.

## Identità, accessi e servizi esterni

- Un record `Device` rappresenta l’installazione sul telefono e porta il nome del camper e quello del telefono. L’UUID identifica la stessa installazione su Room, MQTT e cloud. Cambiare telefono e mantenere la continuità del veicolo richiede oggi una gestione esplicita.
- Gli account web attivi hanno accesso globale all’istanza. L’abilitazione del PIN è per utente e dispositivo e controlla le operazioni locali. Il telefono riceve revisioni delle abilitazioni e conferma quelle applicate. Una revoca resta in attesa finché il telefono non si sincronizza.
- L’associazione del telefono separa credenziali MQTT e token HTTPS. Il codice breve identifica una richiesta valida per pochi minuti. Il gestore approva sul web e il telefono usa un segreto indipendente per recuperare la configurazione e confermare la connessione. Durante un rinnovo la transizione è completata solo dopo la prova delle nuove credenziali.
- Google Maps fornisce la cartografia. Il geocoding inverso è separato e avviene su richiesta nel dettaglio web o quando un modello di notifica attivo lo richiede. GPS, dati della mappa e invio di una notifica hanno dipendenze operative distinte.
