package cc.pastore.camperok.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cc.pastore.camperok.core.GpsWatchConfig
import cc.pastore.camperok.data.GpsWatchProtection
import kotlinx.coroutines.launch

/** Mostra stato e soglie configurabili della sorveglianza GPS. */
@Composable
fun GpsWatchSettings(settings: GpsWatchProtection?, armed: Boolean, modifier: Modifier, save: suspend (GpsWatchConfig) -> Unit) {
    if (settings == null) { Text("Caricamento…", modifier); return }
    var draft by remember(settings.config()) { mutableStateOf(settings.config()) }
    var busy by remember { mutableStateOf(false) }; var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    Column(modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Avvisi GPS · solo ATTIVO", style = MaterialTheme.typography.titleMedium)
        Text("Soglie di incertezza della posizione, non distanze percorse. Il filtro dell’allarme spostamento resta separato.")
        GpsWatchValue("Degrado moderato oltre", draft.moderateAccuracyM, "m", 5, 10,
            minOf(500, draft.severeAccuracyM - 5), !armed && !busy) {
            draft=draft.copy(moderateAccuracyM=it); message=null
        }
        GpsWatchValue("Degrado grave oltre", draft.severeAccuracyM, "m", 5,
            draft.moderateAccuracyM + 5, 1000, !armed && !busy) {
            draft=draft.copy(severeAccuracyM=it); message=null
        }
        listOf("GPS assente" to draft.absentSeconds, "Degrado moderato" to draft.degradedSeconds,
            "Acquisizione iniziale" to draft.acquisitionSeconds, "Ricezione stabile per rientro" to draft.recoverySeconds,
            "Degrado grave" to draft.severeSeconds).forEachIndexed { index, (label, value) ->
            GpsWatchValue(label, value, "s", 15, if(index==3)15 else 30, if(index==3)300 else 900, !armed&&!busy) {
                draft = when(index) {
                    0 -> draft.copy(absentSeconds=it); 1 -> draft.copy(degradedSeconds=it)
                    2 -> draft.copy(acquisitionSeconds=it); 3 -> draft.copy(recoverySeconds=it)
                    else -> draft.copy(severeSeconds=it)
                }; message=null
            }
        }
        GpsWatchValue("Intervallo minimo avvisi moderati", draft.moderateCooldownSeconds/60, "min", 15,
            0, 1440, !armed&&!busy) { draft=draft.copy(moderateCooldownSeconds=it*60); message=null }
        val toggleRecovery = audibleClick { draft=draft.copy(notifyRecovery=!draft.notifyRecovery); message=null }
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Checkbox(checked=draft.notifyRecovery, enabled=!armed&&!busy,
                onCheckedChange={ toggleRecovery() })
            Text("Notifica il rientro dei problemi gravi. I rientri moderati restano solo nello storico.",Modifier.weight(1f))
        }
        Text("Il peggioramento a grave viene notificato anche durante l’intervallo minimo. Nessun suono o promemoria periodico.")
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Button(onClick=audibleClick { busy=true;scope.launch {
                try {save(draft);message="Impostazioni salvate"}catch(e:Exception){message=e.message}finally{busy=false}
            } },enabled=!armed&&!busy&&draft!=settings.config()){Text("Salva")}
            OutlinedButton(onClick=audibleClick { draft=GpsWatchConfig(); message="Valori consigliati caricati: premi Salva" },
                enabled=!armed&&!busy){Text("Valori consigliati")}
        }
        message?.let {Text(it)}
        Text("Modificabili solo NON ATTIVO. Gli aggiornamenti conservano i tempi già impostati. Le notifiche richiedono Internet; il disarmo chiude l’episodio senza rientro.")
    }
}

/** Rende modificabile una soglia GPS con i passi e i limiti previsti dalla configurazione. */
@Composable
private fun GpsWatchValue(label:String, value:Int, unit:String, step:Int, minimum:Int, maximum:Int,
    enabled:Boolean, change:(Int)->Unit) {
    Row(horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        Text("$label: $value $unit", modifier=Modifier.weight(1f))
        OutlinedButton(onClick=audibleClick { change((value-step).coerceAtLeast(minimum)) },enabled=enabled&&value>minimum){Text("−")}
        OutlinedButton(onClick=audibleClick { change((value+step).coerceAtMost(maximum)) },enabled=enabled&&value<maximum){Text("+")}
    }
}
