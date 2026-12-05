# CamperOk

CamperOk monitora la posizione, gli allarmi e l’impianto elettrico di un camper. Un telefono Android a bordo raccoglie dati GPS e Bluetooth, continua ad acquisire senza rete e sincronizza gli eventi con un server autogestito. Dal web si possono consultare ultima posizione, percorsi, energia ed eventi, gestire gli avvisi e cambiare lo stato della protezione.

Il server è pensato per un’istanza privata. Può gestire più camper e più account, con accesso globale per ogni gestore. Ogni installazione configura il proprio dominio, i provider di notifica e, se necessario, l’origine degli aggiornamenti Android.

È un progetto realizzato da me per uso personale. Non mi assumo alcun tipo di responsabilità per il suo utilizzo.

## Documentazione

| Documento | Contenuto |
| --- | --- |
| [Architettura](docs/architettura.md) | Componenti, flussi dei dati, identità, protocollo e comportamento in caso di guasto |
| [App Android](docs/app-android.md) | Installazione, GPS, PIN, pannello, allarmi e configurazione Bluetooth |
| [Interfaccia web](docs/web.md) | Vista dei camper, utenti e PIN, associazione del telefono e notifiche |
| [Deploy](docs/deployment.md) | Ambiente locale, requisiti e installazione del server di produzione |
| [Manutenzione](docs/manutenzione.md) | Controlli, aggiornamenti web e Android, backup e ripristino |
| [Analisi per la pubblicazione open source](docs/analisi-open-source.md) | Portabilità, dimensionamento, supporto Bluetooth, autoprovisioning e privacy in Italia |

Per una prova locale, avviare lo stack Docker dalla [guida al deploy](docs/deployment.md#ambiente-locale) e compilare la [build debug Android](docs/app-android.md#installazione). Gli schemi dei messaggi sono in [contracts/v1](contracts/v1), le specifiche HTTP e le simulazioni in [postman](postman).

## Licenza e contributi

CamperOk è distribuito con la [GNU Affero General Public License, versione 3 (AGPL-3.0-only)](LICENSE). Le attribuzioni sono in [COPYRIGHT](COPYRIGHT) e nelle schermate **Licenza e sorgente** del web e dell’app. Consulta le [condizioni di garanzia e responsabilità](DISCLAIMER.md) e la [guida per contribuire](CONTRIBUTING.md).
