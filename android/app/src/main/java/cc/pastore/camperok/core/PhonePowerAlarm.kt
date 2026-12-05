package cc.pastore.camperok.core

/** Rappresenta alimentazione esterna e percentuale di carica quando rilevabili dal sistema.
 * The phone's own supply and battery, never the camper service battery. */
data class PhonePowerSample(val connected: Boolean?, val percent: Int?) {
    /** Rifiuta subito una configurazione che viola i vincoli del modello. */
    init { require(percent == null || percent in 0..100) }
}
/** Conserva durata del distacco, episodio aperto e avviso di batteria già generato. */
data class PhonePowerState(
    val bootCount: Int = -1,
    val pendingSinceMs: Long? = null,
    val episodeId: String? = null,
    val armedVersion: Long? = null,
    val lossReported: Boolean = false,
    val lowReported: Boolean = false,
)
/** Evento distinto di perdita alimentazione, batteria bassa o ripristino. */
enum class PhonePowerEvent { /* Apre l’episodio dopo un distacco continuo dall’alimentazione esterna. */ LOST, /* Chiude l’episodio quando torna l’alimentazione esterna. */ RESTORED, /* Segnala il calo di carica sotto soglia durante un episodio idoneo. */ BATTERY_LOW }
/** Raccoglie lo stato aggiornato e gli eventi prodotti dal controllo dell’alimentazione. */
data class PhonePowerTransition(val state: PhonePowerState, val events: List<PhonePowerEvent>,
    val episodeId: String? = state.episodeId, val armedVersion: Long? = state.armedVersion)

/** Distingue distacco, soglia di carica e ritorno dell’alimentazione senza ripetere l’allarme nello stesso episodio. */
object PhonePowerAlarm {
    /** Durata usata dal componente per controlli temporali, attese o freschezza. */
    const val DELAY_MS = 30_000L
    /** Limite di validazione del componente, condiviso dai controlli che lo applicano. */
    const val DEFAULT_THRESHOLD = 20
    /** Applica il debouncing al distacco e le condizioni di armamento e soglia al singolo episodio. */
    fun step(previous: PhonePowerState, sample: PhonePowerSample, armed: Boolean, version: Long,
             threshold: Int, bootCount: Int, nowMs: Long, newEpisodeId: () -> String): PhonePowerTransition {
        require(threshold in 1..95 && nowMs >= 0 && version >= 0)
        /** Restituisce lo stato iniziale da usare quando non c’è un distacco da proseguire. */
        fun empty() = PhonePowerState(bootCount = bootCount)
        var state = previous
        // Elapsed time cannot be compared across reboots. Reported episodes survive them.
        if (state.bootCount != bootCount) state = if (state.lossReported) state.copy(bootCount = bootCount, pendingSinceMs = null) else empty()
        if (sample.connected == true) {
            return PhonePowerTransition(empty(), if (state.lossReported) listOf(PhonePowerEvent.RESTORED) else emptyList(),
                state.episodeId, state.armedVersion)
        }
        if (sample.connected == null || !armed) {
            return PhonePowerTransition(if (state.lossReported) state else empty(), emptyList())
        }
        require(version >= 1)
        if (!state.lossReported && (state.episodeId == null || state.armedVersion != version ||
                state.pendingSinceMs == null || nowMs < state.pendingSinceMs)) {
            state = PhonePowerState(bootCount, nowMs, newEpisodeId(), version)
        }
        val events = mutableListOf<PhonePowerEvent>()
        if (!state.lossReported && nowMs - checkNotNull(state.pendingSinceMs) > DELAY_MS) {
            state = state.copy(lossReported = true)
            events += PhonePowerEvent.LOST
        }
        if (state.lossReported && !state.lowReported && sample.percent != null && sample.percent < threshold) {
            state = state.copy(lowReported = true)
            events += PhonePowerEvent.BATTERY_LOW
        }
        return PhonePowerTransition(state, events)
    }
}
