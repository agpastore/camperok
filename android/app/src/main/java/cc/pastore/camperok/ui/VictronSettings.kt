package cc.pastore.camperok.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.pastore.camperok.data.CamperRepository
import cc.pastore.camperok.data.ConfigSession
import kotlinx.coroutines.launch

/** Identifica il profilo Victron da associare a indirizzo e chiave Instant Readout. */
internal enum class VictronDevice(val label: String) {
    /** Identifica il profilo Victron SmartSolar. */
    SOLAR("SmartSolar"), /* Identifica il profilo Victron Blue Smart IP22. */ IP22("Blue Smart IP22"), /* Identifica il profilo Victron Orion XS. */ ORION_XS("Orion XS")
}

/** Consente di impostare i dati Instant Readout e mostra lo stato del profilo Victron scelto. */
@Composable
internal fun VictronSettings(repository: CamperRepository, session: ConfigSession, modifier: Modifier,
    requestBluetooth: () -> Unit, device: VictronDevice) {
    val (store, statusFlow) = when (device) {
        VictronDevice.SOLAR -> repository.solarConfig to repository.solarStatus
        VictronDevice.IP22 -> repository.chargerConfig to repository.chargerStatus
        VictronDevice.ORION_XS -> repository.orionConfig to repository.orionStatus
    }
    val label = device.label
    val configured by store.configured.collectAsStateWithLifecycle()
    val status by statusFlow.collectAsStateWithLifecycle()
    var address by remember(device) { mutableStateOf("") }
    var key by remember(device) { mutableStateOf("") }
    var message by remember(device) { mutableStateOf<String?>(null) }
    var saving by remember(device) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Column(modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Victron $label · sola lettura", style = MaterialTheme.typography.titleMedium)
        Text(if (configured) status else "Inserisci i dati della lettura istantanea di VictronConnect.")
        Text(if (device == VictronDevice.ORION_XS) "Tensione e corrente sono misurate ai morsetti di ingresso e di uscita."
            else "La corrente è quella erogata dal dispositivo: non misura il consumo netto o la percentuale della batteria.")
        Button(onClick = audibleClick(requestBluetooth)) { Text("Autorizza Bluetooth") }
        OutlinedTextField(address, { address = it }, label = { Text("Indirizzo Bluetooth") }, singleLine = true)
        OutlinedTextField(key, { key = it }, label = { Text("Chiave lettura istantanea · 32 cifre hex") },
            singleLine = true, visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
        Button(onClick = audibleClick({
            saving = true
            scope.launch {
                try {
                    when (device) {
                        VictronDevice.SOLAR -> repository.saveSolar(session, address, key)
                        VictronDevice.IP22 -> repository.saveCharger(session, address, key)
                        VictronDevice.ORION_XS -> repository.saveOrion(session, address, key)
                    }
                    key = ""
                    address = ""
                    message = "Configurazione salvata"
                }
                catch (_: Exception) { message = "Verifica indirizzo, chiave o riapri la configurazione con il PIN" }
                finally { saving = false }
            }
        }), enabled = !saving && address.isNotBlank() && key.isNotBlank()) { Text(if (configured) "Sostituisci configurazione" else "Salva $label") }
        message?.let { Text(it) }
        Text("I dati diventano non aggiornati dopo 30 secondi senza nuove letture. Il GPS deve essere avviato per la scansione.")
    }
}
