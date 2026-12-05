# Interfaccia web

Accedere con l’account consegnato dall’amministratore dell’istanza. **Panoramica** mostra tutti i camper attivi dell’installazione. Ogni account abilitato ha gli stessi poteri di gestione web, inclusi accesso a posizione e percorsi e comandi di armamento/disarmo. Creare un account soltanto per chi deve avere questi poteri.

## Consultare e comandare un camper

| Vista | Operazioni |
| --- | --- |
| **Panoramica** | Controllare stato, presenza e ultimo evento. Usare il comando di protezione e attendere l’esito del telefono. Con telefono offline o comando scaduto, verificare lo stato prima di effettuare un nuovo tentativo. |
| **Posizione** | Consultare ultimo fix, orario e accuratezza. Un fix vecchio rappresenta l’ultima posizione conosciuta. La mappa richiede la chiave Maps web, mentre le coordinate restano consultabili quando disponibili. |
| **Percorsi** | Impostare un intervallo di date e consultare tracciati, giornate e chilometri stimati, con date in `Europe/Rome`. I vuoti GPS e i punti poco accurati possono interrompere il percorso. In caso di troppi punti, ridurre l’intervallo. |
| **Energia** | Consultare misure recenti, grafici per periodo e righe di dettaglio per solare, caricabatterie IP22 e BMS. Le lacune indicano assenza di campioni utili. |
| **Eventi** | Aprire il dettaglio di allarmi, comandi, accessi o notifiche. Dove disponibile, la posizione è associata all’ora dell’evento. Premere il pulsante di risoluzione dell’indirizzo per usare il geocoding opzionale. |
| **Notifiche** | Gestire eventi da inviare, tempi online/offline, destinatari e nomi di camper e telefono. Consultare lo stato degli ultimi invii. |

## Associazione o rinnovo del telefono

1. Sul telefono, con il sistema **NON ATTIVO**, aprire **Collegamento cloud** e inserire l’origine HTTPS del proprio server, ad esempio `https://camperok.example.org`. Premere **Genera codice**. Il codice di otto cifre scade dopo 15 minuti.
2. Sul web, in **Panoramica → Associa o rinnova un telefono**, inserire il codice mostrato sul proprio telefono. Controllare identità e nomi e scegliere **Autorizza questo telefono**.
3. Attendere la conferma sul telefono e aggiornare lo stato sul web. Per un rinnovo della stessa installazione, il telefono verifica le nuove credenziali prima di confermare la sostituzione delle precedenti. È possibile annullare una richiesta in corso e ripartire.
4. Alla prima registrazione, abilitare almeno un utente per il PIN. Il rinnovo riguarda l’UUID già esistente e conserva storico e PIN. Un telefono sostitutivo con una nuova installazione riceve un nuovo UUID e va gestito come nuovo dispositivo.

## Utenti e PIN

Da **Gestisci utenti** creare o modificare l’account web. Dal dispositivo aprire **Utenti e PIN**, abilitare l’utente e generare il codice di attivazione di otto cifre, valido dieci minuti. Consegnarlo alla persona interessata per la procedura nell’app. La password web e il PIN Android sono indipendenti. La pagina del dispositivo mostra l’abilitazione del PIN e la conferma di sincronizzazione.

Disabilitare un utente revoca anche i suoi PIN. Riabilitarlo richiede nuove associazioni. Per togliere il PIN di un solo telefono usare la revoca nella relativa pagina del dispositivo. Per rimuovere un account, **Elimina utente** disabilita l’accesso, rimuove i campi del profilo, revoca i PIN e mantiene un identificativo tecnico per lo storico. Il proprio account e l’ultimo gestore attivo sono protetti. Un telefono offline applica le revoche quando si sincronizza.

## Notifiche

1. In **Quali avvisi inviare**, attivare la regola del camper e scegliere gli eventi. Si possono impostare tempi distinti di attesa offline da armato e disarmato, oltre al tempo per considerare stabile il ritorno online. La prima connessione è silenziosa e il recupero viene comunicato a chi ha ricevuto l’avviso offline.
2. Inserire indirizzi email o identificativi chat Telegram in **Destinatari email e Telegram**. Per Telegram il destinatario deve avere avviato il bot o il bot deve avere accesso al gruppo. SMTP e bot vanno [configurati sul server](deployment.md#configurazione-dei-provider).
3. Per Web Push, sul browser destinatario scegliere **Attiva su questo dispositivo** e concedere il permesso. Su Android usare Chrome. Su iPhone/iPad da iOS 16.4 aprire Safari, aggiungere CamperOk alla schermata Home e riaprirlo dall’icona prima di attivare. La sottoscrizione è associata al browser e all’account e può restare attiva dopo il logout. Usare **Disattiva** sui dispositivi condivisi.
4. In **Ultimi invii**, verificare gli errori o i tentativi in corso. Lo stato **Inviata** attesta l’accettazione da parte del fornitore. I permessi del dispositivo, le modalità silenziose e le scadenze di consegna possono incidere sulla ricezione.

Le soglie di batteria si impostano [sul telefono](app-android.md#gps-allarmi-e-pannello). Il testo degli avvisi si personalizza tramite [i modelli sul server](../server/notification_templates/README.md).
