package cc.pastore.camperok.data

import androidx.room.Entity
import androidx.room.PrimaryKey
import cc.pastore.camperok.core.*
import org.json.JSONObject

/** Persistenza Room di configurazione, riferimento e stato del rilevatore di spostamento. */
@Entity(tableName = "movement_protection")
data class MovementProtection(@PrimaryKey val id: Int = 1, val radiusM: Int = 50, val session: String = "") {
    /** Ricostruisce il raggio configurato dal record Room del dispositivo. */
    fun config() = MovementConfig(radiusM)
    /** Rilegge la fase e i campioni persistiti per riprendere la rilevazione di spostamento. */
    fun state(): MovementState {
        if (session.isEmpty()) return MovementState()
        val j = JSONObject(session)
        /** Converte tra i campi salvati e il campione usato dal rilevatore di spostamento. */
        fun fix(key: String): MovementFix? = j.optJSONObject(key)?.let {
            MovementFix(it.getDouble("lat"), it.getDouble("lon"), it.getDouble("accuracy"), it.getLong("elapsed"))
        }
        return MovementState(j.getLong("version"), j.getString("episode"), j.getString("boot"),
            j.getLong("started"), MovementPhase.valueOf(j.getString("phase")), fix("reference"), fix("candidate"),
            j.getInt("count"), j.getLong("first"), j.getLong("last"), j.getLong("good"),
            j.getDouble("distance"), j.getDouble("accuracy"))
    }
    /** Copia lo stato del rilevatore nei campi persistenti mantenendo la configurazione impostata. */
    fun withState(s: MovementState): MovementProtection {
        /** Converte tra i campi salvati e il campione usato dal rilevatore di spostamento. */
        fun fix(f: MovementFix?) = f?.let { JSONObject().put("lat", it.latitude).put("lon", it.longitude)
            .put("accuracy", it.accuracyM).put("elapsed", it.elapsedMs) } ?: JSONObject.NULL
        return copy(session = JSONObject().put("version", s.stateVersion).put("episode", s.episodeId).put("boot", s.bootId)
            .put("started", s.startedMs).put("phase", s.phase.name).put("reference", fix(s.reference)).put("candidate", fix(s.candidate))
            .put("count", s.count).put("first", s.firstMs).put("last", s.lastMs).put("good", s.lastGoodMs)
            .put("distance", s.distanceM).put("accuracy", s.accuracyM).toString())
    }
}
