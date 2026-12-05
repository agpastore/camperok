package cc.pastore.camperok.core

/** Raccoglie i contatori che separano ricezione, scarto, salvataggio e problemi del profilo GPS. */
data class GpsDiagnostics(
    val startedNs: Long = 0,
    val requestedIntervalMs: Long = 0,
    val stateVersion: Long = 0,
    val configVersion: Long = 0,
    val received: Long = 0,
    val accepted: Long = 0,
    val stored: Long = 0,
    val invalid: Long = 0,
    val obsolete: Long = 0,
    val duplicateOrOutOfOrder: Long = 0,
    val storageFailures: Long = 0,
    val supersededWrites: Long = 0,
    val legacyWouldDrop: Long = 0,
    val lastAcceptedNs: Long? = null,
    val lastAccuracyM: Float? = null,
    val lastIntervalMs: Double? = null,
    val minimumIntervalMs: Double? = null,
    val maximumIntervalMs: Double? = null,
)

/** Filtra i fix rispetto all’inizio del profilo, all’orologio monotono e alla sequenza del provider.
 * The provider owns the requested cadence, including its jitter allowance.
 * Only reject invalid, stale or duplicate fixes here. The old strict interval
 * filter is evaluated in shadow mode to diagnose its effect, never to drop data.
 * Used on the service main thread, one instance per subscription.
 */
class GpsFixGate(startedNs: Long, intervalMs: Long, stateVersion: Long, configVersion: Long) {
    /** Rifiuta subito una configurazione che viola i vincoli del modello. */
    init { require(startedNs >= 0 && intervalMs > 0) }
    /** Espone i contatori correnti di ricezione, scarto e salvataggio per il profilo GPS. */
    var diagnostics = GpsDiagnostics(startedNs, intervalMs, stateVersion, configVersion)
        private set
    private var legacyLastAcceptedNs: Long? = null

    /** Filtra un fix rispetto al profilo corrente e aggiorna i contatori con il motivo dell’eventuale scarto. */
    fun accept(elapsedNs: Long, accuracyM: Float?, coordinatesValid: Boolean, nowNs: Long): Boolean {
        diagnostics = diagnostics.copy(received = diagnostics.received + 1)
        if (!coordinatesValid || accuracyM == null || !accuracyM.isFinite() || accuracyM < 0 ||
            elapsedNs <= 0 || elapsedNs > nowNs) {
            diagnostics = diagnostics.copy(invalid = diagnostics.invalid + 1)
            return false
        }
        if (elapsedNs < diagnostics.startedNs) {
            diagnostics = diagnostics.copy(obsolete = diagnostics.obsolete + 1)
            return false
        }
        val previous = diagnostics.lastAcceptedNs
        if (previous != null && elapsedNs <= previous) {
            diagnostics = diagnostics.copy(duplicateOrOutOfOrder = diagnostics.duplicateOrOutOfOrder + 1)
            return false
        }
        val legacyPrevious = legacyLastAcceptedNs
        val legacyDrop = legacyPrevious != null && elapsedNs - legacyPrevious < diagnostics.requestedIntervalMs * 1_000_000
        if (!legacyDrop) legacyLastAcceptedNs = elapsedNs
        val intervalMs = previous?.let { (elapsedNs - it) / 1_000_000.0 }
        diagnostics = diagnostics.copy(
            accepted = diagnostics.accepted + 1,
            legacyWouldDrop = diagnostics.legacyWouldDrop + if (legacyDrop) 1 else 0,
            lastAcceptedNs = elapsedNs, lastAccuracyM = accuracyM, lastIntervalMs = intervalMs,
            minimumIntervalMs = intervalMs?.let { minOf(diagnostics.minimumIntervalMs ?: it, it) },
            maximumIntervalMs = intervalMs?.let { maxOf(diagnostics.maximumIntervalMs ?: it, it) },
        )
        return true
    }

    /** Registra la riuscita della persistenza di un fix già accettato dal filtro. */
    fun recorded(stored: Boolean) {
        diagnostics = if (stored) diagnostics.copy(stored = diagnostics.stored + 1)
        else diagnostics.copy(supersededWrites = diagnostics.supersededWrites + 1)
    }

    /** Registra separatamente il guasto di salvataggio di un fix già accettato. */
    fun storageFailed() { diagnostics = diagnostics.copy(storageFailures = diagnostics.storageFailures + 1) }
}

/** Classificazione di disponibilità e freschezza della posizione mostrata dalla diagnostica. */
enum class GpsQuality { /* Disattiva la funzione associata a questa modalità. */ OFF, /* Il GPS è attivo ma attende un primo fix utilizzabile. */ SEARCHING, /* L’ultimo fix è più vecchio della soglia di freschezza prevista. */ STALE, /* Il fix è recente ma la sua accuratezza non raggiunge la soglia della vista. */ IMPRECISE, /* Il fix è recente e ha un’accuratezza compatibile con l’indicatore GPS. */ RECENT }

/** Classifica il segnale in base alla freschezza e all’accuratezza del fix accettato.
 * Diagnostic UI criteria, not the future anti-theft radius/acceptance policy. */
fun gpsQuality(serviceActive: Boolean, providerAvailable: Boolean, ageSeconds: Long?,
    accuracyM: Float?, intervalMs: Long): GpsQuality = when {
    !serviceActive || !providerAvailable -> GpsQuality.OFF
    ageSeconds == null || accuracyM == null -> GpsQuality.SEARCHING
    ageSeconds < 0 || ageSeconds > maxOf(15L, intervalMs * 2 / 1000 + 5) -> GpsQuality.STALE
    !accuracyM.isFinite() || accuracyM < 0 || accuracyM > 20f -> GpsQuality.IMPRECISE
    else -> GpsQuality.RECENT
}
