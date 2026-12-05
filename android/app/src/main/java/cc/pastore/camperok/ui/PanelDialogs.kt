package cc.pastore.camperok.ui

import android.view.ViewTreeObserver
import android.view.Window
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

val LocalPanelEnabled = staticCompositionLocalOf { false }

/** Imposta visibilità e comportamento delle barre di sistema per la modalità pannello. */
fun applyPanelBars(window: Window, enabled: Boolean) {
    val bars = WindowCompat.getInsetsController(window, window.decorView)
    if (enabled) {
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.hide(WindowInsetsCompat.Type.systemBars())
    } else bars.show(WindowInsetsCompat.Type.systemBars())
}

/** Coordina con il pannello le barre di sistema quando si apre una finestra di dialogo.
 * Dialogs own a separate Android Window; the Activity's insets policy is not inherited. */
@Composable
private fun PanelDialogWindow(enabled: Boolean) {
    val view = LocalView.current
    val window = (view.parent as? DialogWindowProvider)?.window
    DisposableEffect(window, enabled) {
        val decor = window?.decorView
        val observer = decor?.viewTreeObserver
        val focus = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            if (focused && window != null) applyPanelBars(window, enabled)
        }
        if (window != null) applyPanelBars(window, enabled)
        observer?.addOnWindowFocusChangeListener(focus)
        onDispose {
            if (observer?.isAlive == true) observer.removeOnWindowFocusChangeListener(focus)
        }
    }
}

/** Apre un dialogo Compose mantenendo la configurazione delle barre del pannello. */
@Composable
fun PanelDialog(onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
    val enabled = LocalPanelEnabled.current
    Dialog(onDismissRequest, properties = DialogProperties(usePlatformDefaultWidth = false,
        decorFitsSystemWindows = !enabled)) {
        PanelDialogWindow(enabled)
        content()
    }
}

/** Mostra un avviso con pulsanti di conferma o chiusura coerenti con il pannello. */
@Composable
fun PanelAlertDialog(onDismissRequest: () -> Unit, title: @Composable () -> Unit,
    text: @Composable () -> Unit, confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null) {
    val enabled = LocalPanelEnabled.current
    AlertDialog(onDismissRequest, title = title, text = {
        PanelDialogWindow(enabled)
        text()
    }, confirmButton = confirmButton, dismissButton = dismissButton,
        properties = DialogProperties(decorFitsSystemWindows = !enabled))
}
