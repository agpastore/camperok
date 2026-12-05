package cc.pastore.camperok.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import cc.pastore.camperok.core.SmartSolar
import cc.pastore.camperok.core.SolarReading
import cc.pastore.camperok.core.BlueSmart
import cc.pastore.camperok.core.ChargerReading
import cc.pastore.camperok.core.OrionReading
import cc.pastore.camperok.core.OrionXs
import kotlinx.coroutines.flow.MutableStateFlow
import cc.pastore.camperok.data.CamperRepository
import kotlinx.coroutines.*

/** Abbina le misure SmartSolar al tempo monotono e all’ora di acquisizione. */
data class LiveSolar(val reading: SolarReading, val receivedNs: Long, val observedAtMs: Long, val rssi: Int)

/** Condivide la scansione passiva Instant Readout tra i profili Victron lasciando al decoder l’interpretazione del payload.
 * Passive advertisements only. Lifecycle belongs to the existing location foreground service. */
@SuppressLint("MissingPermission")
class VictronScanner<T>(private val context: Context, private val scope: CoroutineScope,
    private val configStore: SolarConfigStore, private val label: String,
    private val status: MutableStateFlow<String>, private val storageError: MutableStateFlow<String?>,
    private val decode: (ByteArray, ByteArray) -> T?, private val counter: (T) -> Int,
    private val update: (T?, Long, Long, Int) -> Unit,
    private val record: (suspend (String, T, Long, Long, Int) -> Unit)? = null) {
    private var scanner: BluetoothLeScanner? = null
    private var callback: ScanCallback? = null
    private var revision = -1
    private var nextAttemptMs = 0L
    private var lastStoredNs = -1L
    private var storing = false
    private var generation = 0
    private var job: Job? = null
    /** Avvia il ciclo che osserva configurazione, permessi e disponibilità del Bluetooth. */
    fun start() { if (job?.isActive == true) return; job = scope.launch { while (isActive) { refresh(); delay(5_000) } } }
    /** Annulla il ciclo di scansione e rilascia l’ascoltatore Android. */
    fun stop() { job?.cancel(); stopScan(); status.value = "Lettura Bluetooth ferma" }
    /** Ferma la scansione corrente e azzera il contesto utilizzato per filtrare annunci e duplicati. */
    private fun stopScan() {
        generation++
        callback?.let { runCatching { scanner?.stopScan(it) } }
        callback = null; scanner = null
        update(null,0,0,0)
    }
    /** Verifica i permessi BLE richiesti a seconda della versione Android. */
    private fun allowed() = (if (Build.VERSION.SDK_INT >= 31)
        listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else listOf(Manifest.permission.ACCESS_FINE_LOCATION)).all {
            ContextCompat.checkSelfPermission(context,it) == PackageManager.PERMISSION_GRANTED
        }
    /** Riavvia o sospende la scansione quando cambiano configurazione, permessi o stato del Bluetooth. */
    private fun refresh() {
        try {
            if (revision != configStore.revision.value) {
                stopScan(); revision = configStore.revision.value; nextAttemptMs = 0; lastStoredNs = -1
            }
            if (!configStore.configured.value) {
                status.value = configStore.problem ?: "$label non configurato"; return
            }
            if (!allowed()) { stopScan(); status.value = "Autorizza dispositivi vicini"; return }
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            if (adapter?.isEnabled != true) { stopScan(); status.value = "Bluetooth disattivato o assente"; return }
            if (callback != null || SystemClock.elapsedRealtime() < nextAttemptMs) return
            val config = configStore.load() ?: return
            val ble = adapter.bluetoothLeScanner ?: return
            val epoch = generation
            var lastCounter: Int? = null
            val cb = object : ScanCallback() {
                /** Decodifica gli annunci della sorgente configurata, scarta i duplicati e limita la frequenza delle scritture. */
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    if (epoch != generation) return
                    val nowNs = SystemClock.elapsedRealtimeNanos()
                    val ageNs = nowNs - result.timestampNanos
                    if (ageNs !in 0..10_000_000_000L) return
                    val bytes = result.scanRecord?.getManufacturerSpecificData(SmartSolar.COMPANY) ?: return
                    val reading = try { decode(bytes,config.key) } catch (_: Exception) {
                        status.value = "Verifica chiave lettura istantanea"; return
                    } ?: return
                    if (counter(reading) == lastCounter) return
                    lastCounter = counter(reading)
                    val receivedNs = result.timestampNanos
                    val observedAtMs = System.currentTimeMillis() - ageNs / 1_000_000
                    update(reading,receivedNs,observedAtMs,result.rssi)
                    status.value = "$label ricevuto"
                    val persist = record ?: return
                    if (!storing && (lastStoredNs < 0 || receivedNs - lastStoredNs >= 30_000_000_000L)) {
                        storing = true
                        scope.launch {
                            try {
                                persist(config.sourceId,reading,receivedNs,observedAtMs,result.rssi)
                                if (epoch == generation) lastStoredNs = receivedNs
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { storageError.value = "Salvataggio $label in attesa" }
                            finally { storing = false }
                        }
                    }
                }
                /** Interrompe la scansione corrente e pianifica un nuovo tentativo dopo un errore BLE. */
                override fun onScanFailed(errorCode: Int) {
                    if (epoch != generation) return
                    stopScan(); nextAttemptMs = SystemClock.elapsedRealtime() + 60_000
                    status.value = "Scansione Bluetooth in attesa ($errorCode)"
                }
            }
            scanner = ble; callback = cb
            status.value = "In attesa di $label"
            nextAttemptMs = SystemClock.elapsedRealtime() + 30_000
            ble.startScan(listOf(ScanFilter.Builder().setDeviceAddress(config.address)
                .setManufacturerData(SmartSolar.COMPANY,byteArrayOf(0x10)).build()),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).setReportDelay(0).build(),cb)
        } catch (_: Exception) {
            stopScan(); nextAttemptMs = SystemClock.elapsedRealtime() + 60_000
            status.value = "Bluetooth non disponibile: verifica autorizzazioni"
        }
    }
}


/** Rappresenta l’ultima lettura IP22 valida con il riferimento temporale per verificarne la freschezza. */
data class LiveCharger(val reading: ChargerReading, val receivedNs: Long, val observedAtMs: Long, val rssi: Int)
/** Rappresenta la lettura Orion XS per la dashboard locale e il suo tempo di ricezione. */
data class LiveOrion(val reading: OrionReading, val receivedNs: Long)

/** Crea il lettore SmartSolar, con invio dei campioni validi al repository e aggiornamento della dashboard. */
fun solarScanner(context: Context, repository: CamperRepository, scope: CoroutineScope) = VictronScanner(
    context,scope,repository.solarConfig,"SmartSolar",repository.solarStatus,repository.storageError,
    SmartSolar::decode,{ it.counter },
    { reading,ns,ms,rssi -> repository.solarReading.value = reading?.let { LiveSolar(it,ns,ms,rssi) } },
    { source,reading,ns,ms,rssi -> repository.recordSolar(source,LiveSolar(reading,ns,ms,rssi)) })

/** Crea il lettore IP22, con misure in dashboard e campioni storici nella coda cloud. */
fun chargerScanner(context: Context, repository: CamperRepository, scope: CoroutineScope) = VictronScanner(
    context,scope,repository.chargerConfig,"Blue Smart IP22",repository.chargerStatus,repository.storageError,
    BlueSmart::decode,{ it.counter },
    { reading,ns,ms,rssi -> repository.chargerReading.value = reading?.let { LiveCharger(it,ns,ms,rssi) } },
    { source,reading,ns,ms,rssi -> repository.recordCharger(source,LiveCharger(reading,ns,ms,rssi)) })

/** Crea il lettore Orion XS per le misure in dashboard locale. */
fun orionScanner(context: Context, repository: CamperRepository, scope: CoroutineScope) = VictronScanner(
    context, scope, repository.orionConfig, "Orion XS", repository.orionStatus, repository.storageError,
    OrionXs::decode, { it.counter },
    { reading, ns, _, _ -> repository.orionReading.value = reading?.let { LiveOrion(it, ns) } })
