(() => {
  'use strict';
  const root = document.getElementById('push-settings');
  if (!root) return;
  const endpoint = root.dataset.endpoint;
  const status = document.getElementById('push-status');
  const list = document.getElementById('push-list');
  const enable = document.getElementById('push-enable');
  const label = document.getElementById('push-label');
  let config, registration, busy = false;
  /** Mostra il risultato di un’operazione nel pannello delle notifiche browser. */
  const say = text => { status.textContent = text; };
  /** Converte il valore della sottoscrizione fra stringa Base64 URL-safe e byte richiesti dal browser. */
  const b64 = value => Uint8Array.from(atob(value.replace(/-/g, '+').replace(/_/g, '/').padEnd(Math.ceil(value.length / 4) * 4, '=')), c => c.charCodeAt(0));
  /** Invia richieste relative alle sottoscrizioni con credenziali di sessione e protezione CSRF. */
  async function api(path = '', body) {
    const response = await fetch(endpoint + path, {method: body === undefined ? 'GET' : 'POST',
      credentials: 'same-origin', redirect: 'error', cache: 'no-store',
      headers: {'Content-Type': 'application/json', 'X-CSRFToken': document.querySelector('[name=csrfmiddlewaretoken]').value},
      ...(body === undefined ? {} : {body: JSON.stringify(body)})});
    let result;
    try { result = await response.json(); } catch (_) { throw new Error('Sessione scaduta o servizio non disponibile. Ricarica la pagina e accedi di nuovo.'); }
    if (!response.ok) throw new Error(result.error || 'Operazione non riuscita. Riprova.');
    return result;
  }
  /** Costruisce i comandi applicabili alle sottoscrizioni mostrate per questo account. */
  function controls() {
    enable.disabled = busy || !registration || !config?.public_key;
    list.querySelectorAll('button').forEach(button => { button.disabled = busy; });
  }
  /** Allinea l’elenco dei browser al server e aggiorna le azioni disponibili. */
  async function refresh() {
    config = await api();
    list.replaceChildren();
    if (!config.subscriptions.length) {
      const empty = document.createElement('p'); empty.className = 'muted'; empty.textContent = 'Nessun dispositivo registrato per il tuo account su questo camper.'; list.append(empty);
    }
    for (const sub of config.subscriptions) {
      const row = document.createElement('div'); row.className = 'push-device';
      const description = document.createElement('div');
      const name = document.createElement('strong'); name.textContent = sub.label;
      const state = document.createElement('small'); state.textContent = sub.enabled ? 'Ricezione abilitata per questo camper' : 'Ricezione disattivata o registrazione scaduta';
      description.append(name, state); row.append(description);
      if (sub.enabled) {
        for (const [operation, title] of [['test', 'Invia prova'], ['revoke', 'Disattiva']]) {
          const button = document.createElement('button'); button.type = 'button'; button.textContent = title; button.className = 'secondary';
          /** Gestisce il clic su `button` nel controllo e aggiorna la vista interessata. */
          button.addEventListener('click', async () => {
            if (busy) return;
            busy = true; controls();
            try {
              await api(`${sub.id}/${operation}/`, {});
              await refresh();
              say(operation === 'test' ? 'Prova accodata per questo dispositivo. Controlla le notifiche; l’esito sarà visibile negli ultimi invii.' : 'Ricezione disattivata per questo camper. Gli altri camper restano invariati.');
            } catch (error) { say(error.message); }
            finally { busy = false; controls(); }
          });
          row.append(button);
        }
      }
      list.append(row);
    }
    controls();
  }
  /** Gestisce il clic su `enable` nel controllo e aggiorna la vista interessata. */
  enable.addEventListener('click', async () => {
    if (busy || !registration || !config?.public_key) return;
    if (!label.value.trim()) { say('Assegna un nome a questo dispositivo.'); label.focus(); return; }
    busy = true; controls();
    try {
      // Called directly from a user gesture, before any network request (required by iOS).
      const permission = await Notification.requestPermission();
      if (permission !== 'granted') throw new Error('Permesso non concesso. Puoi abilitarlo nelle impostazioni notifiche del browser o di CamperOk sul telefono.');
      let subscription = await registration.pushManager.getSubscription();
      if (!subscription) subscription = await registration.pushManager.subscribe({userVisibleOnly: true, applicationServerKey: b64(config.public_key)});
      const result = await api('', {label: label.value.trim(), subscription: subscription.toJSON()});
      await refresh();
      say(result.policy_enabled ? 'Telefono registrato. Premi «Invia prova» per verificare la ricezione.' : 'Telefono registrato. Abilita «Notifiche abilitate» qui sotto e premi Salva, poi invia la prova.');
    } catch (error) {
      say(error.name === 'NotAllowedError' ? 'Notifiche bloccate: controlla i permessi nelle impostazioni del telefono.' : error.message || 'Registrazione non riuscita. Riprova.');
    } finally { busy = false; controls(); }
  });
  (async () => {
    try {
      await refresh();
      const ios = /iPad|iPhone|iPod/.test(navigator.userAgent) || (navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1);
      if (ios && !matchMedia('(display-mode: standalone)').matches && !navigator.standalone) {
        say('Su iPhone/iPad: apri questo sito in Safari → Condividi → Aggiungi alla schermata Home. Poi apri CamperOk dalla nuova icona e torna qui.'); return;
      }
      if (!window.isSecureContext || !('serviceWorker' in navigator) || !('PushManager' in window) || !('Notification' in window)) {
        say('Questo browser non supporta le notifiche push. Usa una versione aggiornata di Safari, Chrome o Firefox.'); return;
      }
      if (!config.public_key) { say('Il servizio push non è ancora configurato sul server.'); return; }
      const registered = await navigator.serviceWorker.register('/service-worker.js', {scope: '/', updateViaCache: 'none'});
      await registered.update();
      const installing = registered.installing || registered.waiting;
      if (installing && installing.state !== 'activated') {
        await new Promise((resolve, reject) => {
          const timeout = setTimeout(() => { installing.removeEventListener('statechange', changed); reject(new Error('Worker update timeout')); }, 10000);
          /** Aggiorna l’interfaccia quando cambia la capacità del browser di ricevere push. */
          function changed() {
            if (installing.state === 'activated') { clearTimeout(timeout); installing.removeEventListener('statechange', changed); resolve(); }
            else if (installing.state === 'redundant') { clearTimeout(timeout); installing.removeEventListener('statechange', changed); reject(new Error('Worker update failed')); }
          }
          installing.addEventListener('statechange', changed);
          changed();
        });
      }
      registration = await navigator.serviceWorker.ready;
      say(Notification.permission === 'denied' ? 'Notifiche bloccate nelle impostazioni del browser. Riabilitale prima di proseguire.' : 'Assegna un nome riconoscibile e attiva la ricezione su questo dispositivo.');
      controls();
    } catch (_) { say('Impossibile preparare le notifiche. Controlla la connessione e ricarica la pagina.'); }
  })();
})();
