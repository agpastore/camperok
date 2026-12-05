package cc.pastore.camperok.core

/** Seleziona se sorvegliare tensione, percentuale di carica o disattivare l’allarme servizi. */
enum class BatteryAlarmMode { /* Disattiva la funzione associata a questa modalità. */ OFF, /* Usa la tensione in volt come misura per l’allarme. */ VOLTAGE, /* Usa la percentuale di carica per l’allarme. */ CHARGE }

/** Definisce soglie e modalità dell’allarme della batteria servizi. */
data class BatteryAlarmConfig(
    val mode: BatteryAlarmMode = BatteryAlarmMode.OFF,
    val voltageMv: Int = 12_000,
    val chargePercent: Int = 20,
) {
    /** Rifiuta subito una configurazione che viola i vincoli del modello. */
    init {
        require(voltageMv in 1_000..60_000) { "Soglia tensione fuori intervallo" }
        require(chargePercent in 1..95) { "Soglia carica fuori intervallo" }
    }
}

/** Raccoglie le misure e il tempo di acquisizione usati per la valutazione della batteria servizi.
 * Service battery only. Adapters must use the current boot's monotonic acquisition time. */
data class ServiceBatteryReading(val elapsedMs: Long, val voltageV: Double? = null, val chargePercent: Double? = null)

/** Indica se il campione apre un allarme, lo chiude o mantiene lo stato precedente. */
enum class BatteryAlarmChange { /* Mantiene lo stato dell’episodio quando la lettura non supera una delle soglie applicabili. */ UNCHANGED, /* Segnala il primo campione sotto soglia che apre l’episodio batteria bassa. */ STARTED, /* Segnala il recupero oltre il margine di isteresi e riabilita un prossimo episodio. */ CLEARED }

/** Applica soglia e isteresi soltanto a letture recenti che contengono la misura richiesta. */
object BatteryAlarm {
    /** Durata usata dal componente per controlli temporali, attese o freschezza. */
    const val MAX_AGE_MS = 120_000L

    /** Confronta il campione con la soglia di apertura e con il margine di recupero del criterio attivo. */
    fun evaluate(config: BatteryAlarmConfig, latched: Boolean, reading: ServiceBatteryReading, nowMs: Long): BatteryAlarmChange {
        if (config.mode == BatteryAlarmMode.OFF) return BatteryAlarmChange.UNCHANGED
        if (reading.elapsedMs < 0 || reading.elapsedMs > nowMs || nowMs - reading.elapsedMs > MAX_AGE_MS)
            return BatteryAlarmChange.UNCHANGED
        val value: Double
        val threshold: Double
        val recovery: Double
        when (config.mode) {
            BatteryAlarmMode.OFF -> return BatteryAlarmChange.UNCHANGED
            BatteryAlarmMode.VOLTAGE -> {
                value = reading.voltageV ?: return BatteryAlarmChange.UNCHANGED
                if (!value.isFinite() || value <= 0 || value > 100) return BatteryAlarmChange.UNCHANGED
                threshold = config.voltageMv / 1000.0
                recovery = threshold + .3
            }
            BatteryAlarmMode.CHARGE -> {
                value = reading.chargePercent ?: return BatteryAlarmChange.UNCHANGED
                if (!value.isFinite() || value !in 0.0..100.0) return BatteryAlarmChange.UNCHANGED
                threshold = config.chargePercent.toDouble()
                recovery = threshold + 5
            }
        }
        return when {
            !latched && value <= threshold -> BatteryAlarmChange.STARTED
            latched && value >= recovery -> BatteryAlarmChange.CLEARED
            else -> BatteryAlarmChange.UNCHANGED
        }
    }
}
