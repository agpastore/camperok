package cc.pastore.camperok.core

import java.net.URI

/** Descrive un aggiornamento Android con origine, versione, dimensione, impronte e firma attesa.
 * Metadata is untrusted until validated; the APK must also match the installed signing certificate. */
data class AndroidUpdate(
    val schemaVersion: Int, val packageName: String, val versionCode: Long, val versionName: String,
    val minSdk: Int, val sizeBytes: Long, val sha256: String, val signerSha256: String,
    val downloadUrl: String, val releaseNotes: String,
) {
    /** Accetta una versione successiva per lo stesso package e firmatario, compatibile con il sistema e scaricabile dall’origine autorizzata. */
    fun validate(baseUrl: String, installedPackage: String, installedVersion: Long, sdk: Int, installedSigners: Set<String>) {
        require(schemaVersion == 1) { "Formato aggiornamento non supportato" }
        require(packageName == installedPackage) { "APK destinato a un’altra applicazione" }
        require(versionCode > installedVersion) { "Versione già installata o precedente" }
        require(minSdk in 26..sdk) { "Versione Android non compatibile" }
        require(versionName.isNotBlank() && versionName.length <= 80 && releaseNotes.length <= 2000)
        require(sizeBytes in 1..MAX_APK_BYTES) { "Dimensione APK non valida" }
        require(DIGEST.matches(sha256) && DIGEST.matches(signerSha256)) { "Impronta APK non valida" }
        require(installedSigners == setOf(signerSha256)) { "Firma diversa dall’app installata" }
        val origin = URI(baseUrl)
        require(origin.scheme == "https" && origin.host != null && origin.userInfo == null &&
            origin.query == null && origin.fragment == null && origin.path in listOf("", "/")) { "Origine OTA non valida" }
        require(downloadUrl == origin.resolve("/updates/android/apks/$sha256.apk").toASCIIString()) { "Download da origine non autorizzata" }
    }
    /** Funzioni e valori condivisi dalle istanze di questo tipo. */
    companion object {
        /** Limite in byte per un aggiornamento Android, usato prima del download e in verifica. */
        const val MAX_APK_BYTES = 150L * 1024 * 1024
        val DIGEST = Regex("[0-9a-f]{64}")
    }
}
