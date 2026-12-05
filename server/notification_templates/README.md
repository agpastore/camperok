# Modelli delle notifiche

I modelli di email, Telegram e Web Push sono file di testo UTF-8 con sintassi Django Template. Per ogni evento, usare `<canale>/<evento>.body.txt` e, per email e Web Push, `<canale>/<evento>.subject.txt`. I [modelli predefiniti](defaults) elencano i nomi disponibili.

## Personalizzazione

1. Modificare i file in `/opt/camperok/notification-templates/current/`, leggibili dall’UID `10001` (directory `0755`, file `0644`). Per applicare una modifica atomica, preparare il nuovo file e poi rinominarlo. Evitare segreti nei modelli.
2. I nuovi invii leggono i modelli al primo tentativo. I successivi tentativi di un messaggio già preparato mantengono lo stesso testo.
3. Durante il deploy, `scripts/sync_notification_templates.py` aggiorna `/opt/camperok/notification-templates/defaults/` e crea solo i file mancanti in `current/`. Per adottare un nuovo default, sostituire deliberatamente la copia personalizzata e conservare `current/` nei backup.

Un modello mancante usa quello incluso nell’immagine. In caso di file illeggibile, sintassi non valida, file oltre 32 KiB, corpo vuoto o oltre 4.000 caratteri, oggetto vuoto o oltre 200 caratteri o con ritorni a capo, il worker ricorre al modello predefinito e registra un avviso. Una variabile sconosciuta produce in genere testo vuoto.

## Variabili

| Variabili | Valore |
| --- | --- |
| `event_id`, `event_type`, `event_title`, `device_name` | Identità dell’evento e nome del dispositivo |
| `event_time`, `received_time` | Ora dell’evento e registrazione cloud, con fuso `Europe/Rome` |
| `detail_url`, `delayed`, `delay_note` | Collegamento autenticato al dettaglio e indicazione di ritardo, dove applicabile |
| `has_position`, `latitude`, `longitude`, `coordinates` | Disponibilità del fix e coordinate in gradi decimali |
| `position_time`, `position_accuracy_m`, `position_note` | Ora del fix, accuratezza dichiarata in metri e nota sull’associazione |
| `has_address`, `address`, `address_attribution` | Indirizzo opzionale e attribuzione Google Maps |
| `distance_m`, `radius_m`, `origin`, `state_version` | Distanza/raggio per spostamento o origine e versione del cambio di stato |
| `battery_percent`, `threshold_percent`, `external_power`, `episode_id`, `delay_seconds` | Dati sull’alimentazione e sulla batteria del telefono, quando disponibili |
| `service_battery_mode`, `service_battery_voltage`, `service_battery_charge_percent` | Modalità `voltage`/`charge` e misure della batteria servizi |
| `service_battery_threshold_voltage`, `service_battery_threshold_percent` | Soglie servizi in volt o percentuale |
| `gps_reason`, `gps_last_fix_age_seconds`, `gps_accuracy_m`, `gps_max_accuracy_m`, `gps_severe_accuracy_m`, `gps_severity` | Causa, età del fix, accuratezza e gravità per gli eventi GPS |

Il server associa l’ultimo fix utile precedente all’evento. La finestra è in genere di 60 secondi per gli eventi di spostamento e di 15 minuti per gli altri tipi a cui si può associare una posizione. Gli avvisi GPS applicano anche la soglia di accuratezza. Un fix associato può differire da quello che ha fatto scattare l’allarme. Le coordinate arrivate in ritardo possono completare lo storico, mentre gli invii già preparati mantengono il proprio testo.

Quando un modello di notifica attivo usa `address` o `has_address`, il geocoding opzionale può trasmettere il fix a Google. Se l’indirizzo è indisponibile, il messaggio viene comunque preparato. Nel dettaglio web la risoluzione si attiva su richiesta. L’eventuale indirizzo inserito nel messaggio rimane nel testo dell’invio. [Configurazione del provider](../../docs/deployment.md#configurazione-dei-provider) · [Attribuzione Google Geocoding](https://developers.google.com/maps/documentation/geocoding/policies)

## Esempio di messaggio

```django
Spostamento rilevato
{{ device_name }} · {{ event_time }}
{% if delayed %}{{ delay_note }}{% endif %}
Apri il dettaglio nell’area riservata: {{ detail_url }}
```
