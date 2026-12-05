package cc.pastore.camperok.data

import androidx.room.Entity
import androidx.room.PrimaryKey
import cc.pastore.camperok.core.PhonePowerAlarm
import cc.pastore.camperok.core.PhonePowerState

/** Rappresentazione Room della soglia e dello stato dell’episodio di alimentazione. */
@Entity(tableName = "phone_power_protection")
data class PhonePowerProtection(
    @PrimaryKey val id: Int = 1,
    val thresholdPercent: Int = PhonePowerAlarm.DEFAULT_THRESHOLD,
    val bootCount: Int = -1,
    val pendingSinceMs: Long? = null,
    val episodeId: String? = null,
    val armedVersion: Long? = null,
    val lossReported: Boolean = false,
    val lowReported: Boolean = false,
) {
    /** Converte il record persistito nello stato di lavoro dell’allarme alimentazione. */
    fun state() = PhonePowerState(bootCount, pendingSinceMs, episodeId, armedVersion, lossReported, lowReported)
    /** Aggiorna nel record i campi dell’ultimo episodio conservando la soglia salvata. */
    fun withState(state: PhonePowerState) = copy(bootCount = state.bootCount, pendingSinceMs = state.pendingSinceMs,
        episodeId = state.episodeId, armedVersion = state.armedVersion, lossReported = state.lossReported, lowReported = state.lowReported)
}
