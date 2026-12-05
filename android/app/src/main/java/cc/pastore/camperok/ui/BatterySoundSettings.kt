package cc.pastore.camperok.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.pastore.camperok.core.*
import cc.pastore.camperok.data.BatteryAlarmSettings
import kotlinx.coroutines.launch
import java.util.Locale

/** Presenta modalità della soglia batteria servizi e pulsanti per provare gli effetti sonori. */
@Composable
internal fun BatterySoundSettings(settings: BatteryAlarmSettings?, modifier: Modifier,
    save: suspend (BatteryAlarmConfig) -> Unit, preview: (FeedbackSound) -> Unit) {
    if (settings == null) { Text("Caricamento impostazioni…", modifier); return }
    val saved = settings.config()
    var draft by remember(saved) { mutableStateOf(saved) }
    var saving by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Batteria servizi bassa", fontSize = 16.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(BatteryAlarmMode.OFF to "Spento", BatteryAlarmMode.VOLTAGE to "Tensione", BatteryAlarmMode.CHARGE to "Carica").forEach { (mode, label) ->
                    FilterChip(selected = draft.mode == mode, onClick = audibleClick { draft = draft.copy(mode = mode); message = null },
                        enabled = !saving, label = { Text(label) })
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (draft.mode != BatteryAlarmMode.OFF) {
                    val volts = draft.mode == BatteryAlarmMode.VOLTAGE
                    val value = if (volts) draft.voltageMv else draft.chargePercent
                    val range = if (volts) 1_000..60_000 else 1..95
                    val step = if (volts) 100 else 1
                    OutlinedIconButton(onClick = audibleClick {
                        draft = if (volts) draft.copy(voltageMv = (value - step).coerceAtLeast(range.first))
                        else draft.copy(chargePercent = value - step)
                        message = null
                    }, enabled = !saving && value > range.first,
                        modifier = Modifier.size(48.dp).semantics { contentDescription = "Riduci soglia batteria" }) { Text("−", fontSize = 20.sp) }
                    Text(if (volts) String.format(Locale.ITALY, "≤ %.1f V", value / 1000.0) else "≤ $value %", fontSize = 16.sp)
                    OutlinedIconButton(onClick = audibleClick {
                        draft = if (volts) draft.copy(voltageMv = (value + step).coerceAtMost(range.last))
                        else draft.copy(chargePercent = value + step)
                        message = null
                    }, enabled = !saving && value < range.last,
                        modifier = Modifier.size(48.dp).semantics { contentDescription = "Aumenta soglia batteria" }) { Text("+", fontSize = 20.sp) }
                }
                Spacer(Modifier.weight(1f))
                Button(onClick = audibleClick {
                    saving = true
                    scope.launch {
                        try { save(draft); message = "Soglia salvata" }
                        catch (error: Exception) { message = error.message ?: "Salvataggio non riuscito" }
                        finally { saving = false }
                    }
                }, enabled = !saving && draft != saved, contentPadding = PaddingValues(horizontal = 12.dp)) { Text("Salva soglia", fontSize = 12.sp) }
            }
            message?.let { Text(it, fontSize = 12.sp) }
            Text("Un avviso per episodio, anche con sistema NON ATTIVO. Nuovo avviso dopo il recupero di 0,3 V o 5 punti percentuali.", fontSize = 12.sp)
            Text("Soglia separata da quella del telefono, applicata alle letture del BMS. Suono e avviso locale; storico, email e Telegram tramite cloud se abilitati. Senza rete gli eventi restano in coda.", fontSize = 12.sp)
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Prova suoni", fontSize = 16.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(FeedbackSound.ARMED to "Attivazione", FeedbackSound.DISARMED to "Disattivazione").forEach { (sound, title) ->
                    OutlinedButton(onClick = audibleClick { preview(sound) }, modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp)) { Text(title, fontSize = 12.sp) }
                }
            }
            OutlinedButton(onClick = audibleClick { preview(FeedbackSound.LOW_BATTERY) }, modifier = Modifier.fillMaxWidth()) { Text("Batteria bassa") }
            Text("La prova riproduce solo il suono.", fontSize = 12.sp)
            Text("Click e stato: volume sistema. Batteria bassa: volume sveglia.", fontSize = 12.sp)
        }
    }
}
