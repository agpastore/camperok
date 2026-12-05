package cc.pastore.camperok.core

import kotlin.math.*

/** Definisce il raggio di protezione e il livello di accuratezza richiesto per usarlo.
 * Conservative prototype thresholds; accuracy is a provider estimate, not a guaranteed bound. */
data class MovementConfig(val radiusM: Int = 50) {
    /** Rifiuta subito una configurazione che viola i vincoli del modello. */
    init { require(radiusM in 10..500) }
    /** Ricava la precisione minima richiesta al fix a partire dal raggio impostato. */
    val maxAccuracyM get() = min(20.0, radiusM / 2.0)
}

/** Rappresenta un campione di posizione con tempo monotono e incertezza della misura. */
data class MovementFix(val latitude: Double, val longitude: Double, val accuracyM: Double, val elapsedMs: Long)
/** Individua la fase del rilevatore, dall’acquisizione del riferimento all’allarme confermato. */
enum class MovementPhase { /* Disattiva la funzione associata a questa modalità. */ OFF, /* Raccoglie i fix necessari a stabilire il riferimento del camper appena armato. */ ACQUIRING, /* Il riferimento è stabile e i nuovi fix possono essere confrontati con il raggio configurato. */ READY, /* La qualità attuale richiede ulteriori fix prima di poter confermare uno spostamento. */ DEGRADED, /* La distanza oltre il raggio è in attesa di conferme consecutive e affidabili. */ CONFIRMING, /* Lo spostamento è confermato e l’episodio resta aperto fino alla chiusura prevista. */ ALARM }
/** Memorizza riferimento, conferme ed episodio per riprendere la rilevazione in modo coerente. */
data class MovementState(
    val stateVersion: Long = 0, val episodeId: String = "", val bootId: String = "",
    val startedMs: Long = 0, val phase: MovementPhase = MovementPhase.OFF,
    val reference: MovementFix? = null, val candidate: MovementFix? = null,
    val count: Int = 0, val firstMs: Long = 0, val lastMs: Long = -1,
    val lastGoodMs: Long = -1, val distanceM: Double = 0.0, val accuracyM: Double = 0.0,
)

/** Rileva lo spostamento rispetto a un riferimento stabile e conferma l’allarme soltanto con fix validi consecutivi. */
object MovementAlarm {
    /** Durata usata dal componente per controlli temporali, attese o freschezza. */
    const val MAX_AGE_MS = 15_000L
    /** Durata usata dal componente per controlli temporali, attese o freschezza. */
    const val MIN_SPAN_MS = 10_000L
    /** Avvia l’acquisizione del riferimento per il nuovo episodio di protezione. */
    fun start(version: Long, episodeId: String, bootId: String, nowMs: Long) =
        MovementState(version, episodeId, bootId, nowMs, MovementPhase.ACQUIRING)

    /** Conserva il riferimento e l’allarme già acquisiti, scartando le conferme temporali non valide dopo il riavvio.
     * Retain the original reference and latched alarm across restarts, never anchor at the new location. */
    fun reboot(state: MovementState, bootId: String, nowMs: Long): MovementState = state.copy(
        bootId = bootId, startedMs = nowMs, candidate = null, count = 0, firstMs = 0,
        lastMs = -1, lastGoodMs = -1,
        phase = if (state.phase == MovementPhase.ALARM) MovementPhase.ALARM
            else if (state.reference == null) MovementPhase.ACQUIRING else MovementPhase.DEGRADED)

    /** Avanza la fase di acquisizione in base al tempo anche senza una nuova posizione. */
    fun tick(state: MovementState, nowMs: Long, providerAvailable: Boolean): MovementState {
        if (state.phase in listOf(MovementPhase.OFF, MovementPhase.ALARM)) return state
        if (!providerAvailable || state.lastGoodMs < 0 || nowMs - state.lastGoodMs > MAX_AGE_MS)
            return state.copy(phase = if (state.reference == null) MovementPhase.ACQUIRING else MovementPhase.DEGRADED,
                candidate = null, count = 0, firstMs = 0)
        return state
    }

    /** Valuta un fix rispetto al riferimento, al raggio e all’incertezza prima di avanzare la conferma. */
    fun accept(state: MovementState, config: MovementConfig, fix: MovementFix, nowMs: Long): MovementState {
        if (state.phase in listOf(MovementPhase.OFF, MovementPhase.ALARM)) return state
        // Duplicates/out-of-order fixes cannot advance OR reset confirmations.
        if (fix.elapsedMs <= state.lastMs || fix.elapsedMs < state.startedMs) return state
        val usable = fix.latitude.isFinite() && fix.longitude.isFinite() &&
            fix.latitude in -90.0..90.0 && fix.longitude in -180.0..180.0 &&
            fix.accuracyM.isFinite() && fix.accuracyM > 0 && fix.accuracyM <= config.maxAccuracyM &&
            fix.elapsedMs <= nowMs && nowMs - fix.elapsedMs <= MAX_AGE_MS
        if (!usable) return state.copy(lastMs = if (fix.elapsedMs <= nowMs) fix.elapsedMs else state.lastMs,
            phase = if (state.reference == null) MovementPhase.ACQUIRING else MovementPhase.DEGRADED,
            candidate = null, count = 0, firstMs = 0)
        val continuous = state.lastGoodMs >= 0 && fix.elapsedMs - state.lastGoodMs <= MAX_AGE_MS
        var next = state.copy(lastMs = fix.elapsedMs, lastGoodMs = fix.elapsedMs, accuracyM = fix.accuracyM)
        val reference = state.reference
        if (reference == null) {
            val candidate = state.candidate
            if (!continuous || candidate == null || distance(candidate, fix) > min(10.0, config.radiusM / 2.0))
                return next.copy(candidate = fix, count = 1, firstMs = fix.elapsedMs, phase = MovementPhase.ACQUIRING)
            val count = state.count + 1
            return if (count >= 3 && fix.elapsedMs - state.firstMs >= MIN_SPAN_MS)
                next.copy(reference = candidate, candidate = null, count = 0, firstMs = 0, phase = MovementPhase.READY)
            else next.copy(count = count, phase = MovementPhase.ACQUIRING)
        }
        val distance = distance(reference, fix)
        next = next.copy(distanceM = distance)
        // Sum both accuracy estimates: the configured radius is not a promise of detection at that distance.
        if (distance <= config.radiusM + reference.accuracyM + fix.accuracyM)
            return next.copy(phase = MovementPhase.READY, count = 0, firstMs = 0)
        val continuing = continuous && state.phase == MovementPhase.CONFIRMING
        val count = if (continuing) state.count + 1 else 1
        val first = if (continuing) state.firstMs else fix.elapsedMs
        return next.copy(count = count, firstMs = first,
            phase = if (count >= 3 && fix.elapsedMs - first >= MIN_SPAN_MS) MovementPhase.ALARM else MovementPhase.CONFIRMING)
    }

    /** Misura la distanza geografica fra due campioni di posizione. */
    fun distance(a: MovementFix, b: MovementFix): Double {
        val dLat = Math.toRadians(b.latitude - a.latitude)
        val dLon = Math.toRadians(b.longitude - a.longitude)
        val h = sin(dLat / 2).pow(2) + cos(Math.toRadians(a.latitude)) * cos(Math.toRadians(b.latitude)) * sin(dLon / 2).pow(2)
        return 6_371_000.0 * 2 * asin(sqrt(h.coerceIn(0.0, 1.0)))
    }
}
