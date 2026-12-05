package cc.pastore.camperok.data

import android.content.Context
import cc.pastore.camperok.core.PanelSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Conserva le impostazioni del pannello e le pubblica in un flusso di aggiornamenti.
 * Credential-protected storage: no PINs or tracking data are made available before unlock. */
class PanelPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("panel", Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(read())
    val settings = mutable.asStateFlow()
    /** Ricostruisce le preferenze del pannello dai valori salvati da Android. */
    private fun read() = PanelSettings(prefs.getBoolean("enabled", false),
        prefs.getInt("idle_seconds", 60).takeIf { it in listOf(30, 60, 120, 300) } ?: 60,
        prefs.getBoolean("auto_start", false))
    /** Salva le preferenze locali e aggiorna la dashboard che le osserva. */
    internal fun save(settings: PanelSettings) {
        check(prefs.edit().putBoolean("enabled", settings.enabled).putInt("idle_seconds", settings.idleSeconds)
            .putBoolean("auto_start", settings.autoStart).commit()) { "Impossibile salvare le impostazioni pannello" }
        mutable.value = settings
    }
}
