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

/** Suite di regressione dedicata a stati esemplificativi della dashboard.
 * Explicit opt-in emulator screenshots. Uses the production Dashboard with an isolated in-memory repository. */
@RunWith(AndroidJUnit4::class)
class HomeExamplesTest {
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
            val state=checkNotNull(dao.state()).copy(armed=true,version=1,initialMapZoom=15.0)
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
                for ((name,phase) in listOf("home-esempio-allarme" to MovementPhase.ALARM,
                        "home-esempio-gps-insufficiente" to MovementPhase.DEGRADED)) {
                    if (phase == MovementPhase.DEGRADED) {
                        repo.trackingStatus.value = "Ricerca posizione…"
                        repo.gpsDiagnostics.value = repo.gpsDiagnostics.value.copy(startedNs = SystemClock.elapsedRealtimeNanos())
                    }
                    dao.saveMovement(MovementProtection().withState(MovementState(stateVersion=1,
                        phase=phase,reference=MovementFix(45.4642,9.19,8.0,0),distanceM=160.0)))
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
