package cc.pastore.camperok.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.pastore.camperok.core.BmsProtocol
import cc.pastore.camperok.data.*
import kotlinx.coroutines.launch

/** Mostra stato, permessi, protocollo e indirizzo o nome BLE del BMS selezionato. */
@Composable
fun BmsSettings(repository:CamperRepository,session:ConfigSession,modifier:Modifier,requestBluetooth:()->Unit) {
    val revision by repository.bmsConfig.revision.collectAsStateWithLifecycle()
    val configured by repository.bmsConfig.configured.collectAsStateWithLifecycle()
    val status by repository.bmsStatus.collectAsStateWithLifecycle()
    val config=remember(revision,configured){repository.bmsConfig.load()}
    var protocol by remember {mutableStateOf(config?.protocol ?: BmsProtocol.JBD)}
    var address by remember(protocol,revision) {
        mutableStateOf(runCatching { repository.bmsConfig.profile(protocol)?.identifier }.getOrNull().orEmpty())
    }
    var message by remember {mutableStateOf<String?>(null)}
    var saving by remember {mutableStateOf(false)}
    val scope=rememberCoroutineScope()
    /** Serializza l’operazione richiesta dalla schermata e mostra l’esito di salvataggio. */
    fun save(action:suspend ()->Unit){saving=true;scope.launch {
        try{action();message="Configurazione salvata"}
        catch(_:Exception){message="Verifica il nome o l’indirizzo Bluetooth e la sessione del PIN"}
        finally{saving=false}
    }}
    Column(modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Text("BMS batteria servizi",style=MaterialTheme.typography.titleMedium)
        Text(config?.let { "Profilo in uso: ${it.protocol.label}" } ?: "Scegli il profilo della batteria")
        Text(status)
        Text("Lettura ogni 10 secondi. Corrente positiva: carica; negativa: scarica. Dati non aggiornati dopo 30 secondi.")
        Button(onClick=audibleClick(requestBluetooth)){Text("Autorizza Bluetooth")}
        if(configured)Button(onClick=audibleClick({save{repository.enableBms(session,config?.enabled!=true)}}),enabled=!saving){
            Text(if(config?.enabled==true)"Metti in pausa" else "Riprendi lettura BMS")
        }
        Text("Per usare l’app del produttore, metti in pausa la lettura e riprendila dopo aver chiuso l’altra app.")
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            BmsProtocol.entries.forEach { candidate ->
                FilterChip(selected=protocol==candidate,onClick=audibleClick({protocol=candidate;message=null}),
                    label={ Text(candidate.label) },enabled=!saving)
            }
        }
        OutlinedTextField(address,{address=it},label={Text(if(protocol==BmsProtocol.LITIME) "Nome o indirizzo Bluetooth" else "Indirizzo Bluetooth del BMS")},singleLine=true)
        Button(onClick=audibleClick({save{repository.saveBms(session,address,true,protocol)}}),enabled=!saving&&address.isNotBlank()){
            Text("Salva e usa ${protocol.label}")
        }
        message?.let {Text(it)}
        Text("L’acquisizione deve essere avviata. Le soglie del suono batteria bassa sono in Batteria e suoni; nessun parametro viene scritto nella batteria.")
    }
}
