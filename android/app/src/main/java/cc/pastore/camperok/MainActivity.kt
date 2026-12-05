package cc.pastore.camperok

import android.Manifest
import android.app.KeyguardManager
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import cc.pastore.camperok.core.PanelIdleController
import cc.pastore.camperok.ui.LocalPanelEnabled
import cc.pastore.camperok.ui.applyPanelBars
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.pastore.camperok.ui.Dashboard
import cc.pastore.camperok.ui.PanelSystemStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Ospita la dashboard Compose, coordina i permessi Android e gestisce il riposo del pannello senza fermare il servizio GPS. */
class MainActivity : ComponentActivity() {
    /** Accede al repository condiviso dal processo Android. */
    private val repository get() = (application as CamperApplication).repository
    private val idle = PanelIdleController()
    private var sleeping by mutableStateOf(false)
    private var homeGeneration by mutableIntStateOf(0)
    private var systemStatus by mutableStateOf(PanelSystemStatus())
    private var homeVisible = false
    private var resumed = false
    private var renderedEnabled: Boolean? = null
    private var previousBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    private val permissionRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        startTrackingIfPermitted(); refreshSystemStatus()
    }
    private val homeRequest = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { refreshSystemStatus() }

    /** Costruisce la dashboard sopra cui compare il riposo nero e valuta l’inattività soltanto mentre l’attività è in primo piano. */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        previousBrightness = window.attributes.screenBrightness
        idle.reset(SystemClock.elapsedRealtime())
        setContent {
            val panel by repository.panel.settings.collectAsStateWithLifecycle()
            // La dashboard resta montata durante il riposo, ma i suoi controlli vengono rimossi dall’albero di accessibilità.
            CompositionLocalProvider(LocalPanelEnabled provides panel.enabled) {
            Box(Modifier.fillMaxSize()) {
                Box(if (sleeping) Modifier.clearAndSetSemantics {} else Modifier) {
                    Dashboard(repository, ::requestTracking, systemStatus, ::requestBackgroundLocation, ::requestHome,
                        { startActivity(Intent(Settings.ACTION_HOME_SETTINGS)) }, ::openAppSettings,
                        { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) },
                        onHomeVisibilityChanged = { homeVisible = it }, homeGeneration = homeGeneration,
                        restNow = { homeVisible = true; idle.sleepNow(); renderSleep() }, requestBluetooth = ::requestBluetooth)
                }
                if (sleeping) Box(Modifier.fillMaxSize().background(Color.Black)
                    .semantics { contentDescription = "Schermo in riposo · tocca per tornare alla dashboard" })
            }
        }
        }
        lifecycleScope.launch {
            // Il timer di inattività si sospende quando un’altra finestra prende il primo piano.
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    val settings = repository.panel.settings.value
                    idle.tick(settings.enabled && homeVisible && resumed, settings.idleSeconds * 1000L, SystemClock.elapsedRealtime())
                    renderSleep()
                    delay(250)
                }
            }
        }
    }

    /** Applica luminosità, blocco e barre di sistema in base allo stato del pannello. Uscendo dal riposo ripristina la luminosità precedente. */
    private fun renderSleep() {
        val enabled = resumed && repository.panel.settings.value.enabled
        val wasSleeping = sleeping
        sleeping = enabled && idle.sleeping
        if (enabled) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // La dashboard protetta dal PIN può apparire sopra la schermata di blocco mantenendo attivo il blocco del dispositivo.
        if (Build.VERSION.SDK_INT >= 27) setShowWhenLocked(repository.panel.settings.value.enabled)
        else if (repository.panel.settings.value.enabled) window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        val brightness = if (sleeping) 0f else previousBrightness
        if (window.attributes.screenBrightness != brightness) window.attributes = window.attributes.also { it.screenBrightness = brightness }
        if (enabled != renderedEnabled || wasSleeping != sleeping) {
            applyPanelBars(window, enabled)
            renderedEnabled = enabled
        }
    }

    /** Consuma l’intero gesto che risveglia lo schermo, così lo stesso tocco non aziona un controllo della dashboard. */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (idle.touch(event.actionMasked == MotionEvent.ACTION_DOWN,
                event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL,
                SystemClock.elapsedRealtime())) {
            renderSleep()
            return true
        }
        return super.dispatchTouchEvent(event)
    }

    /** Ripristina l’aspetto delle barre quando la finestra riacquista il focus dopo una finestra di sistema. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyPanelBars(window, repository.panel.settings.value.enabled)
    }

    /** Aggiorna il riferimento monotono da cui si misura l’inattività. */
    override fun onUserInteraction() {
        super.onUserInteraction()
        idle.interaction(SystemClock.elapsedRealtime())
    }

    /** Richiede i permessi per dispositivi vicini da Android 12. Sui sistemi precedenti riusa il flusso della posizione. */
    private fun requestBluetooth() {
        if (Build.VERSION.SDK_INT >= 31) permissionRequest.launch(arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT))
        else requestTracking()
    }
    /** Richiede posizione precisa e approssimativa, più il permesso per le notifiche su Android 13 e successivi. */
    private fun requestTracking() {
        val permissions = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) permissions += Manifest.permission.POST_NOTIFICATIONS
        permissionRequest.launch(permissions.toTypedArray())
    }
    /** Chiede prima il permesso di posizione in primo piano e usa il percorso previsto dalla versione di Android per l’accesso in background. */
    private fun requestBackgroundLocation() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestTracking(); return
        }
        if (Build.VERSION.SDK_INT == 29) permissionRequest.launch(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
        else if (Build.VERSION.SDK_INT >= 30) openAppSettings()
    }
    /** Apre la pagina di sistema dedicata a questa installazione dell’app. */
    private fun openAppSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    }
    /** Chiede il ruolo Home tramite l’API Android quando disponibile e apre altrimenti il selettore del launcher. */
    private fun requestHome() {
        if (Build.VERSION.SDK_INT >= 29) {
            val roles = getSystemService(RoleManager::class.java)
            if (roles.isRoleAvailable(RoleManager.ROLE_HOME) && !roles.isRoleHeld(RoleManager.ROLE_HOME)) {
                homeRequest.launch(roles.createRequestRoleIntent(RoleManager.ROLE_HOME)); return
            }
        }
        startActivity(Intent(Settings.ACTION_HOME_SETTINGS))
    }
    /** Rilegge i permessi, il launcher, il blocco schermo e l’ottimizzazione batteria da esporre nelle impostazioni del pannello. */
    private fun refreshSystemStatus() {
        val home = packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY)
        systemStatus = PanelSystemStatus(
            backgroundLocation = Build.VERSION.SDK_INT < 29 || ContextCompat.checkSelfPermission(this,
                Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED,
            homeSelected = if (Build.VERSION.SDK_INT >= 29) getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_HOME)
                else home?.activityInfo?.packageName == packageName,
            batteryExempt = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName),
            deviceLock = getSystemService(KeyguardManager::class.java).isDeviceSecure)
    }
    /** Avvia il servizio in primo piano se la posizione precisa è consentita e riporta il blocco nella dashboard. */
    private fun startTrackingIfPermitted() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        runCatching { ContextCompat.startForegroundService(this, Intent(this, TrackingService::class.java)) }
            .onFailure { repository.trackingStatus.value = "Avvio GPS non consentito: riapri l'app e riprova" }
    }
    /** Ripristina lo stato del pannello e l’acquisizione quando la dashboard torna visibile. Segnala anche il rientro all’installatore OTA. */
    override fun onResume() {
        super.onResume()
        (application as CamperApplication).installer.dashboardVisible()
        resumed = true
        idle.reset(SystemClock.elapsedRealtime())
        refreshSystemStatus()
        startTrackingIfPermitted()
        renderSleep()
    }
    /** Riparte dalla dashboard dopo un nuovo avvio dell’attività e invalida le precedenti operazioni protette dal PIN. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        repository.cancelAccess()
        homeGeneration++
        idle.reset(SystemClock.elapsedRealtime())
        renderSleep()
    }
    /** Chiude la sessione PIN e rimette il pannello in uno stato compatibile con le altre app quando perde il primo piano. */
    override fun onPause() {
        repository.cancelAccess()
        resumed = false
        idle.reset(SystemClock.elapsedRealtime())
        renderSleep()
        super.onPause()
    }
}
