/* Release 20261031-10. No fetch handler: authenticated pages and API responses are never cached. */
/** Attiva il nuovo service worker senza aspettare la chiusura di tutte le pagine. */
self.addEventListener('install', () => self.skipWaiting());
/** Prende in carico le pagine già aperte dopo l’attivazione del worker. */
self.addEventListener('activate', event => event.waitUntil(self.clients.claim()));
/** Ammette collegamenti di notifica riconducibili allo stesso sito e sceglie una pagina di ripiego per i valori non validi. */
function notificationDestination(value) {
  try {
    const candidate = new URL(typeof value === 'string' ? value : '/', self.location.origin);
    if (candidate.origin === self.location.origin && /^\/devices\/[0-9a-f-]+\/events\/[0-9a-f-]+\/$/.test(candidate.pathname)) return candidate.href;
  } catch (_) { /* untrusted notification data */ }
  return new URL('/', self.location.origin).href;
}
/** Converte il payload push in una notifica visuale, con valori di ripiego per i dati non validi. */
self.addEventListener('push', event => {
  let data = {};
  try { data = event.data ? event.data.json() : {}; } catch (_) { /* visible fallback */ }
  if (!data || typeof data !== 'object') data = {};
  // Older browsers receive declarative JSON as an ordinary push event.
  // Safari handles immutable declarative messages directly, without this handler.
  if (data.web_push === 8030 && data.notification && typeof data.notification === 'object') {
    data = {...data.notification, url: data.notification.navigate};
  }
  /** Usa il testo ricevuto solo se valido, con limite di lunghezza e messaggio predefinito. */
  const text = (value, fallback, limit) => typeof value === 'string' && value ? value.slice(0, limit) : fallback;
  event.waitUntil(self.registration.showNotification(text(data.title, 'CamperOk', 200), {
    body: text(data.body, 'È disponibile un nuovo avviso. Apri CamperOk per i dettagli.', 1800),
    icon: '/static/fleet/pwa-192.png', badge: '/static/fleet/push-badge.png',
    tag: text(data.tag, 'camperok-avviso', 100),
    // Safari supports native navigation even when the PWA is suspended.
    // Browsers without this option retain the notificationclick fallback below.
    navigate: notificationDestination(data.url),
    data: {url: notificationDestination(data.url)}
  }));
});
/** Apre o riusa una finestra del sito e gestisce gli errori di navigazione e messa a fuoco. */
self.addEventListener('notificationclick', event => {
  event.notification.close();
  const destination = notificationDestination(event.notification.data?.url);
  event.waitUntil((async () => {
    const windows = await self.clients.matchAll({type: 'window', includeUncontrolled: true});
    // Prefer the visible window; a suspended/stale client may reject navigate().
    windows.sort((a, b) => Number(b.visibilityState === 'visible') - Number(a.visibilityState === 'visible'));
    for (const client of windows) {
      if (new URL(client.url).origin !== self.location.origin || !('navigate' in client)) continue;
      try { await client.focus(); } catch (_) { /* navigation may still work */ }
      try {
        const navigated = await client.navigate(destination);
        if (navigated) {
          try { await navigated.focus(); } catch (_) { /* page already navigated */ }
          return;
        }
      } catch (_) { /* try another client, then open the destination explicitly */ }
    }
    const opened = await self.clients.openWindow(destination);
    if (opened) {
      // Some engines resume the start page instead of the requested deep link.
      if (opened.url !== destination) {
        try { await opened.navigate(destination); } catch (_) { /* native open still attempted */ }
      }
      try { await opened.focus(); } catch (_) { /* window may already be focused */ }
    }
  })());
});
