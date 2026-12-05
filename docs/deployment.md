# Deploy

## Ambiente locale

Servono Python 3, Docker Engine o Docker Desktop e Docker Compose. Da un checkout pulito, eseguire dalla radice del progetto.

```sh
python3 scripts/init_dev_env.py
python3 scripts/configure_mqtt_dev.py
docker compose --env-file infra/dev/.env -f infra/dev/compose.yaml up --build -d
```

Controllare che il web risponda su `http://127.0.0.1:8000/api/v1/health/live`, poi creare il primo gestore con `python3 scripts/create_dev_manager.py`. Il file privato `infra/dev/secrets/accesso-web.json` contiene i dati per accedere. MySQL, ClickHouse e broker salvano i dati nei volumi Compose. Per fermare lo stack usare `stop` con gli stessi argomenti Compose. La rimozione dei volumi elimina i dati.

Per le prove MQTT, aprire una [build debug](app-android.md#installazione) sul telefono o emulatore di prova almeno una volta, quindi eseguire `python3 scripts/provision_android_dev.py --serial SERIALE_ADB --name 'Camper di prova'` dalla radice. Questo percorso usa ADB, loopback e la configurazione di sviluppo. Per provare l’associazione utente via web nell’ambiente debug, usare gli strumenti locali descritti in [Manutenzione](manutenzione.md#verifiche-ripetibili). L’associazione standard in esercizio richiede HTTPS, WSS e autenticazione dinamica del broker.

## Requisiti di produzione

Un host Linux con Docker, plugin Compose, Nginx, Python 3, `logrotate`, DNS pubblico e TLS. Per un’istanza con pochi camper, 2 vCPU, 4 GiB di RAM e 40 GiB SSD sono un punto di partenza da misurare. Il [dimensionamento](analisi-open-source.md#dimensionamento-del-server) spiega come stimare lo spazio e il carico. Le immagini sono fissate per digest in [images.lock.env](../infra/prod/images.lock.env). Verificare che siano disponibili per l’architettura dell’host prima di allestire il servizio.

Usare un unico dominio pubblico e un certificato valido. Configurare il dominio tramite il bootstrap e tenere la configurazione Nginx effettiva nella directory dell’host o in un file locale escluso da Git.

| Configurazione | Dove intervenire |
| --- | --- |
| Dominio e HTTPS | Passare `--public-url` al bootstrap. L’origine salvata in `PUBLIC_BASE_URL` determina host Django, origine CSRF, URL dei dispositivi, controllo salute e valore predefinito del soggetto Web Push. In un aggiornamento conservare lo stesso valore nel file privato `.env` o eseguire il bootstrap con l’URL dell’istanza. |
| Reverse proxy | Adattare l’[esempio Nginx](../infra/prod/nginx/camperok.conf.example) e i percorsi dei certificati. Inoltrare il sito a `127.0.0.1:18000` e `/mqtt` a `127.0.0.1:19001` con upgrade WebSocket. Tenere MySQL e ClickHouse sulla rete interna e pubblicare soltanto 80/443. |
| Prerequisiti e attivazione | Installare Docker e Nginx con le procedure della distribuzione. Su un host con layout `sites-available`, passare al comando `sh infra/prod/activate-nginx.sh` il percorso del virtual host preparato. La procedura controlla `nginx -t` e predispone un hook di rinnovo per Certbot. |
| APK e OTA | Firmare la build Android. Per abilitare l’OTA impostare `CAMPEROK_OTA_BASE_URL` oppure `OTA_BASE_URL` in `android/secrets.properties` prima di compilarla. Il server per GPS, MQTT e PIN si sceglie in fase di associazione del telefono. |
| Sorgente della release | Nel file `infra/prod/.env` impostare `CAMPEROK_SOURCE_URL` con un URL accessibile senza credenziali al sorgente della release in esecuzione. Il link appare in **Licenza e sorgente**. Per versioni modificate offerte via rete, la sezione 13 dell’[AGPLv3](../LICENSE) richiede di offrire gratuitamente il sorgente corrispondente a tutti gli utenti che interagiscono da remoto. Aggiornare l’URL assieme alla release. |
| Percorsi persistenti | Compose monta `/opt/camperok/broker-auth`, `notification-templates` e `android-updates`. La procedura di aggiornamento usa anche `/opt/camperok/releases/<release>`, `/opt/camperok/current`, `/opt/camperok/static` e `/opt/camperok/backups`. |

## Prima installazione

Da `/opt/camperok/releases/<release>`, con i permessi necessari per Docker e i percorsi host, preparare le credenziali e avviare gli archivi. Sostituire `prima-release` e l’URL di esempio con quelli dell’istanza. Compose richiede la rete esterna `camperok_smtp`. Crearla solo se manca e dopo aver verificato che la subnet non si sovrapponga alle reti dell’host. Se si riutilizza una rete diversa dall’esempio, impostare `CAMPEROK_SMTP_WORKER_IP` nel file `.env` della release su un indirizzo libero di quella rete.

```sh
python3 scripts/init_prod_env.py --release prima-release --public-url https://camperok.example.org
install -d -m 0755 /opt/camperok/static /opt/camperok/android-updates
docker network create --driver bridge --internal --subnet 172.30.246.0/29 --gateway 172.30.246.1 camperok_smtp
python3 scripts/sync_notification_templates.py --destination /opt/camperok/notification-templates
sh infra/prod/compose.sh config --quiet
sh infra/prod/compose.sh build web
sh infra/prod/compose.sh up -d --wait mysql clickhouse
sh infra/prod/compose.sh run --rm --no-deps web python manage.py migrate --noinput
sh infra/prod/compose.sh run --rm -T --no-deps web python manage.py bootstrap_manager < infra/prod/secrets/accesso-web.json
```

Il broker di produzione richiede uno snapshot valido di password e ACL prima dell’avvio. Il worker crea la prima generazione partendo dalle credenziali generate e da MySQL.

```sh
install -d -m 0755 -o 10001 -g 10001 /opt/camperok/broker-auth
install -m 0600 -o 10001 -g 10001 infra/prod/secrets/mqtt-passwords /opt/camperok/broker-auth/bootstrap-passwords
sh infra/prod/compose.sh run --rm --no-deps worker python manage.py publish_broker_credentials
sh infra/prod/compose.sh up -d --wait
sh infra/prod/compose.sh cp web:/app/staticfiles/. /opt/camperok/static
test -e /opt/camperok/current || ln -s "$PWD" /opt/camperok/current
```

Attivare il virtual host Nginx, installare la configurazione di rotazione log adattata all’host e controllare `/api/v1/health/live` via HTTPS. Accedere come gestore e [associare un telefono](web.md#associazione-o-rinnovo-del-telefono). Controllare che una posizione arrivi sul web e che il telefono riceva la conferma del cloud. Tenere `.env`, `secrets/`, credenziali MQTT e backup fuori da Git e dai log. I file segreti creati dal bootstrap hanno permessi `0600`.

## Configurazione dei provider

| Funzione | Configurazione privata |
| --- | --- |
| Mappa web | `infra/prod/secrets/google-maps-web.env` con `GOOGLE_MAPS_WEB_API_KEY`. Limitare la chiave JavaScript al dominio HTTPS e a Maps JavaScript API. La chiave Android è separata. |
| Indirizzi da coordinate | `infra/prod/secrets/google-geocoding.env` con `GOOGLE_GEOCODING_API_KEY`. Usare una chiave server limitata a Geocoding API e agli IP di uscita previsti. Viene letta da `web` e `notifications`. |
| Email e Telegram | Usare [notifications.env.example](../infra/prod/notifications.env.example) come struttura per `infra/prod/secrets/notifications.env`. Compilare il canale necessario. Usare SMTP autenticato con TLS oppure un relay privato limitato al worker. Impostare `TELEGRAM_BOT_TOKEN` nel worker. Abilitare poi le regole e i destinatari dal web. |
| Web Push | Con le dipendenze Python del server disponibili, eseguire `python3 scripts/init_web_push.py infra/prod/secrets`. Lo script conserva la coppia VAPID esistente e scrive due file. Fare backup sicuro della chiave privata, perché una rotazione richiede la registrazione delle sottoscrizioni con la nuova coppia. |

Dopo un cambiamento a `env_file`, ricreare i container che leggono il file. Per forzare l’aggiornamento di web e worker notifiche usare `sh infra/prod/compose.sh up -d --no-deps --force-recreate web notifications`. Completare con le [verifiche operative](manutenzione.md).
