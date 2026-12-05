package cc.pastore.camperok.core

/** Preferenze locali del pannello, del riposo nero e della ripresa dopo il riavvio. */
data class PanelSettings(val enabled: Boolean = false, val idleSeconds: Int = 60, val autoStart: Boolean = false) {
    /** Rifiuta subito una configurazione che viola i vincoli del modello. */
    init { require(idleSeconds in listOf(30, 60, 120, 300)) }
}

/** Esito del controllo di preferenze, stato di sblocco e permessi prima di avviare il servizio. */
enum class BootDecision { /* Inibisce l’avvio automatico per impostazione locale. */ DISABLED, /* Rimanda la ripresa automatica finché l’archivio dell’utente Android non è sbloccato. */ LOCKED, /* Indica che l’app deve ottenere la posizione precisa prima di avviare il tracciamento. */ NEED_LOCATION, /* Indica che i permessi correnti non consentono di partire in background dopo il boot. */ NEED_BACKGROUND_LOCATION, /* Autorizza il tentativo di avvio in background. */ START }

/** Determina se avviare il servizio al boot, rinunciare o richiedere un intervento sui permessi. */
fun bootDecision(enabled: Boolean, unlocked: Boolean, fineLocation: Boolean, backgroundLocation: Boolean): BootDecision = when {
    !enabled -> BootDecision.DISABLED
    !unlocked -> BootDecision.LOCKED
    !fineLocation -> BootDecision.NEED_LOCATION
    !backgroundLocation -> BootDecision.NEED_BACKGROUND_LOCATION
    else -> BootDecision.START
}

/** Gestisce il tempo di inattività e consuma il primo gesto di risveglio dello schermo.
 * Uses elapsed time. A wake gesture is consumed through its final UP/CANCEL. */
class PanelIdleController {
    /** Ricava il valore dai dati correnti di modalità pannello quando viene letto. */
    var sleeping = false
        private set
    private var lastInteraction = 0L
    private var consumingWake = false
    /** Azzera il tempo di riposo e annulla eventuali gesti di risveglio pendenti. */
    fun reset(now: Long) { sleeping = false; consumingWake = false; lastInteraction = now }
    /** Aggiorna il tempo dell’ultimo gesto usato per il riposo automatico. */
    fun interaction(now: Long) { lastInteraction = now }
    /** Forza il riposo nero richiesto dall’utente senza attendere la durata impostata. */
    fun sleepNow() { sleeping = true }
    /** Verifica se la dashboard è rimasta inattiva per il tempo necessario al riposo nero. */
    fun tick(eligible: Boolean, timeoutMs: Long, now: Long) {
        if (!eligible) reset(now)
        else if (!sleeping && !consumingWake && now - lastInteraction >= timeoutMs) sleeping = true
    }
    /** Distingue il gesto che risveglia lo schermo dai tocchi diretti ai controlli attivi. */
    fun touch(down: Boolean, finished: Boolean, now: Long): Boolean {
        if (!sleeping && !consumingWake) { interaction(now); return false }
        if (down) { sleeping = false; consumingWake = true; interaction(now) }
        if (finished) consumingWake = false
        return true
    }
}
