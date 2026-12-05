package cc.pastore.camperok.updates

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.AtomicFile
import androidx.core.content.FileProvider
import cc.pastore.camperok.BuildConfig
import cc.pastore.camperok.core.AndroidUpdate
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

/** Recupera il manifest OTA, scarica e verifica l’APK e prepara il passaggio all’installatore Android. */
class AndroidUpdater(private val context: Context,
    private val storage: File = File(context.filesDir, "updates"),
    private val baseUrl: String = BuildConfig.OTA_BASE_URL,
    private val openConnection: (String) -> HttpURLConnection = { URI(it).toURL().openConnection() as HttpURLConnection }) {
    /** Restituisce il gestore pacchetti usato per leggere l’identità dell’app installata e dell’APK candidato. */
    private val manager get() = context.packageManager
    /** Crea all’occorrenza la directory privata che conserva i file degli aggiornamenti. */
    private val folder get() = storage.apply { mkdirs() }
    /** Seleziona le API Android appropriate per chiedere i dettagli di firma del pacchetto. */
    @Suppress("DEPRECATION")
    private fun flags() = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    /** Legge la versione del pacchetto usando il formato previsto dalla versione di Android. */
    @Suppress("DEPRECATION")
    private fun version(info: PackageInfo) = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    /** Ricava le impronte dei certificati di firma del pacchetto. */
    @Suppress("DEPRECATION")
    private fun signers(info: PackageInfo): Set<String> = (if (Build.VERSION.SDK_INT >= 28)
        info.signingInfo?.apkContentsSigners else info.signatures)?.map { digest(it.toByteArray()) }?.toSet() ?: emptySet()
    /** Consulta metadati e firma dell’app attualmente installata. */
    @Suppress("DEPRECATION")
    private fun installed() = manager.getPackageInfo(context.packageName, flags())
    /** Verifica il candidato rispetto a package, firma, versione e origine HTTPS dell’installazione. */
    private fun validate(update: AndroidUpdate) {
        val installed = installed()
        update.validate(baseUrl, context.packageName, version(installed), Build.VERSION.SDK_INT, signers(installed))
    }
    /** Apre la connessione OTA con timeout e senza seguire reindirizzamenti automatici. */
    private fun connection(url: String) = openConnection(url).apply {
        instanceFollowRedirects = false; connectTimeout = 10_000; readTimeout = 20_000
        useCaches = false; setRequestProperty("Accept-Encoding", "identity")
    }
    /** Legge il catalogo dall’origine della build e restituisce soltanto un aggiornamento applicabile. */
    suspend fun check(): AndroidUpdate? = withContext(Dispatchers.IO) {
        if (baseUrl.isBlank()) return@withContext null
        val c = connection(baseUrl.trimEnd('/') + "/updates/android/manifest.json")
        try {
            if (c.responseCode == 204) return@withContext null
            check(c.responseCode == 200) { "Catalogo aggiornamenti non disponibile (${c.responseCode})" }
            val bytes = c.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream(); val buffer = ByteArray(4096)
                while (out.size() <= 16_384) {
                    val count = input.read(buffer, 0, minOf(buffer.size, 16_385 - out.size()))
                    if (count < 0) break
                    out.write(buffer, 0, count)
                }
                out.toByteArray()
            }
            check(bytes.size <= 16_384) { "Catalogo troppo grande" }
            val update = decode(bytes.toString(Charsets.UTF_8))
            // The origin may advertise the current release; this is not an available update.
            if (update.packageName == context.packageName && update.versionCode <= version(installed())) return@withContext null
            validate(update)
            update
        } finally { c.disconnect() }
    }
    /** Scarica l’APK controllando condizioni di avvio, lunghezza prevista e integrità prima di renderlo disponibile. */
    suspend fun download(update: AndroidUpdate, mayContinue: () -> Boolean = { true }): File = withContext(Dispatchers.IO) {
        check(mayContinue()) { "Download in attesa: collega l’alimentazione e lascia NON ATTIVO" }
        validate(update)
        val part = File(folder, "download.part")
        val result = File(folder, update.sha256 + ".apk")
        val c = connection(update.downloadUrl)
        try {
            check(c.responseCode == 200) { "Download non disponibile (${c.responseCode})" }
            val declared = c.getHeaderFieldLong("Content-Length", -1)
            check(declared == -1L || declared == update.sizeBytes) { "Dimensione dichiarata non corrispondente" }
            c.inputStream.use { input -> part.outputStream().use { output ->
                val buffer = ByteArray(32 * 1024); var count = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    check(mayContinue()) { "Download sospeso: collega l’alimentazione e lascia NON ATTIVO" }
                    val size = input.read(buffer); if (size < 0) break
                    count += size
                    check(count <= update.sizeBytes) { "APK più grande del previsto" }
                    output.write(buffer, 0, size)
                }
                check(count == update.sizeBytes) { "Download incompleto" }
            } }
            verifyFile(part, update)
            check(part.renameTo(result)) { "Impossibile conservare l’aggiornamento" }
            val metadata = AtomicFile(File(folder, "ready.json"))
            val output = metadata.startWrite()
            try { output.write(encode(update).toByteArray(Charsets.UTF_8)); metadata.finishWrite(output) }
            catch (error: Exception) { metadata.failWrite(output); throw error }
            folder.listFiles()?.filter { it.extension == "apk" && it != result }?.forEach { it.delete() }
            result
        } finally { c.disconnect(); part.delete() }
    }
    /** Riapre un aggiornamento scaricato in precedenza e verifica che manifest e file siano ancora coerenti.
     * Restore only a complete, signed, still-newer APK. Never trust metadata without rechecking bytes. */
    suspend fun cached(): Pair<AndroidUpdate, File>? = withContext(Dispatchers.IO) {
        val metadata = AtomicFile(File(folder, "ready.json"))
        try {
            val bytes = metadata.openRead().use { input ->
                val out=java.io.ByteArrayOutputStream(); val buffer=ByteArray(4096)
                while(out.size()<=16_384) { val n=input.read(buffer,0,minOf(buffer.size,16_385-out.size()));if(n<0)break;out.write(buffer,0,n) }
                out.toByteArray()
            }
            check(bytes.size <= 16_384)
            val update = decode(bytes.toString(Charsets.UTF_8))
            val file = File(folder, update.sha256 + ".apk")
            verifyFile(file, update)
            update to file
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { clear(); null }
    }
    /** Rimuove metadati e file OTA locali quando il candidato non è più utilizzabile. */
    fun clear() {
        folder.listFiles()?.forEach { it.delete() }
    }
    /** Individua il file privato dell’APK tramite il suo hash, indipendentemente dal nome remoto. */
    fun file(update: AndroidUpdate) = File(folder, update.sha256 + ".apk")
    /** Converte i metadati dell’aggiornamento nel JSON salvato accanto al file APK. */
    private fun encode(u: AndroidUpdate) = JSONObject().put("schema_version",u.schemaVersion)
        .put("package_name",u.packageName).put("version_code",u.versionCode).put("version_name",u.versionName)
        .put("min_sdk",u.minSdk).put("size_bytes",u.sizeBytes).put("sha256",u.sha256)
        .put("signer_sha256",u.signerSha256).put("download_url",u.downloadUrl).put("release_notes",u.releaseNotes).toString()
    /** Legge il manifest limitando tipi, dimensioni e valori ammessi nei metadati. */
    private fun decode(text: String): AndroidUpdate {
        val j=JSONObject(text)
        /** Estrae un campo intero obbligatorio dal manifest dell’aggiornamento. */
        fun number(name:String):Long=when(val value=j.get(name)) {
            is Int -> value.toLong(); is Long -> value; else -> error("Campo numerico OTA non valido: $name")
        }
        /** Converte un intero del manifest dopo aver verificato che rientri nell’intervallo previsto. */
        fun small(name:String):Int {val n=number(name);check(n in 0..Int.MAX_VALUE.toLong());return n.toInt()}
        /** Richiede che il campo del manifest contenga una stringa prima di interpretarlo. */
        fun string(name:String)=j.get(name) as? String ?: error("Campo testuale OTA non valido: $name")
        return AndroidUpdate(small("schema_version"),string("package_name"),number("version_code"),string("version_name"),
            small("min_sdk"),number("size_bytes"),string("sha256"),string("signer_sha256"),string("download_url"),string("release_notes"))
    }
    /** Confronta lunghezza, SHA-256, firma e metadati dell’APK con il candidato atteso. */
    @Suppress("DEPRECATION")
    fun verifyFile(file: File, update: AndroidUpdate) {
        validate(update)
        check(file.length() == update.sizeBytes) { "Dimensione APK non corrispondente" }
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> val buffer = ByteArray(32 * 1024); while (true) {
            val size = input.read(buffer); if (size < 0) break; md.update(buffer, 0, size)
        } }
        check(hex(md.digest()) == update.sha256) { "Integrità APK non valida" }
        val info = checkNotNull(manager.getPackageArchiveInfo(file.absolutePath, flags())) { "APK non leggibile" }
        check(info.packageName == context.packageName && version(info) == update.versionCode && info.versionName == update.versionName) { "Identità o versione APK non corrispondente" }
        check(info.applicationInfo?.minSdkVersion == update.minSdk) { "Requisito Android APK non corrispondente" }
        check(signers(info) == signers(installed()) && signers(info) == setOf(update.signerSha256)) { "Firma APK non corrispondente" }
    }
    /** Controlla se Android consente l’installazione di pacchetti da questa app. */
    fun installationAllowed() = manager.canRequestPackageInstalls()
    /** Apre la pagina Android da cui autorizzare l’installazione di pacchetti. */
    fun openInstallationPermission() {
        context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    /** Consegna all’installatore di sistema un URI FileProvider con accesso temporaneo all’APK validato.
     * User initiated only. Android owns the final confirmation and signature verification. */
    fun openInstaller(file: File) {
        check(installationAllowed()) { "Autorizza CamperOk a installare applicazioni" }
        val uri = FileProvider.getUriForFile(context, context.packageName + ".updates", file)
        context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    /** Funzioni e valori condivisi dalle istanze di questo tipo. */
    companion object {
        /** Rappresenta i byte come caratteri esadecimali. */
        private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
        /** Calcola l’impronta per confrontare il contenuto canonico durante una riconsegna. */
        private fun digest(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
    }
}
