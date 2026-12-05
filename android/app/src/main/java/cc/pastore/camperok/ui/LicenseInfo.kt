package cc.pastore.camperok.ui

import android.content.ActivityNotFoundException
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import cc.pastore.camperok.BuildConfig

/** Mostra l’attribuzione e consente di consultare il testo della licenza anche offline. */
@Composable
fun LicenseInfo(onClose: () -> Unit) {
    val assets = LocalContext.current.assets
    val uriHandler = LocalUriHandler.current
    var showLicense by remember { mutableStateOf(false) }
    var showSourceAddress by remember { mutableStateOf(false) }

    PanelAlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (showLicense) "Testo della licenza AGPLv3" else "Licenza e sorgente") },
        text = {
            if (showLicense) {
                val license = remember { assets.open("legal/LICENSE").bufferedReader().use { it.readText() } }
                Text(license, Modifier.verticalScroll(rememberScrollState()))
            } else {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Copyright © 2026 A.Pastore")
                    Text("CamperOk è distribuito con la GNU Affero General Public License, versione 3 (AGPL-3.0-only). Puoi copiare, modificare e ridistribuire il programma secondo i termini della licenza.")
                    Text("Il software è fornito senza garanzie nei limiti consentiti dalla legge applicabile e salvo impegni scritti, secondo le sezioni 15–17 della licenza.")
                    TextButton(onClick = { showLicense = true }) { Text("Leggi la licenza") }
                    if (BuildConfig.SOURCE_URL.isNotEmpty()) {
                        TextButton(onClick = {
                            try {
                                uriHandler.openUri(BuildConfig.SOURCE_URL)
                            } catch (_: ActivityNotFoundException) {
                                showSourceAddress = true
                            } catch (_: IllegalArgumentException) {
                                showSourceAddress = true
                            }
                        }) { Text("Codice sorgente di questa versione") }
                        if (showSourceAddress) Text(BuildConfig.SOURCE_URL)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Chiudi") } },
        dismissButton = {
            if (showLicense) TextButton(onClick = { showLicense = false }) { Text("Indietro") }
        },
    )
}
