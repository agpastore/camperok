package cc.pastore.camperok.ui

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.pastore.camperok.BuildConfig
import cc.pastore.camperok.R
import cc.pastore.camperok.CamperApplication
import cc.pastore.camperok.core.*
import cc.pastore.camperok.data.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

private val Navy = Color(0xFF0C1720)
private val Panel = Color(0xFF172732)
private val Mint = Color(0xFF58D3A3)
private val Amber = Color(0xFFFFCA70)
private val ArmedRed = Color(0xFFE01B24)
private val Muted = Color(0xFFAABBC7)

/** Mostra mappa, protezione, connettività, energia e navigazione verso le azioni locali protette dal PIN. */
@Composable
fun Dashboard(repository: CamperRepository, requestTracking: () -> Unit, panelStatus: PanelSystemStatus,
    backgroundPermission: () -> Unit, chooseHome: () -> Unit, homeSettings: () -> Unit, appSettings: () -> Unit,
    openBatterySettings: () -> Unit, onHomeVisibilityChanged: (Boolean) -> Unit, homeGeneration: Int, restNow: () -> Unit, requestBluetooth: () -> Unit = {}) {
    val sounds = (LocalContext.current.applicationContext as CamperApplication).sounds
    val installStatus by (LocalContext.current.applicationContext as CamperApplication).installer.status.collectAsStateWithLifecycle()
    val updateStatus by (LocalContext.current.applicationContext as CamperApplication).updates.status.collectAsStateWithLifecycle()
    val bms by repository.bmsReading.collectAsStateWithLifecycle()
    val bmsStatus by repository.bmsStatus.collectAsStateWithLifecycle()
    val charger by repository.chargerReading.collectAsStateWithLifecycle()
    val chargerStatus by repository.chargerStatus.collectAsStateWithLifecycle()
    val orion by repository.orionReading.collectAsStateWithLifecycle()
    val orionStatus by repository.orionStatus.collectAsStateWithLifecycle()
    val solar by repository.solarReading.collectAsStateWithLifecycle()
    val solarStatus by repository.solarStatus.collectAsStateWithLifecycle()
    val state by repository.state.collectAsStateWithLifecycle()
    val position by repository.position.collectAsStateWithLifecycle()
    val users by repository.credentialCount.collectAsStateWithLifecycle()
    val tracking by repository.trackingStatus.collectAsStateWithLifecycle()
    val active by repository.trackingActive.collectAsStateWithLifecycle()
    val gpsDiagnostics by repository.gpsDiagnostics.collectAsStateWithLifecycle()
    val storageError by repository.storageError.collectAsStateWithLifecycle()
    val cloud by repository.cloudStatus.collectAsStateWithLifecycle()
    val quarantined by repository.quarantineCount.collectAsStateWithLifecycle()
    val movement by repository.movementProtection.collectAsStateWithLifecycle()
    val batterySettings by repository.batteryAlarmSettings.collectAsStateWithLifecycle()
    val gpsWatch by repository.gpsWatch.collectAsStateWithLifecycle()
    val phonePower by repository.phonePower.collectAsStateWithLifecycle()
    val phonePowerSample by repository.phonePowerSample.collectAsStateWithLifecycle()
    val accessPolicy by repository.accessPolicy.collectAsStateWithLifecycle()
    val accessStatus by repository.accessStatus.collectAsStateWithLifecycle()
    val accessGrants by repository.accessGrants.collectAsStateWithLifecycle()
    val accessGeneration by repository.accessGeneration.collectAsStateWithLifecycle()
    val panelSettings by repository.panel.settings.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val owner = LocalLifecycleOwner.current
    var request by remember { mutableStateOf<PinRequest?>(null) }
    var cloudSetup by remember { mutableStateOf(false) }
    var session by remember { mutableStateOf<ConfigSession?>(null) }
    var enrolling by remember { mutableStateOf(false) }
    var pairing by remember { mutableStateOf(false) }
    var enrollmentId by remember { mutableLongStateOf(0L) }
    var notice by remember { mutableStateOf<String?>(null) }
    var statusDetail by remember { mutableStateOf<String?>(null) }
    var licenseOpen by remember { mutableStateOf(false) }
    var clock by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }

    /** Chiude il percorso di accesso corrente e invalida le richieste PIN ancora aperte. */
    fun cancel() {
        repository.cancelAccess()
        request = null
        session = null
        cloudSetup = false
        enrolling = false
        pairing = false
        statusDetail = null
        licenseOpen = false
        enrollmentId++
    }

    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) cancel() }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer); repository.cancelAccess() }
    }
    LaunchedEffect(Unit) { while (true) { clock = SystemClock.elapsedRealtime(); delay(500) } }
    val homeVisible = state != null && !cloudSetup && request == null && session == null &&
        !enrolling && !pairing && statusDetail == null && !licenseOpen
    LaunchedEffect(homeVisible) { onHomeVisibilityChanged(homeVisible) }
    DisposableEffect(Unit) { onDispose { onHomeVisibilityChanged(false) } }
    LaunchedEffect(homeGeneration) { if (homeGeneration > 0) cancel() }
    LaunchedEffect(accessGeneration) {
        if (accessGeneration > 0 && !pairing) { cancel(); notice = "Accessi aggiornati" }
    }
    LaunchedEffect(clock, state?.version) {
        request?.let {
            if (clock >= it.deadlineMs || (it.action != Action.SETTINGS && it.expectedVersion != state?.version)) {
                cancel(); notice = "Richiesta annullata: tempo scaduto o stato cambiato"
            }
        }
        session?.let { if (clock >= it.deadlineMs) { cancel(); notice = "Sessione configurazione terminata" } }
    }
    BackHandler(cloudSetup || request != null || session != null || enrolling || pairing) { cancel() }
    BackHandler(homeVisible && panelSettings.enabled) { /* Home remains the dedicated dashboard. */ }

    MaterialTheme(colorScheme = darkColorScheme(primary = Mint, onPrimary = Navy, background = Navy, surface = Panel),
        typography = Typography(bodyLarge = TextStyle(fontSize = 14.sp, lineHeight = 18.sp))) {
        Surface(Modifier.fillMaxSize(), color = Navy) {
            if (state == null) {
                Box(Modifier.safeDrawingPadding().padding(16.dp)) { Text(storageError ?: "Apertura archivio…") }
            } else Row(
                Modifier.fillMaxSize().safeDrawingPadding().padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                val current = state!!
                Card(Modifier.weight(1.1f).fillMaxHeight()) {
                    CamperMap(position, current.initialMapZoom, Modifier.fillMaxSize())
                }
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val statusBackground = if (current.armed) ArmedRed else Amber.copy(alpha = .16f)
                        val statusForeground = if (current.armed) Color.White else Amber
                        Card(
                            onClick = audibleClick({ notice = null; request = repository.openPin(if (current.armed) Action.DISARM else Action.ARM) }),
                            enabled = users > 0,
                            modifier = Modifier.fillMaxWidth().semantics {
                                contentDescription = if (current.armed) "Disattiva il sistema" else "Attiva il sistema"
                            },
                            colors = CardDefaults.cardColors(containerColor = statusBackground,
                                disabledContainerColor = statusBackground)
                        ) {
                            Row(Modifier.fillMaxWidth().heightIn(min = 84.dp).padding(12.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                                verticalAlignment = Alignment.CenterVertically) {
                                Icon(painterResource(if (current.armed) R.drawable.ic_lock_closed else R.drawable.ic_lock_open),
                                    contentDescription = null, tint = statusForeground, modifier = Modifier.size(34.dp))
                                Text(if (current.armed) "ATTIVO" else "NON ATTIVO", color = statusForeground,
                                    fontSize = 30.sp, lineHeight = 36.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val recentBms=remember(bms,clock){bms?.takeIf {isSolarSampleFresh(it.receivedNs,SystemClock.elapsedRealtimeNanos())}}
                            val battery=recentBms?.reading
                            BatteryMetric(battery, if(bms!=null) "Dati non aggiornati" else bmsStatus,
                                Modifier.weight(1f).fillMaxHeight())
                            // A BLE callback can be newer than the last 500 ms UI tick. Measure age now;
                            // the tick only invalidates this memo so silent readings still expire.
                            val recentSolar = remember(solar, clock) {
                                solar?.takeIf { isSolarSampleFresh(it.receivedNs, SystemClock.elapsedRealtimeNanos()) }
                            }
                            val reading = recentSolar?.reading
                            /** Formatta una misura energetica con unità e ripiego quando il campione è assente. */
                            fun value(number: Double?, unit: String) = number?.let { String.format(Locale.ITALY,"%.1f %s",it,unit) } ?: "— $unit"
                            Metric("SOLARE MPPT", if (reading == null) "— A   — W" else
                                "${value(reading.chargeCurrent,"A")}   ${reading.pvPower ?: "—"} W",
                                if (reading != null) "${value(reading.voltage,"V")} · ${SmartSolar.stateLabel(reading.state)}" +
                                    (reading.error?.takeIf { it != 0 }?.let { " · Errore $it" } ?: "")
                                else if (solar != null) "Dati non aggiornati" else solarStatus, Modifier.weight(1f).fillMaxHeight(), R.drawable.ic_solar_panel)
                        }
                        Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val recent = remember(charger,clock) {
                                charger?.takeIf { isSolarSampleFresh(it.receivedNs,SystemClock.elapsedRealtimeNanos()) }
                            }
                            val reading = recent?.reading
                            /** Formatta una misura energetica con unità e ripiego quando il campione è assente. */
                            fun value(number: Double?, unit: String) = number?.let { String.format(Locale.ITALY,"%.1f %s",it,unit) } ?: "— $unit"
                            val channels = reading?.outputs?.withIndex()?.filter { it.value.voltage != null || it.value.current != null }.orEmpty()
                            val primary = reading?.outputs?.get(0)
                            val detail = if (reading == null) {
                                if (charger != null) "Dati non aggiornati" else chargerStatus
                            } else buildString {
                                append(BlueSmart.stateLabel(reading.state))
                                reading.error?.takeIf { it != 0 }?.let { append(" · Errore $it") }
                                channels.filter { it.index > 0 }.forEach {
                                    append("\nU${it.index + 1}: ${value(it.value.voltage,"V")} · ${value(it.value.current,"A")}")
                                }
                            }
                            Metric("CARICABATTERIE IP22", "${value(primary?.voltage,"V")}   ${value(primary?.current,"A")}",
                                detail, Modifier.weight(1f).fillMaxHeight(), R.drawable.ic_charger)

                            val dc = remember(orion, clock) {
                                orion?.takeIf { isSolarSampleFresh(it.receivedNs, SystemClock.elapsedRealtimeNanos()) }?.reading
                            }
                            val orionDetail = if (dc == null) {
                                if (orion != null) "Dati non aggiornati" else orionStatus
                            } else buildString {
                                append("Out · ${OrionXs.stateLabel(dc.state)}")
                                dc.error?.takeIf { it != 0 }?.let { append(" · Errore $it") }
                                append("\nIn ${value(dc.inputVoltage, "V")} · ${value(dc.inputCurrent, "A")}")
                            }
                            Metric("ORION XS · DC-DC", "${value(dc?.outputVoltage, "V")}   ${value(dc?.outputCurrent, "A")}",
                                orionDetail, Modifier.weight(1f).fillMaxHeight(), R.drawable.ic_charger)
                        }
                        if (users == 0 && accessPolicy?.managed != true) Button(onClick = audibleClick({ enrolling = true; enrollmentId++ }), enabled = BuildConfig.DEBUG, modifier = Modifier.fillMaxWidth()) {
                            Text("Crea PIN locale di prova")
                        }
                        if (users == 0) Button(onClick = audibleClick({ cloudSetup = true }), modifier = Modifier.fillMaxWidth()) {
                            Text("Collega al cloud")
                        }
                        if (users == 0) Button(onClick = audibleClick({ pairing = true }), modifier = Modifier.fillMaxWidth()) {
                            Text("Recupera PIN cloud")
                        }
                        TextButton(onClick = audibleClick({ licenseOpen = true })) { Text("Licenza e sorgente") }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        val cloudHealth = when {
                            quarantined > 0 -> SignalHealth.WAITING
                            cloud == "Cloud confermato" -> SignalHealth.READY
                            cloud == "Cloud non configurato" || cloud.startsWith("Cloud scollegato") -> SignalHealth.OFF
                            else -> SignalHealth.WAITING
                        }
                        val currentPosition = position?.takeIf { it.elapsedNanos >= gpsDiagnostics.startedNs &&
                            it.stateVersion == current.version && it.configVersion == current.configVersion }
                        // Read clock so age and the icon expire even when no new fix arrives.
                        val age = remember(clock, currentPosition) { currentPosition?.let(repository::positionAgeSeconds) }
                        val interval = TrackingConfig(current.armedIntervalMs, current.disarmedIntervalMs).interval(current.armed)
                        val quality = gpsQuality(active, tracking == "GPS attivo" || tracking == "Ricerca posizione…",
                            age, currentPosition?.accuracyM, interval)
                        val gpsHealth = when (quality) {
                            GpsQuality.OFF -> SignalHealth.OFF
                            GpsQuality.RECENT -> SignalHealth.READY
                            else -> SignalHealth.WAITING
                        }
                        val cloudDescription = if (quarantined > 0) "$cloud · dati rifiutati conservati sul telefono" else cloud
                        val gpsLabel = when (quality) {
                            GpsQuality.OFF -> tracking
                            GpsQuality.SEARCHING -> "Ricerca di una nuova posizione…"
                            GpsQuality.STALE -> "GPS degradato · posizione non recente"
                            GpsQuality.IMPRECISE -> "GPS degradato · precisione bassa"
                            GpsQuality.RECENT -> "GPS · posizione recente"
                        }
                        val gpsDescription = "$gpsLabel${age?.let { " · ${it}s fa" } ?: ""}" +
                            (currentPosition?.let { " · accuratezza dichiarata ${String.format(Locale.ITALY, "%.0f", it.accuracyM)} m" } ?: "")
                        Surface(color = Panel, shape = RoundedCornerShape(12.dp)) {
                            Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                SignalIcon(R.drawable.ic_cloud, "Stato cloud", cloudDescription, cloudHealth) { statusDetail = "cloud" }
                                SignalIcon(R.drawable.ic_gps, "Stato GPS", gpsDescription, gpsHealth) { statusDetail = "gps" }
                            }
                        }
                        val protection = movement?.state()
                        val phase = if (current.armed) protection?.let { MovementAlarm.tick(it, clock,
                            active && tracking == "GPS attivo").phase } else null
                        val movementMessage = if (current.armed) when (phase) {
                            MovementPhase.ALARM -> "ALLARME · spostamento rilevato"
                            MovementPhase.READY -> "Spostamento · sorveglianza GPS disponibile"
                            MovementPhase.CONFIRMING -> "Spostamento · verifica in corso"
                            MovementPhase.DEGRADED -> "Spostamento · GPS insufficiente"
                            else -> "Spostamento · attesa riferimento GPS"
                        } else null
                        val messages = buildList {
                            if (phase == MovementPhase.ALARM) movementMessage?.let { add(it) }
                            storageError?.let { add(it) }
                            if (current.armed && gpsWatch?.state()?.episodeId != null) add(if (gpsWatch?.state()?.severity == "severe") "GPS · ricezione gravemente compromessa" else "GPS · ricezione instabile")
                            // The low-battery alert already implies the ongoing power outage.
                            // Keep one compact notice so the telemetry cards retain their space.
                            if (phonePower?.lowReported == true) add("TELEFONO · batteria bassa")
                            else if (phonePower?.lossReported == true) add("TELEFONO · alimentazione assente")
                            if(batterySettings?.latched==true) add("BATTERIA SERVIZI · soglia bassa")
                            bms?.takeIf {isSolarSampleFresh(it.receivedNs,SystemClock.elapsedRealtimeNanos()) && it.reading.protectionBits!=0}
                                ?.let {add("BMS · protezione attiva (${it.reading.protectionBits})")}
                            if (phase != MovementPhase.ALARM) movementMessage?.let { add(it) }
                            if(installStatus.phase=="confirmation") add("AGGIORNAMENTO · conferma Android richiesta · apri Configura")
                            else if(installStatus.phase=="external") add("AGGIORNAMENTO · completa nell’installatore Android")
                            else if(installStatus.phase in setOf("preparing","installing")) add("AGGIORNAMENTO · installazione in corso")
                            else if(installStatus.phase=="failed") add("AGGIORNAMENTO · non completato · apri Configura")
                            else if(updateStatus.ready) add("AGGIORNAMENTO · ${updateStatus.update?.versionName} pronto · apri Configura")
                            else if(updateStatus.update!=null) add("AGGIORNAMENTO · disponibile${if(updateStatus.busy) " · download in corso" else " · in attesa di download"}")
                            notice?.let { add(it) }
                        }.distinct()
                        HomeAlertBox(messages, phase == MovementPhase.ALARM || storageError != null || phonePower?.lossReported == true,
                            Modifier.weight(1f))
                        FilledTonalIconButton(onClick = audibleClick({ notice = null; request = repository.openPin(Action.SETTINGS) }),
                            enabled = users > 0, modifier = Modifier.size(48.dp)) {
                            BadgedBox(badge={if(updateStatus.update!=null) Badge()}) {
                                Icon(painterResource(R.drawable.ic_settings), "Configura", modifier = Modifier.size(24.dp))
                            }
                        }
                        statusDetail?.let { detail ->
                            PanelAlertDialog(onDismissRequest = { statusDetail = null },
                                title = { Text(if (detail == "cloud") "Collegamento cloud" else "Posizione GPS") },
                                text = {
                                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(if (detail == "cloud") cloudDescription else gpsDescription)
                                        if (detail == "cloud") Text(phonePowerDescription(phonePowerSample), fontSize = 14.sp)
                                        if (detail == "gps") {
                                            Text("Intervallo richiesto: ${interval / 1000} s", fontSize = 12.sp)
                                            gpsDiagnostics.lastIntervalMs?.let {
                                                Text("Ultimo intervallo ricevuto: ${String.format(Locale.ITALY, "%.2f", it / 1000)} s", fontSize = 12.sp)
                                            }
                                            Text("Ricevuti: ${gpsDiagnostics.received} · accettati: ${gpsDiagnostics.accepted} · salvati: ${gpsDiagnostics.stored}", fontSize = 12.sp)
                                            Text("Scarti: ${gpsDiagnostics.invalid} non validi, ${gpsDiagnostics.obsolete} precedenti al profilo, ${gpsDiagnostics.duplicateOrOutOfOrder} duplicati/fuori ordine", fontSize = 12.sp)
                                            Text("Il vecchio filtro avrebbe scartato: ${gpsDiagnostics.legacyWouldDrop}", fontSize = 12.sp)
                                            Text("Errori salvataggio: ${gpsDiagnostics.storageFailures} · cambi profilo durante salvataggio: ${gpsDiagnostics.supersededWrites}", fontSize = 12.sp)
                                            Text("Contatori del profilo corrente. Il verde indica una posizione recente con accuratezza dichiarata entro 20 m; non definisce il raggio antifurto.", fontSize = 12.sp)
                                        }
                                    }
                                },
                                confirmButton = { TextButton(onClick = audibleClick({ statusDetail = null })) { Text("Chiudi") } },
                                dismissButton = {
                                    if (detail == "gps" && !active) TextButton(onClick = audibleClick({ statusDetail = null; requestTracking() })) { Text("Avvia GPS") }
                                })
                        }
                    }
                }
            }
        }
        if (licenseOpen) LicenseInfo(onClose = { licenseOpen = false })
        request?.let { pending ->
            PinPad(title = when (pending.action) { Action.ARM -> "Attiva il sistema"; Action.DISARM -> "Disattiva il sistema"; Action.SETTINGS -> "Apri configurazione" },
                deadlineMs = pending.deadlineMs, onCancel = ::cancel, onSubmit = { digits ->
                    val result = repository.authorize(pending, digits.toCharArray())
                    if (request != pending) { repository.cancelAccess(); "Richiesta annullata" }
                    else if (result.message != null) result.message else {
                        request = null; session = result.session; null
                    }
                })
        }
        if (enrolling) {
            val token = enrollmentId
            var first by remember(token) { mutableStateOf<String?>(null) }
            val deadline = remember(token) { SystemClock.elapsedRealtime() + 20_000 }
            PinPad(title = if (first == null) "Crea PIN di prova · 6 cifre" else "Ripeti il PIN", deadlineMs = deadline,
                onCancel = ::cancel, onSubmit = { digits ->
                    when {
                        first == null -> { first = digits; "Inserisci nuovamente le 6 cifre" }
                        first != digits -> { first = null; "I PIN non corrispondono. Ricomincia." }
                        else -> {
                            repository.enroll(digits.toCharArray(), session) {
                                enrolling && enrollmentId == token && SystemClock.elapsedRealtime() < deadline
                            }
                            first = null; enrolling = false; notice = "PIN di prova registrato"; null
                        }
                    }
                })
        }
        if (cloudSetup) PanelDialog(onDismissRequest = ::cancel) {
            Surface(Modifier.widthIn(max = 720.dp).fillMaxWidth(.94f).fillMaxHeight(.92f), shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.padding(20.dp)) {
                    CloudSettings(repository, null, Modifier.weight(1f))
                    TextButton(onClick = audibleClick(::cancel)) { Text("Chiudi") }
                }
            }
        }
        if (pairing) CloudPinEnrollment(repository, session, accessPolicy?.managed == true,
            onCancel = ::cancel, onDone = { cancel(); notice = "PIN associato all’utente cloud" })
        if (!enrolling && !pairing) session?.let { authorized ->
            val current = state ?: return@let
            var draftZoom by remember(authorized.id, current.initialMapZoom) { mutableDoubleStateOf(current.initialMapZoom) }
            var savingZoom by remember { mutableStateOf(false) }
            var configPage by remember(authorized.id) { mutableIntStateOf(0) }
            PanelDialog(onDismissRequest = ::cancel) {
                Surface(Modifier.widthIn(max = 720.dp).fillMaxWidth(.94f).fillMaxHeight(.92f), shape = RoundedCornerShape(20.dp)) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Configurazione", fontSize = 19.sp, modifier = Modifier.weight(1f))
                            TextButton(onClick = audibleClick({ configPage = 0 }), enabled = configPage != 0) { Text("Generale") }
                            TextButton(onClick = audibleClick({ configPage = 1 }), enabled = configPage != 1) { Text("Batteria e suoni") }
                            TextButton(onClick = audibleClick({ configPage = 2 }), enabled = configPage != 2) { Text("Utenti e PIN") }
                            TextButton(onClick = audibleClick({ configPage = 3 }), enabled = configPage != 3) { Text("Pannello") }
                        }
                        if (configPage == 12) VictronSettings(repository, authorized, Modifier.weight(1f), requestBluetooth, VictronDevice.ORION_XS)
                        else if (configPage == 11) CloudSettings(repository, authorized, Modifier.weight(1f))
                        else if (configPage == 10) GpsWatchSettings(gpsWatch, current.armed, Modifier.weight(1f)) { repository.saveGpsWatchConfig(authorized, it) }
                        else if (configPage == 9) UpdateSettings(repository, authorized, Modifier.weight(1f))
                        else if (configPage == 8) PhonePowerSettings(phonePower, phonePowerSample, Modifier.weight(1f)) { repository.savePhonePowerThreshold(authorized, it) }
                        else if (configPage == 7) BmsSettings(repository, authorized, Modifier.weight(1f), requestBluetooth)
                        else if (configPage == 6) VictronSettings(repository, authorized, Modifier.weight(1f), requestBluetooth, VictronDevice.IP22)
                        else if (configPage == 5) VictronSettings(repository, authorized, Modifier.weight(1f), requestBluetooth, VictronDevice.SOLAR)
                        else if (configPage == 4) MovementSettings(movement, current.armed, Modifier.weight(1f)) {
                            repository.saveMovementRadius(authorized, it)
                        }
                        else if (configPage == 3) PanelSettingsScreen(repository, authorized, panelStatus, Modifier.weight(1f),
                            backgroundPermission, chooseHome, homeSettings, appSettings, openBatterySettings,
                            restNow = { cancel(); restNow() })
                        else if (configPage == 2) Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(accessStatus)
                            Text("I PIN restano validi offline. Le revoche si applicano alla sincronizzazione.", fontSize = 12.sp)
                            accessGrants.forEach { Text(it.label) }
                            Text("Dal web abilita un utente e genera il codice temporaneo. Poi inseriscilo qui per associare il PIN.", fontSize = 12.sp)
                            Button(onClick = audibleClick({ pairing = true })) { Text("Associa PIN cloud") }
                        }
                        else if (configPage == 1) BatterySoundSettings(batterySettings, Modifier.weight(1f),
                            save = { repository.saveBatteryAlarm(authorized, it) }, preview = sounds::play)
                        else Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedButton(onClick = audibleClick({ configPage = 9 }), modifier = Modifier.fillMaxWidth()) { Text(if(updateStatus.ready) "Aggiornamento pronto · Installa" else "Aggiornamenti app") }
                                OutlinedButton(onClick = audibleClick({ configPage = 8 }), modifier = Modifier.fillMaxWidth()) { Text("Alimentazione telefono") }
                                OutlinedButton(onClick = audibleClick({ configPage = 4 }), modifier = Modifier.fillMaxWidth()) { Text("Allarme spostamento") }
                                OutlinedButton(onClick = audibleClick({ configPage = 10 }), modifier = Modifier.fillMaxWidth()) { Text("Avvisi GPS") }
                                OutlinedButton(onClick = audibleClick({ configPage = 7 }), modifier = Modifier.fillMaxWidth()) { Text("BMS batteria servizi") }
                                OutlinedButton(onClick = audibleClick({ configPage = 5 }), modifier = Modifier.fillMaxWidth()) { Text("SmartSolar Bluetooth") }
                                OutlinedButton(onClick = audibleClick({ configPage = 6 }), modifier = Modifier.fillMaxWidth()) { Text("Blue Smart IP22 Bluetooth") }
                                OutlinedButton(onClick = audibleClick({ configPage = 12 }), modifier = Modifier.fillMaxWidth()) { Text("Orion XS Bluetooth") }
                                OutlinedButton(onClick = audibleClick({ configPage = 11 }), modifier = Modifier.fillMaxWidth()) { Text("Collegamento cloud") }
                                Text("GPS armato / disarmato", fontSize = 14.sp)
                                listOf(2L to 15L, 5L to 30L, 10L to 60L).forEach { (armed, disarmed) ->
                                    OutlinedButton(onClick = audibleClick({
                                        scope.launch {
                                            runCatching { repository.saveConfig(authorized, TrackingConfig(armed * 1000, disarmed * 1000)) }
                                                .onFailure { notice = it.message; cancel() }
                                        }
                                    }), modifier = Modifier.fillMaxWidth()) {
                                        Text("${if (current.armedIntervalMs == armed * 1000) "✓ " else ""}${armed}s / ${disarmed}s")
                                    }
                                }
                            }
                            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Zoom iniziale della mappa", fontSize = 14.sp)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    OutlinedButton(onClick = audibleClick({ draftZoom = (draftZoom - MapZoom.STEP).coerceAtLeast(MapZoom.MIN) }),
                                        enabled = !savingZoom && draftZoom > MapZoom.MIN) { Text("−") }
                                    Text(String.format(Locale.ITALY, "%.1f", draftZoom), modifier = Modifier.padding(horizontal = 14.dp))
                                    OutlinedButton(onClick = audibleClick({ draftZoom = (draftZoom + MapZoom.STEP).coerceAtMost(MapZoom.MAX) }),
                                        enabled = !savingZoom && draftZoom < MapZoom.MAX) { Text("+") }
                                }
                                Button(onClick = audibleClick({
                                    savingZoom = true
                                    scope.launch {
                                        try {
                                            repository.saveInitialMapZoom(authorized, draftZoom)
                                        } catch (e: Exception) { notice = e.message; cancel() }
                                        finally { savingZoom = false }
                                    }
                                }), enabled = !savingZoom && draftZoom != current.initialMapZoom) { Text("Salva zoom iniziale") }
                                Text("Sulla mappa puoi cambiarlo con i gesti o con + e −. Il valore salvato resta quello di partenza.", fontSize = 12.sp)
                                Text("Un valore maggiore mostra più dettaglio.", fontSize = 11.sp, color = Amber)
                                Text("$users PIN locali · stesso ruolo di gestione", fontSize = 12.sp)
                                if (accessPolicy?.managed != true) OutlinedButton(onClick = audibleClick({ enrolling = true; enrollmentId++ })) { Text("Aggiungi PIN di prova") }
                            }
                        }
                        Button(onClick = audibleClick(::cancel), modifier = Modifier.fillMaxWidth()) { Text("Torna alla home") }
                    }
                }
            }
        }
    }
}

/** Stato sintetico della ricezione o connettività usato dall’icona e dalla sua descrizione. */
private enum class SignalHealth(val tint: Color, val mark: String) {
    /** Indica che il servizio ha un dato utilizzabile o una conferma corrente. */
    READY(Mint, "✓"), /* Indica che il segnale è in attesa o che il dato non è più attuale. */ WAITING(Amber, "…"), /* Disattiva la funzione associata a questa modalità. */ OFF(Muted, "×")
}

/** Mostra uno stato sintetico e rende accessibile il relativo pannello di diagnostica. */
@Composable
private fun SignalIcon(icon: Int, label: String, detail: String, health: SignalHealth, onClick: () -> Unit) {
    IconButton(onClick = audibleClick(onClick), modifier = Modifier.size(48.dp).semantics {
        contentDescription = "$label: $detail"
    }) {
        Box(Modifier.size(36.dp).clearAndSetSemantics {}) {
            Icon(painterResource(icon), contentDescription = null, tint = health.tint,
                modifier = Modifier.size(28.dp).align(Alignment.TopStart))
            Surface(Modifier.size(18.dp).align(Alignment.BottomEnd), color = Panel, shape = RoundedCornerShape(9.dp)) {
                Box(contentAlignment = Alignment.Center) {
                    Text(health.mark, color = health.tint, fontSize = 14.sp, lineHeight = 16.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

/** Mostra titolo e icona della sezione energetica nella scheda della dashboard. */
@Composable
private fun MetricHeading(title: String, icon: Int) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(painterResource(icon), contentDescription = null, tint = Mint, modifier = Modifier.size(16.dp))
        Text(title, fontSize = 10.sp, lineHeight = 12.sp, color = Color.LightGray, modifier = Modifier.weight(1f))
    }
}

/** Riepiloga tensione, corrente e carica della batteria servizi a partire dall’ultima misura BMS. */
@Composable
private fun BatteryMetric(reading: BmsReading?, unavailable: String, modifier: Modifier) {
    Surface(modifier, color = Panel, shape = RoundedCornerShape(12.dp)) {
        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            MetricHeading("BATTERIA SERVIZI", R.drawable.ic_battery)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                // Unknown is an unfilled muted outline, distinct from an actual measured 0%.
                Canvas(Modifier.size(42.dp, 24.dp).clearAndSetSemantics {}) {
                    val color = if (reading == null) Muted else Mint
                    val stroke = 1.8.dp.toPx()
                    val bodyWidth = size.width - 5.dp.toPx()
                    drawRoundRect(color, Offset(stroke / 2, stroke / 2),
                        Size(bodyWidth - stroke, size.height - stroke), CornerRadius(4.dp.toPx()), style = Stroke(stroke))
                    drawRoundRect(color, Offset(bodyWidth + 1.dp.toPx(), size.height * .3f),
                        Size(3.dp.toPx(), size.height * .4f), CornerRadius(1.dp.toPx()))
                    reading?.let {
                        val inset = 4.dp.toPx()
                        val fraction = it.chargePercent.coerceIn(0, 100) / 100f
                        if (fraction > 0) drawRoundRect(color, Offset(inset, inset),
                            Size((bodyWidth - 2 * inset) * fraction, size.height - 2 * inset), CornerRadius(2.dp.toPx()))
                    }
                }
                Text(reading?.let { "${it.chargePercent}%" } ?: "—%", fontSize = 26.sp, lineHeight = 28.sp,
                    fontWeight = FontWeight.Bold, color = if (reading == null) Muted else Mint,
                    modifier = Modifier.semantics { contentDescription = reading?.let { "Carica batteria ${it.chargePercent} percento" } ?: "Carica batteria non disponibile" })
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(reading?.let { String.format(Locale.ITALY, "%.2f\u00a0V  %+.1f\u00a0A", it.voltage, it.current) }
                    ?: "— V   — A", modifier = Modifier.weight(1f).alignByBaseline(),
                    fontSize = 13.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium)
                if (reading != null) {
                    val temperature = reading.temperatures.firstOrNull()
                    Text(temperature?.let { String.format(Locale.ITALY, "%.1f\u00a0°C", it) } ?: "— °C",
                        modifier = Modifier.alignByBaseline().semantics {
                            if (temperature == null) contentDescription = "Temperatura non disponibile"
                        },
                        fontSize = 10.sp, lineHeight = 12.sp, color = Color.LightGray)
                }
            }
            if (reading == null) {
                Text(if (unavailable.startsWith("BMS non disponibile")) "BMS non disponibile" else unavailable,
                    fontSize = 10.sp, lineHeight = 12.sp, color = Color.LightGray)
            }
        }
    }
}

/** Presenta valore principale, descrizione e icona per una misura energetica. */
@Composable
private fun Metric(title: String, value: String, detail: String, modifier: Modifier, icon: Int) {
    Surface(modifier, color = Panel, shape = RoundedCornerShape(12.dp)) {
        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            MetricHeading(title, icon)
            Text(value, fontSize = 19.sp, lineHeight = 23.sp, fontWeight = FontWeight.Medium)
            Text(detail, fontSize = 10.sp, lineHeight = 12.sp, color = Color.LightGray)
        }
    }
}

/** Raccoglie un codice numerico con lunghezza e scadenza definite e senza mostrarlo in chiaro. */
@Composable
internal fun PinPad(title: String, deadlineMs: Long, onCancel: () -> Unit, length: Int = 6, onSubmit: suspend (String) -> String?) {
    var digits by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var remaining by remember { mutableLongStateOf(20) }
    val scope = rememberCoroutineScope()
    val cancel by rememberUpdatedState(onCancel)
    LaunchedEffect(deadlineMs) {
        while (true) {
            remaining = ((deadlineMs - SystemClock.elapsedRealtime()) / 1000).coerceAtLeast(0)
            if (SystemClock.elapsedRealtime() >= deadlineMs) { digits = ""; cancel(); break }
            delay(100)
        }
    }
    PanelDialog(onDismissRequest = onCancel) {
        Surface(Modifier.width(420.dp).padding(8.dp), shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    Text("${remaining}s", fontSize = 12.sp)
                }
                Text("●".repeat(digits.length).padEnd(length, '○'), fontSize = 24.sp, modifier = Modifier.align(Alignment.CenterHorizontally))
                error?.let { Text(it, color = Amber, fontSize = 11.sp) }
                listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("", "0", "⌫")).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { key ->
                            OutlinedButton(onClick = audibleClick({
                                if (key == "⌫") digits = digits.dropLast(1)
                                else if (digits.length < length) digits += key
                            }), enabled = key.isNotEmpty() && !busy, modifier = Modifier.weight(1f).height(43.dp), contentPadding = PaddingValues(0.dp)) { Text(key, fontSize = 20.sp) }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = audibleClick({ digits = ""; onCancel() }), modifier = Modifier.weight(1f)) { Text("Annulla") }
                    Button(onClick = audibleClick({
                        val entered = digits; digits = ""; busy = true
                        scope.launch {
                            try { error = onSubmit(entered) }
                            catch (e: Exception) { error = e.message ?: "Operazione non riuscita" }
                            finally { busy = false }
                        }
                    }), enabled = digits.length == length && !busy, modifier = Modifier.weight(1f)) { Text(if (busy) "Verifica…" else "OK") }
                }
            }
        }
    }
}

/** Mostra gli avvisi correnti della home con uno stile distinto per le condizioni critiche.
 * Bottom-row notices leave the telemetry area free for additional Bluetooth devices. */
@Composable
private fun HomeAlertBox(messages: List<String>, critical: Boolean, modifier: Modifier = Modifier) {
    val foreground = when {
        messages.isEmpty() -> Muted
        critical -> Color(0xFFFF8585)
        else -> Amber
    }
    val background = when {
        messages.isEmpty() -> Panel
        critical -> Color(0xFF501B25)
        else -> Color(0xFF393021)
    }
    Surface(modifier.heightIn(min = 80.dp, max = 112.dp), shape = RoundedCornerShape(12.dp),
        color = background, border = BorderStroke(if (messages.isEmpty()) 1.dp else 2.dp,
            if (messages.isEmpty()) Muted.copy(alpha = .2f) else foreground)) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically)) {
            if (messages.isEmpty()) Text("Nessun avviso", color = foreground, fontSize = 14.sp)
            else messages.forEach { message ->
                Text(message, color = foreground, fontSize = 16.sp, lineHeight = 20.sp,
                    fontWeight = FontWeight.Bold)
            }
        }
    }
}
