package cc.pastore.camperok.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import cc.pastore.camperok.core.*
import org.json.JSONObject

/** Conserva soglie e stato della sorveglianza GPS come record Room. */
@Entity(tableName = "gps_watch_protection")
data class GpsWatchProtection(@PrimaryKey val id: Int = 1, val absentSeconds: Int = 60,
    val degradedSeconds: Int = 300, val acquisitionSeconds: Int = 300, val recoverySeconds: Int = 300,
    val session: String = "",
    @ColumnInfo(defaultValue = "50") val moderateAccuracyM: Int = 50,
    @ColumnInfo(defaultValue = "100") val severeAccuracyM: Int = 100,
    @ColumnInfo(defaultValue = "120") val severeSeconds: Int = 120,
    @ColumnInfo(defaultValue = "3600") val moderateCooldownSeconds: Int = 3600,
    @ColumnInfo(defaultValue = "1") val notifyRecovery: Boolean = true) {
    /** Ricostruisce dai campi Room le soglie di accuratezza, assenza e recupero della sorveglianza. */
    fun config() = GpsWatchConfig(absentSeconds, degradedSeconds, acquisitionSeconds, recoverySeconds,
        moderateAccuracyM, severeAccuracyM, severeSeconds, moderateCooldownSeconds, notifyRecovery)
    /** Ricostruisce lo stato di episodio e i riferimenti temporali persistiti. */
    fun state(): GpsWatchState {
        if (session.isEmpty()) return GpsWatchState()
        val j = JSONObject(session)
        /** Rilegge un campo temporale numerico opzionale del record salvato. */
        fun long(key: String) = if (j.isNull(key)) null else j.getLong(key)
        /** Rilegge un campo testuale opzionale senza trasformare l’assenza in un’etichetta. */
        fun text(key: String) = if (j.isNull(key)) null else j.getString(key)
        return GpsWatchState(j.getInt("boot"),j.getLong("version"),j.getLong("started"),j.getBoolean("established"),
            j.getLong("last"),if(j.isNull("accuracy")) null else j.getDouble("accuracy"),long("bad"),long("stable"),text("episode"),text("reason"),long("severeSince"),text("severity"))
    }
    /** Crea il record persistente con l’esito dell’ultimo controllo di sorveglianza. */
    fun withState(s: GpsWatchState) = copy(session = JSONObject().put("boot",s.boot).put("version",s.version)
        .put("started",s.startedMs).put("established",s.established).put("last",s.lastFixMs)
        .put("accuracy",s.accuracyM ?: JSONObject.NULL).put("bad",s.badSinceMs ?: JSONObject.NULL)
        .put("stable",s.stableSinceMs ?: JSONObject.NULL).put("episode",s.episodeId ?: JSONObject.NULL)
        .put("reason",s.reason ?: JSONObject.NULL).put("severeSince",s.severeSinceMs ?: JSONObject.NULL)
        .put("severity",s.severity ?: JSONObject.NULL).toString())
}
