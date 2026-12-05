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
import cc.pastore.camperok.BuildConfig
import cc.pastore.camperok.CamperApplication
import cc.pastore.camperok.data.CamperRepository
import cc.pastore.camperok.data.ConfigSession
import kotlinx.coroutines.*

/** Presenta versione disponibile, opzioni di aggiornamento e recupero dei tentativi di installazione. */
@Composable
internal fun UpdateSettings(repository: CamperRepository, session: ConfigSession, modifier: Modifier,
    updateManager: cc.pastore.camperok.updates.UpdateManager? = null) {
    val updates = updateManager ?: (LocalContext.current.applicationContext as CamperApplication).updates
    val status by updates.status.collectAsStateWithLifecycle()
    val installer=updates.installer
    val installState=installer?.status?.collectAsStateWithLifecycle()?.value

    val power by repository.phonePowerSample.collectAsStateWithLifecycle()
    val state by repository.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var acting by remember { mutableStateOf(false) }
    var alert by remember { mutableStateOf<String?>(null) }
    val busy=acting || status.busy || installState?.phase in setOf("preparing","installing")
    /** Esegue l’azione scelta dalla schermata e rende visibile il relativo errore. */
    fun run(task: suspend () -> Unit) {
        if (busy) return
        acting=true
        scope.launch {
            try { repository.validatePanelAccess(session);task() }
            catch(cancelled:CancellationException){throw cancelled}
            catch(e:Exception){alert=e.message ?: "Operazione non riuscita. Riprova."}
            finally {acting=false}
        }
    }
    LaunchedEffect(Unit){updates.restore()}
    Column(modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
        Text("Aggiornamenti app · ${BuildConfig.VERSION_NAME}",style=MaterialTheme.typography.titleMedium)
        Text(status.message,fontSize=14.sp)
        installState?.let { info ->
            if(info.message.isNotEmpty()) Text(info.message,color=MaterialTheme.colorScheme.primary)
            Row(horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                Text("Installa automaticamente quando Android lo consente",Modifier.weight(1f))
                Switch(checked=info.automatic,onCheckedChange={enabled->run{installer.setAutomatic(enabled)}},
                    enabled=!busy&&!info.active&&android.os.Build.VERSION.SDK_INT>=31)
            }
            if(info.phase=="confirmation") Text("Conferma richiesta da Android: premi il pulsante sotto. Non verranno effettuati altri tentativi automatici per questa versione.")
            if(info.active) OutlinedButton(onClick=audibleClick {run{installer.cancel()}},enabled=!busy){Text("Annulla tentativo")}
        }
        if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Button(onClick=audibleClick {run{updates.checkNow()}},enabled=!busy){Text("Verifica aggiornamenti")}
        status.update?.let { candidate ->
            Text("Versione disponibile: ${candidate.versionName}",style=MaterialTheme.typography.titleSmall)
            Text(candidate.releaseNotes,fontSize=14.sp)
            Text("Download: ${candidate.sizeBytes/(1024*1024)} MB",fontSize=12.sp)
            // Keep the prerequisite beside the action, also when the user has scrolled down.
            if(power?.connected!=true) Surface(color=MaterialTheme.colorScheme.errorContainer,shape=MaterialTheme.shapes.small) {
                Text("Collega l’alimentazione per ${if(status.ready) "installare" else "scaricare"} l’aggiornamento, anche con batteria al 100%.",Modifier.padding(12.dp),color=MaterialTheme.colorScheme.onErrorContainer)
            }
            if(state?.armed!=false) Text("Disattiva il sistema prima di aggiornare.",color=MaterialTheme.colorScheme.error)
            if(!status.ready) Button(onClick=audibleClick {run{
                repository.authorizeUpdate(session)
                updates.downloadNow()
            }},enabled=!busy){Text("Scarica aggiornamento")}
            else Button(onClick=audibleClick {run{
                repository.authorizeUpdate(session)
                updates.withReady { _, apk ->
                    repository.authorizeUpdate(session)
                    if(!updates.updater.installationAllowed()) updates.updater.openInstallationPermission()
                    else if(installer!=null) installer.install(candidate,apk,updates.updater,automatic=false,
                        authorize={repository.authorizeUpdate(session)})
                    else updates.updater.openInstaller(apk)
                }
            }},enabled=!busy){Text(when(installState?.phase) {"confirmation" -> "Conferma richiesta da Android"; "failed", "cancelled", "external" -> "Apri installatore Android"; else -> "Installa aggiornamento"})}
            if(status.ready) Text("APK già conservato sul telefono. Se Android chiede di autorizzare CamperOk, concedi il permesso, poi riapri questa schermata con il PIN e premi Installa: non serve scaricarlo di nuovo.",fontSize=12.sp)
        }
        Text("Ricerca automatica all’avvio e ogni 6 ore. Download automatico via Wi-Fi o rete mobile quando alimentato e NON ATTIVO; nuovo tentativo dopo 15 minuti se la rete non risponde.",fontSize=12.sp)
        Text("L’installazione automatica richiede alimentazione, NON ATTIVO e autorizzazione della sorgente CamperOk. Android o HyperOS possono chiedere conferma: in quel caso riprendi qui con il PIN. L’opzione automatica è modificabile con il PIN; APK e dati vengono conservati.",fontSize=12.sp)
    }
    alert?.let { message ->
        PanelAlertDialog(onDismissRequest={alert=null},title={Text("Aggiornamento non avviato")},
            text={Text(message)},confirmButton={TextButton(onClick=audibleClick {alert=null}){Text("OK")}})
    }
}
