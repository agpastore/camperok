package cc.pastore.camperok

import android.content.Context
import android.os.Build
import android.view.Window
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.ViewCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import cc.pastore.camperok.ui.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

/** Suite di regressione dedicata a modalità pannello. */
@RunWith(AndroidJUnit4::class)
class PanelDialogTest {
    /** Verifica lo stato della finestra e la gestione delle interazioni con la dashboard. */
    @Test fun bothDialogKindsRespectPanelSetting() {
        check(Build.FINGERPRINT.contains("generic") || Build.HARDWARE.contains("ranchu")) { "Emulator only" }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as CamperApplication
        val previous = app.repository.panel.settings.value
        app.repository.panel.save(previous.copy(enabled = true))
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                for (alert in listOf(false, true)) {
                    app.repository.panel.save(previous.copy(enabled = true))
                    val reference = AtomicReference<Window>()
                    val enabled = mutableStateOf(true)
                    scenario.onActivity { activity -> activity.setContent {
                        CompositionLocalProvider(LocalPanelEnabled provides enabled.value) {
                            MaterialTheme {
                                val content: @Composable () -> Unit = {
                                    val view = LocalView.current
                                    SideEffect { reference.set((view.parent as DialogWindowProvider).window) }
                                    Text("Modal fullscreen verification")
                                }
                                if (alert) PanelAlertDialog({}, { Text("Status") }, content, { Text("OK") })
                                else PanelDialog({}, content)
                            }
                        }
                    } }
                    Thread.sleep(900)
                    instrumentation.runOnMainSync {
                        val window = checkNotNull(reference.get())
                        val insets = checkNotNull(ViewCompat.getRootWindowInsets(window.decorView))
                        assertFalse("Dialog navigation hidden: alert=$alert", insets.isVisible(WindowInsetsCompat.Type.navigationBars()))
                        assertFalse(insets.isVisible(WindowInsetsCompat.Type.statusBars()))
                        app.repository.panel.save(previous.copy(enabled = false))
                        enabled.value = false
                    }
                    Thread.sleep(700)
                    instrumentation.runOnMainSync {
                        assertTrue("Panel disabled restores navigation", checkNotNull(ViewCompat.getRootWindowInsets(reference.get().decorView))
                            .isVisible(WindowInsetsCompat.Type.navigationBars()))
                    }
                }
            }
        } finally { app.repository.panel.save(previous) }
    }
}
