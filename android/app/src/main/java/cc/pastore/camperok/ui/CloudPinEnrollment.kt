package cc.pastore.camperok.ui

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cc.pastore.camperok.CamperApplication
import cc.pastore.camperok.data.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID

/** Guida dalla verifica del codice cloud alla scelta o all’associazione del PIN locale. */
@Composable
fun CloudPinEnrollment(repository: CamperRepository, session: ConfigSession?, managed: Boolean,
    onCancel: () -> Unit, onDone: () -> Unit) {
    val sync = (LocalContext.current.applicationContext as CamperApplication).accessSync
    val scope = rememberCoroutineScope()
    val codeDeadline = remember { SystemClock.elapsedRealtime() + 90_000 }
    val requestId = remember { UUID.randomUUID().toString() }
    var active by remember { mutableStateOf(true) }
    var permit by remember { mutableStateOf<EnrollmentPermit?>(null) }
    var creating by remember { mutableStateOf(false) }
    var first by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val cancel = { active = false; first = null; onCancel() }
    DisposableEffect(Unit) { onDispose { active = false; first = null } }
    LaunchedEffect(permit) {
        val p = permit ?: return@LaunchedEffect
        delay((p.deadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(0))
        cancel()
    }
    val current = permit
    if (current == null) PinPad("Codice cloud · 8 cifre", codeDeadline, cancel, length = 8) { code ->
        val result = sync.activate(code, requestId)
        if (!active || SystemClock.elapsedRealtime() >= codeDeadline) {
            repository.cancelAccess(); "Inserimento annullato o scaduto"
        } else { permit = result; null }
    }
    else if (creating) PinPad(if (first == null) "Nuovo PIN · ${current.label}" else "Ripeti il PIN", current.deadlineMs, cancel) { digits ->
        when {
            first == null -> { first = digits; "Inserisci nuovamente le 6 cifre" }
            first != digits -> { first = null; "I PIN non corrispondono. Ricomincia." }
            else -> {
                repository.enrollCloud(digits.toCharArray(), current) { active && SystemClock.elapsedRealtime() < current.deadlineMs }
                first = null; active = false; onDone(); null
            }
        }
    }
    else PanelAlertDialog(onDismissRequest = cancel, title = { Text("PIN di ${current.label}") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Scegli come associare il PIN a questo utente.")
            if (!managed && session != null) Button(onClick = audibleClick({
                busy = true
                scope.launch {
                    try { repository.bindCurrentPin(current, session); active = false; onDone() }
                    catch (e: Exception) { error = e.message }
                    finally { busy = false }
                }
            }), enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Mantieni il PIN attuale") }
            Button(onClick = audibleClick({ creating = true }), enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Crea un nuovo PIN") }
            error?.let { Text(it) }
        } }, confirmButton = { TextButton(onClick = audibleClick(cancel)) { Text("Annulla") } })
}
