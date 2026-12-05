/* Shared page behaviour without inline handlers (keeps a future CSP simple). */
(() => {
  'use strict';
  // Destructive forms declare their own question: <form data-confirm="...">.
  /** Intercetta l’invio del modulo e avvia l’aggiornamento previsto dalla pagina. */
  document.addEventListener('submit', event => {
    const form = event.target.closest('form[data-confirm]');
    if (form && !window.confirm(form.dataset.confirm)) event.preventDefault();
  });
  // The mobile «Altro» sheet closes on outside tap or Escape, like a native menu.
  const more = document.querySelector('.tab-more');
  if (more) {
    /** Gestisce il clic su `document` nel controllo e aggiorna la vista interessata. */
    document.addEventListener('click', event => { if (more.open && !more.contains(event.target)) more.open = false; });
    /** Rende l’interazione disponibile anche dalla tastiera e applica il comando corrispondente al tasto. */
    document.addEventListener('keydown', event => {
      if (event.key === 'Escape' && more.open) { more.open = false; more.querySelector('summary').focus(); }
    });
  }
})();
