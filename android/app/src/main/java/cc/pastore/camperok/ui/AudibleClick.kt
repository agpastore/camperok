package cc.pastore.camperok.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import cc.pastore.camperok.CamperApplication
import cc.pastore.camperok.core.FeedbackSound

/** Avvolge un’azione della dashboard con il suono di feedback del tocco.
 * Identical feedback for every PIN digit; no digit-dependent tones. */
@Composable
internal fun audibleClick(action: () -> Unit): () -> Unit {
    val sounds = (LocalContext.current.applicationContext as CamperApplication).sounds
    return { sounds.play(FeedbackSound.CLICK); action() }
}
