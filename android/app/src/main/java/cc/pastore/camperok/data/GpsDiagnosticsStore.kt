package cc.pastore.camperok.data

import android.content.Context
import android.provider.Settings
import androidx.core.content.edit
import cc.pastore.camperok.BuildConfig
import cc.pastore.camperok.core.GpsDiagnostics
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/** Conserva i contatori del servizio GPS in preferenze locali per l’ispezione diagnostica.
 * Bounded, local-only diagnostics: no coordinates, identity, credentials or PINs. */
class GpsDiagnosticsStore(context: Context) {
    private val preferences = context.getSharedPreferences("gps_diagnostics", Context.MODE_PRIVATE)
    private val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)

    /** Memorizza un riepilogo dei contatori GPS per ispezionarlo anche dopo l’arresto del servizio. */
    fun save(d: GpsDiagnostics, running: Boolean) {
        val current = JSONObject()
            .put("app_version", BuildConfig.VERSION_NAME).put("boot_count", boot)
            .put("recorded_at_utc", Instant.now().toString()).put("running", running)
            .put("started_elapsed_ns", d.startedNs).put("requested_interval_ms", d.requestedIntervalMs)
            .put("state_version", d.stateVersion).put("config_version", d.configVersion)
            .put("received", d.received).put("accepted", d.accepted).put("stored", d.stored)
            .put("invalid", d.invalid).put("obsolete", d.obsolete)
            .put("duplicate_or_out_of_order", d.duplicateOrOutOfOrder)
            .put("storage_failures", d.storageFailures).put("superseded_writes", d.supersededWrites)
            .put("legacy_would_drop", d.legacyWouldDrop)
            .put("last_accepted_elapsed_ns", d.lastAcceptedNs ?: JSONObject.NULL)
            .put("last_accuracy_m", d.lastAccuracyM ?: JSONObject.NULL)
            .put("last_interval_ms", d.lastIntervalMs ?: JSONObject.NULL)
            .put("minimum_interval_ms", d.minimumIntervalMs ?: JSONObject.NULL)
            .put("maximum_interval_ms", d.maximumIntervalMs ?: JSONObject.NULL)
        val history = runCatching { JSONArray(preferences.getString("history", "[]")) }.getOrDefault(JSONArray())
        val previous = runCatching { JSONObject(preferences.getString("current", "{}")!!) }.getOrDefault(JSONObject())
        if (previous.has("started_elapsed_ns") && (previous.optLong("boot_count") != boot.toLong() ||
            previous.optLong("started_elapsed_ns") != d.startedNs)) history.put(previous)
        val bounded = JSONArray()
        for (i in maxOf(0, history.length() - 8) until history.length()) bounded.put(history.getJSONObject(i))
        preferences.edit {
            putString("current", current.toString())
            putString("history", bounded.toString())
        }
    }
}
