package cc.pastore.camperok

import android.content.Intent
import android.graphics.Bitmap
import android.location.Location
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import cc.pastore.camperok.core.*
import cc.pastore.camperok.data.*
import cc.pastore.camperok.ui.*
import kotlinx.coroutines.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Suite di regressione dedicata a dati BMS in dashboard.
 * Explicit opt-in emulator screenshots. Uses the production Dashboard with an isolated in-memory repository. */
@RunWith(AndroidJUnit4::class)
class BmsHomeTest {
    /** Verifica il corretto rispetto dei limiti configurati. */
    @Test fun captureExamples() = runBlocking {
        check(Build.FINGERPRINT.contains("generic") || Build.HARDWARE.contains("ranchu")) { "Emulator only" }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(!File(context.filesDir,"cloud.json").exists()) { "Use an emulator without cloud configuration" }
        val app = context.applicationContext as CamperApplication
        val oldPanel = app.repository.panel.settings.value
        app.repository.panel.save(oldPanel.copy(enabled=true, idleSeconds=300))
        context.stopService(Intent(context, TrackingService::class.java))
        val db = Room.inMemoryDatabaseBuilder(context, CamperDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob()+Dispatchers.IO)
        try {
            val repo = CamperRepository(context,db,scope)
            repo.initialize()
            repo.enroll("012345".toCharArray(), null) { true }
            val dao=db.camperDao()
            val state=checkNotNull(dao.state()).copy(armed=false,version=1,initialMapZoom=15.0)
            dao.save(state)
            repo.cloudStatus.value="Cloud confermato"
            repo.trackingActive.value=true
            repo.trackingStatus.value="GPS attivo"
            val fix=Location("gps").apply {
                latitude=45.4642; longitude=9.19; accuracy=8f
                time=System.currentTimeMillis();elapsedRealtimeNanos=SystemClock.elapsedRealtimeNanos()
            }
            repo.recordPosition(fix,state)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        CompositionLocalProvider(LocalPanelEnabled provides true) {
                            Dashboard(repo, {}, PanelSystemStatus(), {}, {}, {}, {}, {}, {}, 0, {})
                        }
                    }
                    applyPanelBars(activity.window,true)
                }
                for ((charge,multi) in listOf(100 to false, 20 to false, 0 to false, 80 to true)) {
                    val name = if (multi) "home-bms-stale" else "home-bms-$charge"
                    repo.solarReading.value = cc.pastore.camperok.ble.LiveSolar(
                        SolarReading(41858,42,3,0,14.2,5.0,1.2,71,null),SystemClock.elapsedRealtimeNanos(),System.currentTimeMillis(),-60)
                    repo.chargerReading.value = cc.pastore.camperok.ble.LiveCharger(
                        ChargerReading(1234,43,4,0,listOf(ChargerOutput(14.2,12.3),
                            ChargerOutput(if (multi) 13.8 else null,if (multi) 1.5 else null),ChargerOutput(null,null)),25.0,1.0),
                        SystemClock.elapsedRealtimeNanos(),System.currentTimeMillis(),-55)
                    repo.orionReading.value = cc.pastore.camperok.ble.LiveOrion(
                        OrionReading(0x3412, 3, 0, 14.2, 37.6, 13.46, 40.0),
                        SystemClock.elapsedRealtimeNanos() - (if (multi) 31_000_000_000L else 0L))
                    repo.bmsStatus.value="BMS non disponibile o occupato · nuovo tentativo"
                    repo.bmsReading.value=cc.pastore.camperok.ble.LiveBms(
                        BmsReading(14.22,-2.5,charge,150.0*charge/100,150.0,22,listOf(15.4),4,102,0,3,0),
                        SystemClock.elapsedRealtimeNanos()-(if(multi) 31_000_000_000L else 0L),System.currentTimeMillis())
                    delay(3500)
                    val image=checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                    File(context.getExternalFilesDir(null),"$name.png").outputStream().use {
                        image.compress(Bitmap.CompressFormat.PNG,100,it)
                    }
                    image.recycle()
                }
            }
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin(); db.close()
            app.repository.panel.save(oldPanel)
        }
    }
}
