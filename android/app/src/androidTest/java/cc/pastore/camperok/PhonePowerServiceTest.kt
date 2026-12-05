package cc.pastore.camperok

import android.Manifest
import android.content.Intent
import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.Instant
import java.util.UUID

/** Suite di regressione dedicata a alimentazione del telefono. */
@RunWith(AndroidJUnit4::class)
class PhonePowerServiceTest {
    /** Confronta il risultato osservato con quello atteso per i dati di questo scenario. */
    @Test fun foregroundServiceReportsPhoneSupplyInSnapshot() = runBlocking {
        check(Build.HARDWARE.contains("ranchu")) { "Emulator only" }
        val ins=InstrumentationRegistry.getInstrumentation();val context=ins.targetContext
        check(!File(context.filesDir,"cloud.json").exists())
        val repo=(context.applicationContext as CamperApplication).repository
        withTimeout(5000){repo.state.filterNotNull().first()};check(repo.state.value?.armed==false)
        ins.uiAutomation.grantRuntimePermission(context.packageName,Manifest.permission.ACCESS_COARSE_LOCATION)
        ins.uiAutomation.grantRuntimePermission(context.packageName,Manifest.permission.ACCESS_FINE_LOCATION)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.startForegroundService(Intent(it,TrackingService::class.java)) }
            try {
                withTimeout(10_000){repo.phonePowerSample.filterNotNull().first()}
                assertTrue(repo.trackingActive.value)
                val raw=repo.cloudSnapshot(UUID.randomUUID().toString(),Instant.now().toString(),1,UUID.randomUUID().toString())
                val status=JSONObject(raw).getJSONObject("phone_power_status")
                assertEquals(repo.phonePowerSample.value!!.percent,status.getInt("battery_percent"))
                assertEquals(repo.phonePowerSample.value!!.connected,status.getBoolean("external_power"))
                File(context.filesDir,"phone-power-state.json").writeText(raw)
            } finally {context.stopService(Intent(context,TrackingService::class.java))}
        }
    }
}
