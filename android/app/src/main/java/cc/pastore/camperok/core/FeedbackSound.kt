package cc.pastore.camperok.core

/** Identifica i brevi suoni associati agli eventi locali dell’applicazione. */
enum class FeedbackSound { /* Suono breve di conferma della pressione su un controllo. */ CLICK, /* Segnale del passaggio a protezione attiva. */ ARMED, /* Segnale del passaggio a protezione disattivata. */ DISARMED, /* Suono locale dell’allarme batteria servizi quando scatta una nuova condizione di soglia. */ LOW_BATTERY }
