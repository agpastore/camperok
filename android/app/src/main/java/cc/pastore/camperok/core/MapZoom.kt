package cc.pastore.camperok.core

/** Definisce e verifica i livelli ammessi per lo zoom iniziale della mappa.
 * Display preferences are independent of GPS sampling and event configuration versions. */
object MapZoom {
    /** Zoom iniziale usato quando l’utente non ha ancora salvato una preferenza. */
    const val DEFAULT = 5.5
    /** Limite inferiore dei livelli di zoom configurabili. */
    const val MIN = 1.0
    /** Limite superiore dei livelli di zoom configurabili. */
    const val MAX = 20.0
    /** Incremento fra due livelli di zoom previsti dalla schermata di configurazione. */
    const val STEP = 0.5

    /** Accetta solo livelli finiti e compresi nell’intervallo previsto per la mappa. */
    fun validate(value: Double) {
        require(value.isFinite() && value in MIN..MAX) { "Lo zoom deve essere compreso tra 1 e 20" }
    }
}
