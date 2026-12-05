package cc.pastore.camperok.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.pastore.camperok.CamperApplication
import cc.pastore.camperok.data.CamperRepository
import cc.pastore.camperok.data.ConfigSession
import kotlinx.coroutines.launch

/** Mostra origine, codice e avanzamento dell’associazione tra il telefono e il server. */
@Composable
internal fun CloudSettings(repository:CamperRepository,session:ConfigSession?,modifier:Modifier=Modifier) {
    val enrollment=(LocalContext.current.applicationContext as CamperApplication).cloudEnrollment
    val status by enrollment.status.collectAsStateWithLifecycle()
    val state by repository.state.collectAsStateWithLifecycle()
    var server by remember {mutableStateOf(enrollment.defaultServer())}
    var error by remember {mutableStateOf<String?>(null)}
    var busy by remember {mutableStateOf(false)}
    val scope=rememberCoroutineScope()
    Column(modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
        Text("Collegamento cloud",style=MaterialTheme.typography.titleMedium)
        Text(status.message)
        if(status.code.isNotBlank()) Text(status.code.chunked(4).joinToString(" "),fontSize=32.sp)
        OutlinedTextField(server,{server=it},label={Text("Server HTTPS")},singleLine=true,enabled=!status.pending && !busy,modifier=Modifier.fillMaxWidth())
        Text("Sul sito accedi come gestore e scegli «Associa o rinnova un telefono». Conferma solo il codice mostrato qui.")
        if(state?.armed!=false) Text("Il sistema deve essere NON ATTIVO.",color=MaterialTheme.colorScheme.error)
        error?.let {Text(it,color=MaterialTheme.colorScheme.error)}
        Button(onClick=audibleClick({busy=true;error=null;scope.launch {
            try {enrollment.begin(server,session)} catch(e:Exception){error=e.message ?: "Operazione non riuscita"} finally {busy=false}
        }}),enabled=!busy && !status.pending && state?.armed==false) {Text("Genera codice")}
        if(status.pending) OutlinedButton(onClick=audibleClick({busy=true;scope.launch {
            try {enrollment.discard(session)} catch(e:Exception){error=e.message} finally {busy=false}
        }}),enabled=!busy && state?.armed==false) {Text("Scarta codice")}
        Text("Le credenziali precedenti restano valide fino alla conferma del nuovo collegamento. Puoi chiudere questa schermata: la procedura prosegue automaticamente.",style=MaterialTheme.typography.bodySmall)
    }
}
