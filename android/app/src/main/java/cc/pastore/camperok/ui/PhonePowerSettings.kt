package cc.pastore.camperok.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.pastore.camperok.core.PhonePowerSample
import cc.pastore.camperok.data.PhonePowerProtection
import kotlinx.coroutines.launch

/** Mostra lo stato di alimentazione e carica del telefono con un ripiego se manca il campione. */
internal fun phonePowerDescription(sample: PhonePowerSample?): String = when (sample?.connected) {
    true -> "Telefono alimentato"
    false -> "Telefono a batteria"
    null -> "Alimentazione telefono non rilevata"
} + (sample?.percent?.let { " · $it%" } ?: " · carica sconosciuta")

/** Consente di regolare la soglia di batteria del telefono e consultare lo stato di alimentazione. */
@Composable
internal fun PhonePowerSettings(settings: PhonePowerProtection?, sample: PhonePowerSample?, modifier: Modifier,
    save: suspend (Int) -> Unit) {
    if (settings == null) { Text("Caricamento…", modifier); return }
    var threshold by remember(settings.thresholdPercent) { mutableIntStateOf(settings.thresholdPercent) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    Column(modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(phonePowerDescription(sample), style = MaterialTheme.typography.titleMedium)
        Text("Con sistema ATTIVO: allarme dopo oltre 30 secondi senza alimentazione. Il ritorno dell’alimentazione chiude l’episodio anche se il sistema è stato disattivato.", fontSize = 14.sp)
        Text("Soglia batteria del telefono", style = MaterialTheme.typography.titleSmall)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = audibleClick { threshold--; message = null }, enabled = !busy && threshold > 1) { Text("−") }
            Text("Sotto $threshold%")
            OutlinedButton(onClick = audibleClick { threshold++; message = null }, enabled = !busy && threshold < 95) { Text("+") }
            Button(onClick = audibleClick {
                busy = true
                scope.launch {
                    try { save(threshold); message = "Soglia salvata" }
                    catch (e: Exception) { message = e.message ?: "Salvataggio non riuscito" }
                    finally { busy = false }
                }
            }, enabled = !busy && threshold != settings.thresholdPercent) { Text("Salva") }
        }
        message?.let { Text(it) }
        Text("Un solo allarme di batteria bassa per interruzione, dopo l’allarme alimentazione e mentre il sistema è ATTIVO. Nessun evento di rientro per la sola carica. La disattivazione impedisce nuovi allarmi.", fontSize = 12.sp)
        Text("Sono valori del telefono, distinti dalla batteria servizi. Senza Internet gli eventi restano in coda; email e Telegram partono quando il cloud li riceve e se le notifiche sono abilitate.", fontSize = 12.sp)
    }
}
