package cc.pastore.camperok.core

/** Comando remoto persistente con stato atteso, validità, richiesta ed esito del telefono. */
data class RemoteCommand(val id: String, val deviceId: String, val actorId: String, val revision: Long,
    val expectedVersion: Long, val issuedMs: Long, val expiresMs: Long, val armed: Boolean) {
    /** Rifiuta subito una configurazione che viola i vincoli del modello. */
    init {
        require(revision > 0 && expectedVersion >= 0)
        require(expiresMs > issuedMs && expiresMs - issuedMs <= 60_000)
    }
    /** Identifica il motivo per cui un comando non può essere applicato nello stato corrente. */
    fun rejection(current: ArmedState, lastRevision: Long, serverNowMs: Long?): String? = when {
        serverNowMs == null -> "clock_unavailable"
        serverNowMs >= expiresMs -> "expired"
        issuedMs > serverNowMs + 2_000 -> "future_command"
        revision <= lastRevision -> "stale_revision"
        expectedVersion != current.version -> "state_conflict"
        else -> null
    }
    /** Calcola il riferimento con cui confrontare i successivi invii dello stesso comando. */
    fun fingerprint() = listOf(id, deviceId, actorId, revision, expectedVersion, issuedMs, expiresMs, armed).joinToString("|")
}

/** Ricava un riferimento temporale server dalle ricevute MQTT usando l’orologio monotono del telefono.
 * Server time anchored to a fresh request/receipt round trip, then monotonic. */
class ServerClock {
    private var serverMs: Long? = null
    private var receivedMs: Long = 0
    /** Azzera il riferimento ottenuto dall’ultima sessione MQTT. */
    fun clear() { serverMs = null }
    /** Aggiorna il riferimento server solo quando latenza e riferimenti temporali della ricevuta sono plausibili. */
    fun accept(serverTimeMs: Long, sentElapsedMs: Long, receivedElapsedMs: Long): Boolean {
        if (receivedElapsedMs - sentElapsedMs !in 0..10_000) return false
        // Upper bound: conservatively expire early instead of executing a late disarm.
        serverMs = serverTimeMs + (receivedElapsedMs - sentElapsedMs)
        receivedMs = receivedElapsedMs
        return true
    }
    /** Stima l’ora server dal tempo monotono se è stata ricevuta una conferma valida. */
    fun now(elapsedMs: Long): Long? = serverMs?.takeIf { elapsedMs - receivedMs in 0..30_000 }
        ?.plus(elapsedMs - receivedMs)
}
