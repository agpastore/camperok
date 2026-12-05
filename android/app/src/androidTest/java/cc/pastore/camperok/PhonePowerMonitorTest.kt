package cc.pastore.camperok

import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxSize
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.pastore.camperok.core.Action
import cc.pastore.camperok.data.*
import cc.pastore.camperok.power.PhonePowerMonitor
import cc.pastore.camperok.ui.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Suite di regressione dedicata a alimentazione del telefono. */
@RunWith(AndroidJUnit4::class)
class PhonePowerMonitorTest {
    /** Simula i broadcast di alimentazione per verificare ritardo di conferma, allarme e recupero. */
    @Test fun androidBatteryBroadcastsDriveDebounceAlarmsAndRecovery() = runBlocking {
        check(Build.FINGERPRINT.contains("generic") || Build.HARDWARE.contains("ranchu")) { "Emulator only" }
        val ins=InstrumentationRegistry.getInstrumentation();val context=ins.targetContext
        check(!File(context.filesDir,"cloud.json").exists()) { "No production cloud configuration allowed" }
        /** Coordina questo passaggio nel flusso per alimentazione del telefono usando i dati forniti dal chiamante. */
        fun shell(command:String) { ins.uiAutomation.executeShellCommand(command).use { fd ->
            java.io.FileInputStream(fd.fileDescriptor).use { it.readBytes() }
        } }
        /** Coordina questo passaggio nel flusso per alimentazione del telefono usando i dati forniti dal chiamante. */
        fun screenshot(name:String) { ins.waitForIdleSync();val bitmap=ins.uiAutomation.takeScreenshot();
            File(context.filesDir,name+".png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) };bitmap.recycle() }
        context.stopService(Intent(context,TrackingService::class.java))
        val db=Room.inMemoryDatabaseBuilder(context,CamperDatabase::class.java).build()
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        val repo=CamperRepository(context,db,scope);val monitor=PhonePowerMonitor(context,repo,scope)
        try {
            shell("settings put secure immersive_mode_confirmations confirmed")
            shell("settings put global heads_up_notifications_enabled 0")
            repo.initialize();withTimeout(5000){repo.state.filterNotNull().first()}
            repo.enroll("012345".toCharArray(),null){true}
            db.camperDao().save(db.camperDao().state()!!.copy(armed=true,version=1))
            shell("dumpsys battery set usb 0");shell("dumpsys battery set wireless 0")
            shell("dumpsys battery set ac 1");shell("dumpsys battery set level 80")
            monitor.start()
            withTimeout(5000){repo.phonePowerSample.filterNotNull().first { it.connected==true && it.percent==80 }}
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent {
                    CompositionLocalProvider(LocalPanelEnabled provides true) {
                        Dashboard(repo,{},PanelSystemStatus(),{},{},{},{},{},{},0,{})
                    }
                };applyPanelBars(activity.window,true) }
                shell("dumpsys battery set ac 0")
                withTimeout(5000){repo.phonePowerSample.filterNotNull().first { it.connected==false }}
                delay(1500);shell("dumpsys battery set ac 1")
                withTimeout(5000){repo.phonePower.filterNotNull().first { it.pendingSinceMs==null }}
                assertEquals(0,db.camperDao().queueCount())
                shell("dumpsys battery set ac 0")
                withTimeout(40_000){repo.phonePower.filterNotNull().first { it.lossReported }}
                delay(300);screenshot("phone-power-lost")
                shell("dumpsys battery set level 19")
                withTimeout(5000){repo.phonePower.filterNotNull().first { it.lowReported }}
                delay(300);screenshot("phone-battery-low")
                shell("dumpsys battery set ac 1")
                withTimeout(5000){repo.phonePower.filterNotNull().first { !it.lossReported }}
                assertEquals(3,db.camperDao().queueCount())
                File(context.filesDir,"phone-power-events.json").writeText(checkNotNull(repo.delivery("events")).payload)
                db.camperDao().save(db.camperDao().state()!!.copy(armed=false,version=2))
                withTimeout(5000){repo.state.filterNotNull().first { !it.armed }}
                val session=checkNotNull(repo.authorize(repo.openPin(Action.SETTINGS),"012345".toCharArray()).session)
                val settingsSnapshot=repo.phonePower.value;val sampleSnapshot=repo.phonePowerSample.value
                scenario.onActivity { activity -> activity.setContent {
                    androidx.compose.material3.MaterialTheme { androidx.compose.material3.Surface { PhonePowerSettings(settingsSnapshot,sampleSnapshot,Modifier.fillMaxSize()){} } }
                } }
                delay(300);screenshot("phone-power-settings")
                scenario.onActivity { activity -> activity.setContent {
                    androidx.compose.material3.MaterialTheme { androidx.compose.material3.Surface { UpdateSettings(repo,session,Modifier.fillMaxSize()) } }
                } }
                delay(300);screenshot("ota-settings")
            }
        } finally {
            monitor.stop();shell("dumpsys battery reset")
            shell("settings put global heads_up_notifications_enabled 1")
            scope.coroutineContext[Job]!!.cancelAndJoin();db.close()
        }
    }
}
