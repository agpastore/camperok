'use strict';
(() => {
  const STATUS = {queued:'Registrato', published:'Inviato, in attesa del telefono', applied:'Applicato',
    rejected:'Rifiutato', unconfirmed:'Scaduto senza conferma: esito incerto'};
  const REASONS = {changed:'stato cambiato', unchanged:'era già in questo stato', expired:'arrivato scaduto',
    clock_unavailable:'orologio del telefono non verificato', future_command:'orario del comando non valido',
    stale_revision:'superato da un comando più recente', state_conflict:'lo stato era cambiato nel frattempo',
    queue_full:'coda del telefono piena'};
  const PHASES = {off:'non attiva', acquiring:'in attesa del riferimento GPS', ready:'pronta',
    degraded:'GPS insufficiente', confirming:'verifica spostamento in corso', alarm:'spostamento rilevato'};
  const ONLINE_MS = 45000, STATE_EVERY = 5000, SUMMARY_EVERY = 15000;
  const cards = [...document.querySelectorAll('[data-device]')];
  const dialog = document.getElementById('disarm-dialog');
  /** Legge il token della sessione usato per proteggere il comando web. */
  const csrf = () => document.querySelector('[name=csrfmiddlewaretoken]').value;
  const rome = new Intl.DateTimeFormat('it-IT', {timeZone:'Europe/Rome', dateStyle:'short', timeStyle:'short'});
  /** Seleziona un campo della scheda del dispositivo attraverso il suo attributo dati. */
  const field = (card, name) => card.querySelector(`[data-field="${name}"]`);
  /** Aggiorna il testo di un campo senza interpretare il valore come HTML. */
  const put = (card, name, text) => { field(card, name).textContent = text; };
  /** Formatta una misura in italiano conservando la distinzione tra dato mancante e zero. */
  const number = (value, digits = 0) => value == null ? null : value.toLocaleString('it-IT', {maximumFractionDigits:digits, minimumFractionDigits:digits});
  /** Formatta l’età di uno stato per la panoramica. */
  function ago(seconds) {
    if (seconds == null) return '';
    if (seconds < -60) return 'orario nel futuro';
    if (seconds < 60) return 'adesso';
    if (seconds < 3600) return Math.floor(seconds / 60) + ' min fa';
    if (seconds < 86400) return Math.floor(seconds / 3600) + ' h fa';
    return Math.floor(seconds / 86400) + ' giorni fa';
  }
  /** Converte l’orario ISO dell’evento in tempo trascorso da mostrare nella scheda. */
  const since = iso => iso ? (Date.now() - Date.parse(iso)) / 1000 : null;
  /** Comincia dall’icona prevista per lo stato e aggiorna la rappresentazione nella scheda. */
  const icon = name => `<svg class="icon" aria-hidden="true"><use href="/static/fleet/icons.svg#${name}"></use></svg>`;

  /** Aggiorna l’azione disponibile in base alla revisione, al collegamento e agli eventuali comandi in attesa. */
  function commandButton(card, d, online) {
    const button = card.querySelector('.command'), hint = card.querySelector('.command-hint');
    const known = d.armed !== null && d.state_version !== null;
    const target = !d.armed;  // The only meaningful action is the opposite of the confirmed state.
    button.dataset.armed = String(target);
    button.classList.toggle('secondary', !target);
    button.innerHTML = icon('shield') + `<span>${known ? (target ? 'Attiva protezione' : 'Disattiva protezione') : 'Stato non confermato'}</span>`;
    let reason = '';
    if (card.dataset.busy === 'true') reason = 'Invio del comando in corso…';
    else if (!known) reason = 'Il telefono non ha ancora inviato il suo stato.';
    else if (!online) reason = 'Disponibile quando il telefono torna online.';
    else if (!d.tracking_active || d.tracking_state_version !== d.state_version) reason = 'In attesa che il telefono confermi il GPS.';
    button.disabled = Boolean(reason);
    hint.textContent = reason || 'Diventa effettivo dopo la conferma del telefono.';
  }

  /** Aggiorna nella scheda lo stato della protezione, la presenza e i riferimenti per la prossima azione. */
  function renderState(card, d) {
    const online = Boolean(d.last_seen_at) && since(d.last_seen_at) * 1000 < ONLINE_MS;
    const phase = d.movement_status?.phase || 'off';
    card.dataset.version = d.state_version ?? '';
    card.dataset.online = String(online);
    card.dataset.state = d.armed === null ? 'unknown' : d.armed ? 'armed' : 'off';
    card.dataset.phase = phase;
    const alarm = phase === 'alarm';
    card.querySelector('.alarm-banner').hidden = !alarm;
    const state = card.querySelector('.state');
    state.textContent = alarm ? 'ALLARME' : d.armed === null ? 'Stato non confermato' : d.armed ? 'ATTIVO' : 'NON ATTIVO';
    if (!online && d.armed !== null) {
      const note = document.createElement('small'); note.textContent = 'ultimo stato noto'; state.append(note);
    }
    card.querySelector('.connection-badge').textContent = online ? 'Telefono online' : 'Telefono non raggiungibile';
    card.querySelector('.last-contact').textContent = d.last_seen_at ?
      (online ? '' : 'Ultimo contatto ' + ago(since(d.last_seen_at))) : 'Nessun contatto ricevuto';
    card.querySelector('.last-contact').title = d.last_seen_at ? rome.format(new Date(d.last_seen_at)) : '';
    card.querySelector('.protection').textContent = d.movement_status ?
      `Sorveglianza spostamento: ${PHASES[phase] || 'stato non disponibile'} · raggio ${d.movement_status.radius_m} m` :
      'Sorveglianza spostamento: stato non disponibile';
    card.querySelector('.sync-status').textContent =
      `Coda sul telefono: ${d.queue_count} elementi · GPS ${d.tracking_active ? 'avviato' : 'non avviato'}`;
    commandButton(card, d, online);
    const power = d.phone_power_status;
    if (power) {
      put(card, 'phone', power.battery_percent == null ? '—' : power.battery_percent + '%');
      put(card, 'phone-detail', power.external_power === false ? 'Alimentazione assente' : power.external_power ? 'Alimentato' : 'Alimentazione non nota');
      field(card, 'phone-detail').classList.toggle('warning', power.external_power === false);
    } else { put(card, 'phone', '—'); put(card, 'phone-detail', 'Dato non disponibile'); }
  }

  /** Aggiorna il riscontro dei comandi del dispositivo con l’esito restituito dal server. */
  async function renderHistory(card) {
    const id = card.dataset.device;
    const [movement, commands] = await Promise.all([
      fetch(`/api/v1/devices/${id}/movement-events`, {cache:'no-store'}),
      fetch(`/api/v1/devices/${id}/commands`, {cache:'no-store'})]);
    if (!movement.ok || !commands.ok) throw new Error('Dati non disponibili');
    const events = card.querySelector('.movement-events'); events.replaceChildren();
    for (const e of await movement.json()) {
      const item = document.createElement('li');
      item.textContent = `${rome.format(new Date(e.observed_at))} · ${e.details.phase === 'started' ? 'Spostamento rilevato' : 'Chiuso con la disattivazione'} · ${Math.round(e.details.distance_m)} m`;
      events.append(item);
    }
    if (!events.children.length) events.append(Object.assign(document.createElement('li'), {textContent:'Nessun allarme ricevuto.'}));
    const list = card.querySelector('.commands'); list.replaceChildren();
    for (const c of await commands.json()) {
      const item = document.createElement('li');
      item.textContent = `${rome.format(new Date(c.issued_at))} · ${c.armed ? 'Attiva' : 'Disattiva'} · ${STATUS[c.status] || c.status}` +
        (c.result ? ` (${REASONS[c.result.reason] || c.result.reason})` : '');
      list.append(item);
    }
    if (!list.children.length) list.append(Object.assign(document.createElement('li'), {textContent:'Nessun comando inviato dal web.'}));
  }

  /** Raccoglie i riepiloghi di posizione ed energia e aggiorna le tessere della scheda. */
  async function renderSummary(card) {
    const id = card.dataset.device;
    try {
      const r = await fetch(`/api/v1/devices/${id}/position`, {cache:'no-store'});
      if (!r.ok) throw new Error();
      const p = await r.json();
      put(card, 'position', p.position ? ago(p.age_seconds) : 'Nessun fix');
      put(card, 'position-detail', p.position ? (p.position.accuracy_m == null ? 'Accuratezza non nota' : `Precisione ±${Math.round(p.position.accuracy_m)} m`) : 'Nessuna posizione registrata');
      field(card, 'position').classList.toggle('stale', p.position && p.age_seconds > 300);
    } catch (_) { put(card, 'position', '—'); put(card, 'position-detail', 'Non disponibile'); }
    try {
      const r = await fetch(`/api/v1/devices/${id}/telemetry/latest`, {cache:'no-store'});
      if (!r.ok) throw new Error();
      const sources = (await r.json()).sources;
      /** Seleziona una sorgente energetica da usare nel riepilogo del dispositivo. */
      const pick = kind => sources.filter(s => s.kind === kind).sort((a, b) => a.age_seconds - b.age_seconds)[0];
      const bms = pick('bms'), solar = pick('solar');
      /** Prepara l’etichetta che indica una misura datata o momentaneamente indisponibile. */
      const staleNote = s => s.freshness === 'fresh' ? '' : ' · non aggiornato';
      if (bms) {
        const v = bms.latest.values;
        put(card, 'battery', v.charge_percent == null ? (number(v.voltage, 2) ?? '—') + ' V' : number(v.charge_percent) + '%');
        put(card, 'battery-detail', [v.voltage == null ? null : number(v.voltage, 2) + ' V',
          v.current == null ? null : (v.current > 0 ? '+' : '') + number(v.current, 1) + ' A'].filter(Boolean).join(' · ') + staleNote(bms));
      } else if (solar && solar.latest.values.voltage != null) {
        put(card, 'battery', number(solar.latest.values.voltage, 2) + ' V');
        put(card, 'battery-detail', 'Tensione dal regolatore solare' + staleNote(solar));
      } else { put(card, 'battery', '—'); put(card, 'battery-detail', 'Nessun BMS collegato'); }
      if (solar) {
        const v = solar.latest.values;
        put(card, 'solar', v.pv_power == null ? '—' : number(v.pv_power) + ' W');
        put(card, 'solar-detail', (v.yield_kwh == null ? solar.latest.state_label : `Oggi ${number(v.yield_kwh, 2)} kWh`) + staleNote(solar));
      } else { put(card, 'solar', '—'); put(card, 'solar-detail', 'Nessun regolatore collegato'); }
    } catch (_) {
      for (const name of ['battery', 'solar']) { put(card, name, '—'); put(card, name + '-detail', 'Non disponibile'); }
    }
  }

  let busy = false, lastSummary = 0, timer = null;
  /** Rilegge i dati della panoramica e aggiorna ogni scheda con il relativo stato. */
  async function refresh() {
    clearTimeout(timer);
    if (busy || document.hidden) return;
    busy = true;
    try {
      const response = await fetch('/api/v1/devices', {cache:'no-store'});
      if (!response.ok) throw new Error(response.status === 401 || response.status === 403 ? 'Sessione scaduta: accedi di nuovo.' : 'Cloud non disponibile');
      const summary = Date.now() - lastSummary >= SUMMARY_EVERY;
      const work = [];
      for (const d of await response.json()) {
        const card = cards.find(c => c.dataset.device === d.id);
        if (!card) continue;
        renderState(card, d);
        work.push(renderHistory(card).catch(() => {}));
        if (summary) work.push(renderSummary(card));
      }
      if (summary) lastSummary = Date.now();
      await Promise.all(work);
    } catch (error) {
      for (const card of cards) {
        card.dataset.online = 'false'; card.dataset.state = 'unknown'; card.dataset.phase = 'unknown';
        card.querySelector('.state').textContent = 'Stato non verificato';
        card.querySelector('.protection').textContent = error.message;
        card.querySelector('.connection-badge').textContent = 'Connessione web non disponibile';
        const button = card.querySelector('.command'); button.disabled = true;
        card.querySelector('.command-hint').textContent = 'Riprova quando la connessione torna disponibile.';
      }
    } finally {
      busy = false;
      if (!document.hidden) timer = setTimeout(refresh, STATE_EVERY);
    }
  }

  /** Invia lo stato desiderato con la revisione mostrata e verifica l’esito del comando in seguito. */
  async function send(card, armed) {
    card.dataset.busy = 'true'; card.querySelector('.command').disabled = true;
    const feedback = card.querySelector('.feedback');
    try {
      const response = await fetch(`/api/v1/devices/${card.dataset.device}/commands`, {method:'POST',
        headers:{'Content-Type':'application/json', 'X-CSRFToken':csrf()},
        body:JSON.stringify({armed, expected_state_version:Number(card.dataset.version)})});
      const result = await response.json();
      feedback.classList.toggle('error', !response.ok);
      feedback.textContent = response.ok ? 'Comando inviato: attendo la conferma del telefono.' : result.error || 'Richiesta rifiutata.';
    } catch (_) {
      feedback.classList.add('error');
      feedback.textContent = 'Risposta non ricevuta: controlla gli esiti dei comandi prima di riprovare.';
    } finally { card.dataset.busy = 'false'; await refresh(); }
  }

  for (const card of cards) /* Gestisce il clic su `dialog` nel controllo e aggiorna la vista interessata. */ card.querySelector('.command').addEventListener('click', event => {
    const armed = event.currentTarget.dataset.armed === 'true';
    if (armed || !dialog?.showModal) { if (armed || window.confirm('Disattivare la protezione?')) send(card, armed); return; }
    dialog.querySelector('[data-dialog-name]').textContent = card.dataset.name;
    dialog.returnValue = '';
    dialog.addEventListener('close', () => { if (dialog.returnValue === 'confirm') send(card, false); }, {once:true});
    dialog.showModal();
  });
  /** Aggiorna i dati quando la pagina torna visibile, evitando interrogazioni inutili in background. */
  document.addEventListener('visibilitychange', () => { if (document.hidden) clearTimeout(timer); else refresh(); });
  refresh();
})();
