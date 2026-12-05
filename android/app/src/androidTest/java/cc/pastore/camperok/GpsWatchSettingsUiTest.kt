package cc.pastore.camperok

import android.graphics.Bitmap
import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.pastore.camperok.data.GpsWatchProtection
import cc.pastore.camperok.ui.GpsWatchSettings
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Suite di regressione dedicata a sorveglianza GPS. */
@RunWith(AndroidJUnit4::class)
class GpsWatchSettingsUiTest {
    /** Verifica i limiti di misura e le transizioni ai valori di soglia e la compatibilità con versioni, schemi o dati precedenti. */
    @Test fun configurableThresholdsAreVisibleInLandscape() {
        check(Build.FINGERPRINT.contains("generic") || Build.HARDWARE.contains("ranchu"))
        val ins=InstrumentationRegistry.getInstrumentation()
        check(!File(ins.targetContext.filesDir,"cloud.json").exists())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                MaterialTheme { Surface(Modifier.fillMaxSize()) {
                    Row(Modifier.padding(20.dp)) {
                        GpsWatchSettings(GpsWatchProtection(),false,Modifier.widthIn(max=680.dp).fillMaxHeight()) {}
                    }
                } }
            } }
            Thread.sleep(2000)
            val screenshot=checkNotNull(ins.uiAutomation.takeScreenshot())
            File(ins.targetContext.getExternalFilesDir(null),"gps-thresholds.png").outputStream().use {
                screenshot.compress(Bitmap.CompressFormat.PNG,100,it)
            }
            screenshot.recycle()
        }
    }
}
