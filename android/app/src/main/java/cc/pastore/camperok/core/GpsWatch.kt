package cc.pastore.camperok.core

/** Definisce soglie di accuratezza e tempi che determinano la gravità e il rientro di un avviso GPS. */
data class GpsWatchConfig(val absentSeconds: Int = 60, val degradedSeconds: Int = 300,
    val acquisitionSeconds: Int = 300, val recoverySeconds: Int = 300,
    val moderateAccuracyM: Int = 50, val severeAccuracyM: Int = 100,
    val severeSeconds: Int = 120, val moderateCooldownSeconds: Int = 3600,
    val notifyRecovery: Boolean = true) {
    /** Rifiuta subito una configurazione che viola i vincoli del modello. */
    init {
        require(absentSeconds in 30..900 && degradedSeconds in 30..900 && acquisitionSeconds in 30..900)
        require(recoverySeconds in 15..300 && severeSeconds in 30..900)
        require(moderateAccuracyM in 10..500 && severeAccuracyM in 15..1000 && severeAccuracyM > moderateAccuracyM)
        require(moderateCooldownSeconds in 0..86400)
    }
}
/** Coppia di tempo monotono e accuratezza dichiarata per valutare la ricezione GPS. */
data class GpsWatchFix(val elapsedMs: Long, val accuracyM: Double)
/** Stato della sorveglianza con riferimenti di boot, ultimo fix e fase dell’episodio. */
data class GpsWatchState(val boot: Int = -1, val version: Long = 0, val startedMs: Long = 0,
    val established: Boolean = false, val lastFixMs: Long = -1, val accuracyM: Double? = null,
    val badSinceMs: Long? = null, val stableSinceMs: Long? = null,
    val episodeId: String? = null, val reason: String? = null,
    val severeSinceMs: Long? = null, val severity: String? = null)
/** Evento di apertura, escalation, recupero o chiusura della sorveglianza GPS. */
data class GpsWatchEvent(val phase: String, val reason: String, val episodeId: String, val armedVersion: Long,
    val severity: String)
/** Risultato di una valutazione GPS, con nuovo stato e lista di eventi prodotti. */
data class GpsWatchTransition(val state: GpsWatchState, val events: List<GpsWatchEvent>)

/** Rileva periodi di assenza o scarsa qualità del GPS mentre la protezione è attiva.
 * Le soglie di notifica GPS sono indipendenti dai criteri più restrittivi dell’allarme spostamento. */
object GpsWatch {
    /** Valuta fix, stabilità e tempo trascorso e calcola le transizioni dell’episodio senza effetti esterni. */
    fun step(previous: GpsWatchState, config: GpsWatchConfig, armed: Boolean, version: Long,
        boot: Int, nowMs: Long, available: Boolean, referenceReady: Boolean,
        fix: GpsWatchFix? = null, newId: () -> String): GpsWatchTransition {
        require(nowMs >= 0 && version >= 0)
        val events = mutableListOf<GpsWatchEvent>()
        var s = previous
        /** Risolve la gravità attuale preservando la compatibilità con gli episodi salvati in precedenza. */
        fun severity() = s.severity ?: if (s.reason == "absent" || s.reason == "severe") "severe" else "moderate"
        if (!armed || s.version != version) {
            s.episodeId?.let { events += GpsWatchEvent("closed", "disarmed", it, s.version, severity()) }
            s = if (armed) GpsWatchState(boot, version, nowMs) else GpsWatchState(boot = boot)
            if (!armed) return GpsWatchTransition(s, events)
        }
        // Mantiene l’episodio e riavvia i timer monotoni dopo un riavvio.
        if (s.boot != boot || nowMs < s.startedMs) s = s.copy(boot = boot, startedMs = nowMs,
            lastFixMs = -1, accuracyM = null, badSinceMs = null, stableSinceMs = null, severeSinceMs = null)
        if (fix != null && fix.elapsedMs > s.lastFixMs && fix.elapsedMs >= s.startedMs &&
            fix.elapsedMs <= nowMs && nowMs - fix.elapsedMs <= MovementAlarm.MAX_AGE_MS &&
            fix.accuracyM.isFinite() && fix.accuracyM > 0) {
            s = s.copy(lastFixMs = fix.elapsedMs, accuracyM = fix.accuracyM)
        }
        val fresh = available && s.lastFixMs >= s.startedMs && nowMs - s.lastFixMs <= MovementAlarm.MAX_AGE_MS
        val good = fresh && checkNotNull(s.accuracyM) <= config.moderateAccuracyM && referenceReady
        val severe = fresh && checkNotNull(s.accuracyM) > config.severeAccuracyM
        s = s.copy(severeSinceMs = if (severe) s.severeSinceMs ?: nowMs else null)
        if (good) {
            s = s.copy(established = true, badSinceMs = null, stableSinceMs = s.stableSinceMs ?: s.lastFixMs)
            if (s.episodeId != null && s.lastFixMs - checkNotNull(s.stableSinceMs) >= config.recoverySeconds * 1000L) {
                events += GpsWatchEvent("restored", "stable", s.episodeId, s.version, severity())
                s = s.copy(episodeId = null, reason = null, severity = null)
            }
        } else {
            s = s.copy(stableSinceMs = null, badSinceMs = s.badSinceMs ?: nowMs)
            val reason = when {
                nowMs - maxOf(s.startedMs, s.lastFixMs) >= config.absentSeconds * 1000L -> "absent"
                s.severeSinceMs != null && nowMs - s.severeSinceMs >= config.severeSeconds * 1000L -> "severe"
                !s.established -> if (nowMs - s.startedMs >= config.acquisitionSeconds * 1000L) "acquisition" else null
                nowMs - checkNotNull(s.badSinceMs) >= config.degradedSeconds * 1000L -> "degraded"
                else -> null
            }
            if (reason != null) {
                val level = if (reason == "absent" || reason == "severe") "severe" else "moderate"
                if (s.episodeId == null) {
                    val id = newId(); s = s.copy(episodeId = id, reason = reason, severity = level)
                    events += GpsWatchEvent("started", reason, id, s.version, level)
                } else if (level == "severe" && severity() != "severe") {
                    events += GpsWatchEvent("escalated", reason, s.episodeId, s.version, level)
                    s = s.copy(reason = reason, severity = level)
                }
            }
        }
        return GpsWatchTransition(s, events)
    }
}
