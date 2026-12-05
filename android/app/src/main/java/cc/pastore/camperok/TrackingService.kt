package cc.pastore.camperok

import android.Manifest
import android.app.*
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.*
import android.os.*
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import cc.pastore.camperok.core.TrackingConfig
import cc.pastore.camperok.core.GpsFixGate
import cc.pastore.camperok.data.DeviceState
import cc.pastore.camperok.data.GpsDiagnosticsStore
import cc.pastore.camperok.data.trackingChanges
import cc.pastore.camperok.cloud.CloudSync
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull

/** Mantiene GPS, sensori e sincronizzazione attivi anche con la dashboard in background. */
class TrackingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    /** Accede al repository condiviso per salvare campioni ed esporre lo stato del servizio. */
    private val repository get() = (application as CamperApplication).repository
    private lateinit var trackingNotification: Notification
    private lateinit var locations: LocationManager
    private var listener: LocationListener? = null
    private var solarScanner: cc.pastore.camperok.ble.VictronScanner<cc.pastore.camperok.core.SolarReading>? = null
    private var chargerScanner: cc.pastore.camperok.ble.VictronScanner<cc.pastore.camperok.core.ChargerReading>? = null
    private var orionScanner: cc.pastore.camperok.ble.VictronScanner<cc.pastore.camperok.core.OrionReading>? = null
    private var bmsReader: cc.pastore.camperok.ble.BmsReader? = null
    private var phonePowerMonitor: cc.pastore.camperok.power.PhonePowerMonitor? = null
    private var generation = 0L
    private lateinit var diagnosticsStore: GpsDiagnosticsStore
    private var fixGate: GpsFixGate? = null
    /** Dichiara che il servizio opera senza un’interfaccia di collegamento per i client. */
    override fun onBind(intent: Intent?) = null

    /** Promuove il servizio in primo piano, avvia acquisizione, sincronizzazione e controlli periodici e osserva le variazioni di profilo. */
    override fun onCreate() {
        super.onCreate()
        locations = getSystemService(LocationManager::class.java)
        diagnosticsStore = GpsDiagnosticsStore(this)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("tracking", "Acquisizione GPS", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        trackingNotification = NotificationCompat.Builder(this, "tracking").setSmallIcon(R.drawable.ic_tracking)
            .setContentTitle("CamperOk · acquisizione attiva").setContentText("Posizioni conservate sul telefono")
            .setContentIntent(open).setOngoing(true).build()
        try {
            promoteForeground()
            repository.trackingActive.value = true
            phonePowerMonitor = cc.pastore.camperok.power.PhonePowerMonitor(this, repository, scope).also { it.start() }
            solarScanner = cc.pastore.camperok.ble.solarScanner(this,repository,scope).also { it.start() }
            chargerScanner = cc.pastore.camperok.ble.chargerScanner(this,repository,scope).also { it.start() }
            orionScanner = cc.pastore.camperok.ble.orionScanner(this, repository, scope).also { it.start() }
            bmsReader = cc.pastore.camperok.ble.BmsReader(this,repository,scope).also { it.start() }
            getSystemService(NotificationManager::class.java).cancel(2)
            scope.launch { repository.state.filterNotNull().trackingChanges().collect { subscribe(it) } }
            scope.launch {
                while (isActive) {
                    delay(1_000)
                    try { repository.refreshMovementHealth() }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) { repository.storageError.value = error.message ?: "Errore stato antifurto" }
                    if (SystemClock.elapsedRealtime() % 15_000 < 1_000) persistDiagnostics(true)
                }
            }
            scope.launch(Dispatchers.IO) { CloudSync(this@TrackingService, repository).run() }
        } catch (_: SecurityException) {
            repository.trackingStatus.value = "Permesso posizione necessario"
            stopSelf()
        }
    }

    /** Riconfigura l’ascolto GPS usando sequenza, intervallo e stato di protezione correnti. */
    @Suppress("MissingPermission")
    private fun subscribe(state: DeviceState) {
        repository.trackingAppliedVersion.value = null
        listener?.let(locations::removeUpdates)
        persistDiagnostics(false)
        fixGate = null
        generation++
        val startedNs = SystemClock.elapsedRealtimeNanos()
        val interval = TrackingConfig(state.armedIntervalMs, state.disarmedIntervalMs).interval(state.armed)
        val gate = GpsFixGate(startedNs, interval, state.version, state.configVersion)
        fixGate = gate
        repository.gpsDiagnostics.value = gate.diagnostics
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            repository.trackingStatus.value = "Posizione precisa non autorizzata"
            return
        }
        if (!locations.allProviders.contains(LocationManager.GPS_PROVIDER)) {
            repository.trackingStatus.value = "GPS non presente"
            return
        }
        val activeGeneration = generation
        /** Aggiorna l’interfaccia con i contatori del profilo GPS in uso. */
        fun publishDiagnostics() {
            if (generation == activeGeneration) repository.gpsDiagnostics.value = gate.diagnostics
        }
        val callback = object : LocationListener {
            /** Controlla freschezza e ordine del fix, salva i campioni validi e distingue gli scarti dai problemi di persistenza. */
            override fun onLocationChanged(location: Location) {
                if (generation != activeGeneration) return
                val accepted = gate.accept(location.elapsedRealtimeNanos,
                    if (location.hasAccuracy()) location.accuracy else null,
                    location.latitude.isFinite() && location.longitude.isFinite() &&
                        location.latitude in -90.0..90.0 && location.longitude in -180.0..180.0,
                    SystemClock.elapsedRealtimeNanos())
                publishDiagnostics()
                if (!accepted) return
                scope.launch {
                    try {
                        val stored = repository.recordPosition(location, state)
                        gate.recorded(stored)
                        if (generation == activeGeneration && stored) {
                            // A write may finish after onProviderDisabled: keep that state visible.
                            if (repository.trackingStatus.value == "Ricerca posizione…" ||
                                repository.trackingStatus.value == "GPS attivo") {
                                repository.trackingStatus.value = "GPS attivo"
                            }
                            repository.storageError.value = null
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        gate.storageFailed()
                        if (generation == activeGeneration) repository.storageError.value = error.message ?: "Errore salvataggio posizione"
                    } finally { publishDiagnostics() }
                }
            }
            /** Aggiorna la diagnostica quando Android disattiva il fornitore della posizione. */
            override fun onProviderDisabled(provider: String) {
                if (generation == activeGeneration) repository.trackingStatus.value = "GPS disattivato"
            }
            /** Aggiorna la diagnostica quando il fornitore GPS torna disponibile. */
            override fun onProviderEnabled(provider: String) {
                if (generation == activeGeneration) repository.trackingStatus.value = "Ricerca posizione…"
            }
        }
        listener = callback
        repository.trackingStatus.value = if (locations.isProviderEnabled(LocationManager.GPS_PROVIDER)) "Ricerca posizione…" else "GPS disattivato"
        try {
            locations.requestLocationUpdates(LocationManager.GPS_PROVIDER, interval, 0f, callback, Looper.getMainLooper())
            repository.trackingAppliedVersion.value = state.version
            persistDiagnostics(true)
            // Replacing the subscription starts a new profile immediately; request an immediate fix too.
            if (Build.VERSION.SDK_INT >= 30) locations.getCurrentLocation(LocationManager.GPS_PROVIDER, null, mainExecutor) {
                if (it != null) callback.onLocationChanged(it)
            }
        } catch (_: SecurityException) { repository.trackingStatus.value = "Permesso posizione revocato" }
    }

    /** Salva l’ultimo stato diagnostico del servizio per consultarlo anche dopo l’arresto. */
    private fun persistDiagnostics(running: Boolean) {
        fixGate?.let { runCatching { diagnosticsStore.save(it.diagnostics, running) } }
    }

    /** Mostra la notifica obbligatoria e dichiara ad Android i tipi di servizio in uso. */
    private fun promoteForeground() {
        val bluetooth=Build.VERSION.SDK_INT<31 || ContextCompat.checkSelfPermission(this,Manifest.permission.BLUETOOTH_CONNECT)==PackageManager.PERMISSION_GRANTED
        val types=if(Build.VERSION.SDK_INT>=29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or
            (if(bluetooth) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0) else 0
        ServiceCompat.startForeground(this,1,trackingNotification,types)
    }

    /** Registra l’origine di un avvio automatico e restituisce la politica di ripresa prevista dal servizio. */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if(repository.trackingActive.value) runCatching {promoteForeground()}
        intent?.getStringExtra("automatic_start_source")?.let {
            if (repository.trackingActive.value) StartupRecord.write(this, it, "running")
        }
        return START_STICKY
    }
    /** Rimuove gli ascoltatori e interrompe BLE, monitor dell’alimentazione e coroutine al termine del servizio. */
    override fun onDestroy() {
        persistDiagnostics(false)
        generation++
        listener?.let(locations::removeUpdates)
        phonePowerMonitor?.stop()
        solarScanner?.stop(); chargerScanner?.stop(); orionScanner?.stop(); bmsReader?.stop()
        scope.cancel()
        repository.trackingActive.value = false
        repository.trackingAppliedVersion.value = null
        repository.cloudStatus.value = "Cloud scollegato · servizio fermo"
        repository.trackingStatus.value = "Acquisizione interrotta"
        super.onDestroy()
    }
}
