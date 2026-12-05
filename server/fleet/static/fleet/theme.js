/* Applica il tema prima del primo disegno usando una preferenza locale del browser. */
(() => {
  'use strict';
  const key = 'camperok.theme';
  const media = window.matchMedia('(prefers-color-scheme: dark)');
  /** Riconosce le sole modalità di tema ammesse dall’interfaccia. */
  const valid = value => ['light', 'dark', 'system'].includes(value);
  let preference = 'system';
  try { const saved = localStorage.getItem(key); if (valid(saved)) preference = saved; } catch (_) {}
  /** Applica il tema esplicito o ereditato dal sistema e allinea i controlli presenti nella pagina. */
  function apply() {
    const theme = preference === 'system' ? (media.matches ? 'dark' : 'light') : preference;
    document.documentElement.dataset.theme = theme;
    document.documentElement.style.colorScheme = theme;
    // Il selettore compare sia nella barra desktop sia nel menu «Altro» su mobile.
    document.querySelectorAll('.theme-choice').forEach(select => { select.value = preference; });
  }
  apply();
  media.addEventListener('change', apply);
  /** Recepisce la modifica della preferenza di tema da un’altra scheda. */
  window.addEventListener('storage', event => {
    if (event.key === key || event.key === null) { preference = valid(event.newValue) ? event.newValue : 'system'; apply(); }
  });
  /** Allinea i selettori del tema quando il DOM diventa disponibile. */
  document.addEventListener('DOMContentLoaded', () => {
    apply();
    document.querySelectorAll('.theme-choice').forEach(select => /* Applica la nuova opzione selezionata nel controllo select. */ select.addEventListener('change', event => {
      preference = valid(event.target.value) ? event.target.value : 'system';
      try { localStorage.setItem(key, preference); } catch (_) {}
      apply();
    }));
    // Keep the current device tab visible on narrow screens, without moving the page.
    const tab = document.querySelector('.device-nav [aria-current="page"]');
    if (tab) tab.parentElement.scrollLeft = Math.max(0, tab.offsetLeft - tab.parentElement.offsetLeft - 12);
  });
})();
