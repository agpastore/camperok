package cc.pastore.camperok.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cc.pastore.camperok.data.MovementProtection
import kotlinx.coroutines.launch

/** Mostra il raggio, lo stato di acquisizione del riferimento e il controllo per salvarne uno nuovo. */
@Composable
fun MovementSettings(settings: MovementProtection?, armed: Boolean, modifier: Modifier, save: suspend (Int) -> Unit) {
    var radius by remember(settings?.radiusM) { mutableIntStateOf(settings?.radiusM ?: 50) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    Column(modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Allarme di spostamento", style = MaterialTheme.typography.titleMedium)
        Text("Raggio: $radius metri")
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = audibleClick({ radius -= 10 }), enabled = !armed && !busy && radius > 10) { Text("− 10 m") }
            OutlinedButton(onClick = audibleClick({ radius += 10 }), enabled = !armed && !busy && radius < 500) { Text("+ 10 m") }
            Button(onClick = audibleClick({ busy = true; scope.launch {
                try { save(radius); message = "Raggio salvato" }
                catch (e: Exception) { message = e.message }
                finally { busy = false }
            } }), enabled = settings != null && !armed && !busy && radius != settings.radiusM) { Text("Salva raggio") }
        }
        message?.let { Text(it) }
        if (armed) Text("Disattiva il sistema per cambiare il raggio.")
        Text("Dopo l’attivazione servono almeno tre posizioni precise e stabili per acquisire il riferimento. Controlla l’indicazione sulla home prima di lasciare il mezzo.")
        Text("Lo spostamento richiede tre conferme in almeno 10 secondi, oltre il raggio e il margine di incertezza GPS. Con segnale insufficiente la rilevazione può ritardare o non essere disponibile.")
        Text("L’allarme resta visibile fino al disarmo. Nessun suono; eventi inviati al cloud anche dopo il ritorno della rete. Email e Telegram secondo le preferenze cloud.")
    }
}
