package cc.pastore.camperok.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.pastore.camperok.data.CamperRepository
import cc.pastore.camperok.data.ConfigSession
import kotlinx.coroutines.launch

/** Raccoglie permessi, ottimizzazione batteria, launcher e blocco di sistema correnti. */
data class PanelSystemStatus(val backgroundLocation: Boolean = false, val homeSelected: Boolean = false,
    val batteryExempt: Boolean = false, val deviceLock: Boolean = true)

/** Presenta le opzioni del pannello e i collegamenti alle impostazioni Android richieste. */
@Composable
fun PanelSettingsScreen(repository: CamperRepository, session: ConfigSession, status: PanelSystemStatus, modifier: Modifier,
    backgroundPermission: () -> Unit, chooseHome: () -> Unit, homeSettings: () -> Unit, appSettings: () -> Unit,
    batterySettings: () -> Unit, restNow: () -> Unit) {
    val settings by repository.panel.settings.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    /** Verifica la sessione corrente prima di aprire un’azione di configurazione del pannello. */
    fun perform(action: suspend () -> Unit) {
        busy = true
        scope.launch {
            try { repository.validatePanelAccess(session); action(); error = null }
            catch (e: Exception) { error = e.message ?: "Operazione non disponibile" }
            finally { busy = false }
        }
    }
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Schermo del camper", fontSize = 17.sp)
            Text("Nero a luminosità minima; un tocco riapre la home. Il display resta acceso.", fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(onClick = audibleClick({ perform { repository.savePanelSettings(session, settings.copy(enabled = !settings.enabled)) } }),
                    enabled = !busy, modifier = Modifier.weight(1f), contentPadding = PaddingValues(8.dp)) {
                    Text(if (settings.enabled) "Disattiva pannello" else "Attiva pannello")
                }
                OutlinedButton(onClick = audibleClick({ perform { restNow() } }), enabled = !busy && settings.enabled,
                    modifier = Modifier.weight(1f), contentPadding = PaddingValues(8.dp)) { Text("Prova riposo") }
            }
            Text("Riposo dopo ${settings.idleSeconds} s senza tocchi", fontSize = 13.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf(30, 60, 120, 300).forEach { seconds ->
                    TextButton(onClick = audibleClick({ perform { repository.savePanelSettings(session, settings.copy(idleSeconds = seconds)) } }),
                        enabled = !busy && seconds != settings.idleSeconds,
                        contentPadding = PaddingValues(horizontal = 6.dp)) { Text("${seconds}s") }
                }
            }
            Text("Resta attivo anche senza alimentazione. Il pulsante laterale continua a spegnere fisicamente lo schermo.", fontSize = 12.sp)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Avvio e sistema", fontSize = 17.sp)
            Button(onClick = audibleClick({ perform { repository.savePanelSettings(session, settings.copy(autoStart = !settings.autoStart)) } }), enabled = !busy) {
                Text(if (settings.autoStart) "Disattiva avvio automatico" else "Attiva avvio automatico")
            }
            Text("Riprende GPS e cloud dopo riavvio o aggiornamento, con lo stato precedente. Richiede posizione sempre consentita.", fontSize = 12.sp)
            Text("Posizione sempre: ${if (status.backgroundLocation) "consentita" else "da autorizzare"}", fontSize = 13.sp)
            if (!status.backgroundLocation) OutlinedButton(onClick = audibleClick({ perform { backgroundPermission() } }), enabled = !busy) { Text("Autorizza posizione sempre") }
            Text("Nelle impostazioni Android: Autorizzazioni → Posizione → Consenti sempre. L’uscita chiude questa sessione PIN.", fontSize = 12.sp)
            Text("Schermata Home: ${if (status.homeSelected) "CamperOk" else "launcher Android"}", fontSize = 13.sp)
            OutlinedButton(onClick = audibleClick({ perform { if (status.homeSelected) homeSettings() else chooseHome() } }), enabled = !busy) {
                Text(if (status.homeSelected) "Cambia schermata Home" else "Usa CamperOk come Home")
            }
            Text(if (status.deviceLock) "Dopo un riavvio completo Android richiede ancora il primo sblocco del telefono."
                else "Blocco sicuro Android non presente. Verificare il riavvio su questo telefono.", fontSize = 12.sp)
            Text("Ottimizzazione batteria Android: ${if (status.batteryExempt) "esclusa" else "attiva"}", fontSize = 12.sp)
            OutlinedButton(onClick = audibleClick({ perform { batterySettings() } }), enabled = !busy) { Text("Ottimizzazione batteria") }
            Text("Su HyperOS abilitare anche Avvio automatico per CamperOk e scegliere Nessuna restrizione nel risparmio batteria dell’app.", fontSize = 12.sp)
            OutlinedButton(onClick = audibleClick({ perform { appSettings() } }), enabled = !busy) { Text("Impostazioni app Android") }
        }
    }
}
