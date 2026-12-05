package cc.pastore.camperok.core

/** Contiene gli intervalli richiesti al GPS mentre la protezione è attiva e disattiva. */
data class TrackingConfig(val armedIntervalMs: Long = 5_000, val disarmedIntervalMs: Long = 30_000) {
    /** Rifiuta subito una configurazione che viola i vincoli del modello. */
    init {
        require(armedIntervalMs in 1_000..3_600_000)
        require(disarmedIntervalMs in 2_000..3_600_000 && armedIntervalMs < disarmedIntervalMs)
    }
    /** Seleziona l’intervallo di acquisizione coerente con lo stato di protezione corrente. */
    fun interval(armed: Boolean) = if (armed) armedIntervalMs else disarmedIntervalMs
}

/** Abbina lo stato di armamento alla revisione che impedisce operazioni su informazioni superate. */
data class ArmedState(val armed: Boolean = false, val version: Long = 0)

/** Cambia lo stato solo se la revisione coincide e incrementa la revisione soltanto per un cambio effettivo.
 * All local and future remote commands use the same explicit, versioned operation. */
fun transition(current: ArmedState, desired: Boolean, expectedVersion: Long): ArmedState {
    require(current.version == expectedVersion) { "Lo stato è cambiato. Riprova dalla home." }
    return if (current.armed == desired) current else ArmedState(desired, Math.addExact(current.version, 1))
}

/** Identifica l’operazione protetta da una richiesta PIN locale. */
enum class Action { /* Azione locale che porta la protezione allo stato attivo. */ ARM, /* Azione locale che disattiva la protezione. */ DISARM, /* Azione che apre una sessione di configurazione. */ SETTINGS }
/** Collega la verifica PIN a un’azione, alla revisione attesa e alla scadenza monotona. */
data class PinRequest(val id: String, val action: Action, val expectedVersion: Long, val deadlineMs: Long)

/** Ammette una sola richiesta PIN alla volta e ne impedisce il riutilizzo dopo annullamento o conferma.
 * No wall clock, no saved PIN buffer. Cancellation also invalidates pending hash work. */
class PinGate(private val now: () -> Long) {
    private var active: PinRequest? = null
    /** Sostituisce la richiesta PIN in corso con quella appena aperta dall’interfaccia. */
    @Synchronized fun open(request: PinRequest) { active = request }
    /** Invalida la richiesta in corso e gli eventuali risultati di verifica ancora in elaborazione. */
    @Synchronized fun cancel() { active = null }
    /** Verifica identità, limite temporale e revisione dello stato per la richiesta corrente. */
    @Synchronized fun valid(request: PinRequest, currentVersion: Long): Boolean =
        active == request && now() < request.deadlineMs &&
            (request.action == Action.SETTINGS || request.expectedVersion == currentVersion)
    /** Convalida la richiesta e la chiude in un’unica operazione per impedirne il riuso. */
    @Synchronized fun consume(request: PinRequest, currentVersion: Long): Boolean {
        if (!valid(request, currentVersion)) return false
        active = null
        return true
    }
}

/** Calcola la durata crescente del blocco PIN superato il numero di tentativi consentiti. */
fun cooldownMs(failures: Int): Long =
    if (failures < 5) 0 else (30_000L * (1L shl (failures - 5).coerceAtMost(5))).coerceAtMost(900_000)
