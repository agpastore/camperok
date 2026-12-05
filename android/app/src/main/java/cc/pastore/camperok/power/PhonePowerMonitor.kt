package cc.pastore.camperok.power

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import androidx.core.content.ContextCompat
import cc.pastore.camperok.core.PhonePowerSample
import cc.pastore.camperok.data.CamperRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Legge i broadcast Android di alimentazione e li traduce in campioni per il repository. */
class PhonePowerMonitor(private val context: Context, private val repository: CamperRepository, parent: CoroutineScope) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val sample = MutableStateFlow<PhonePowerSample?>(null)
    private val wakeLock = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CamperOk:power-debounce").apply { setReferenceCounted(false) }
    private var registered = false
    private val receiver = object : BroadcastReceiver() {
        /** Acquisisce il campione riportato da Android quando cambiano alimentazione o batteria. */
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_BATTERY_CHANGED) return
            val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val percent = if (scale > 0 && level in 0..scale && intent.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true))
                (level.toLong() * 100 / scale).toInt() else null
            // FULL / NOT_CHARGING can still mean external power: use PLUGGED, not charging status.
            sample.value = PhonePowerSample(if (plugged >= 0) plugged != 0 else null, percent)
            repository.phonePowerSample.value = sample.value
        }
    }
    /** Registra le notifiche Android di alimentazione e legge subito il campione corrente. */
    fun start() {
        val sticky = ContextCompat.registerReceiver(context, receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        registered = true
        sticky?.let { receiver.onReceive(context, it) }
        scope.launch {
            combine(repository.state.filterNotNull().map { it.armed to it.version }.distinctUntilChanged(),
                sample.filterNotNull(), repository.phonePower.filterNotNull().map { it.thresholdPercent }.distinctUntilChanged()) { _, reading, _ -> reading }
                .collect { evaluate(it) }
        }
        scope.launch {
            while (isActive) {
                delay(1_000)
                val protection = repository.phonePower.value
                if (protection?.pendingSinceMs != null && !protection.lossReported) sample.value?.let { evaluate(it) }
            }
        }
    }
    /** Passa al repository il campione corrente e il riferimento temporale del sistema. */
    private suspend fun evaluate(reading: PhonePowerSample) {
        try {
            val state = repository.recordPhonePower(reading)
            if (state.pendingSinceMs != null && !state.lossReported) {
                // Only hold the CPU during the 30-second confirmation; never hold the display on.
                if (!wakeLock.isHeld) wakeLock.acquire(45_000)
            } else if (wakeLock.isHeld) wakeLock.release()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { repository.storageError.value = "Allarme alimentazione: registrazione in attesa" }
    }
    /** Rimuove l’ascoltatore dei cambi di alimentazione e interrompe la valutazione periodica. */
    fun stop() {
        if (registered) { context.unregisterReceiver(receiver); registered = false }
        scope.cancel()
        if (wakeLock.isHeld) wakeLock.release()
        repository.phonePowerSample.value = null
    }
}
