package cc.pastore.camperok.cloud

import android.content.Context
import cc.pastore.camperok.BuildConfig
import cc.pastore.camperok.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

/** Scambia con il server le revisioni dei PIN e conferma quali abilitazioni sono già applicate sul telefono.
 * HTTPS authenticates the phone separately from MQTT. PINs/verifiers are never uploaded. */
class AccessSync(private val context: Context, private val repository: CamperRepository) {
    private val mutex = Mutex()
    /** Esegue una richiesta HTTPS con le credenziali del dispositivo e limita le dimensioni della risposta. */
    private suspend fun request(path: String, body: JSONObject? = null): JSONObject {
        val config = checkNotNull(repository.cloudConfig.load())
        val device = repository.state.filterNotNull().first().deviceId
        require(config.getString("device_id") == device)
        val base = URI(config.getString("access_url"))
        require(base.userInfo == null && base.query == null && base.fragment == null)
        require(base.scheme == "https" || (BuildConfig.DEBUG && base.scheme == "http" && base.host == "127.0.0.1"))
        val token = config.getString("access_token")
        require(token.length in 40..128 && token.all { it.code in 33..126 })
        val url = URI(base.toString().trimEnd('/') + path).toURL()
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 5000
            connection.readTimeout = 5000
            connection.useCaches = false
            connection.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            check(connection.responseCode == 200) { if (path == "/activate") "Codice non valido, scaduto o troppi tentativi. Attendi e riprova." else "Sincronizzazione accessi non disponibile" }
            val bytes = connection.inputStream.use { it.readBytesLimited(32768) }
            return JSONObject(String(bytes, Charsets.UTF_8))
        } finally { connection.disconnect() }
    }

    /** Legge il flusso fino al limite dichiarato e interrompe l’elaborazione se il contenuto è troppo grande. */
    private fun java.io.InputStream.readBytesLimited(max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            val n = read(buffer)
            if (n < 0) break
            check(out.size() + n <= max)
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    /** Recupera la revisione corrente delle abilitazioni PIN dal server associato. */
    private suspend fun fetchPolicy() {
        val payload = request("/policy")
        require(payload.getInt("schema_version") == 1 && payload.getString("offline_mode") == "until_sync")
        val rows = payload.getJSONArray("grants")
        require(rows.length() <= 20)
        val grants = (0 until rows.length()).map { i ->
            val row = rows.getJSONObject(i)
            AccessGrant(java.util.UUID.fromString(row.getString("id")).toString(),
                java.util.UUID.fromString(row.getString("user_id")).toString(), row.getString("label").also { require(it.length <= 320) })
        }.sortedBy { it.id }
        val normalized = JSONArray().also { array -> grants.forEach { array.put(JSONArray(listOf(it.id, it.userId, it.label))) } }.toString()
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray()).joinToString("") { "%02x".format(it) }
        repository.applyAccessPolicy(payload.getString("device_id"), payload.getLong("revision"), grants, fingerprint)
    }

    /** Applica la policy di accesso al telefono e conferma al server la revisione e le credenziali installate. */
    suspend fun syncOnce() = withContext(Dispatchers.IO) {
        mutex.withLock {
            fetchPolicy()
            val (revision, installed) = repository.installedAccess()
            request("/ack", JSONObject().put("revision", revision).put("installed", JSONArray(installed)))
            repository.accessStatus.value = "Accessi sincronizzati · validi anche offline"
        }
    }

    /** Riscatta il codice breve associato al PIN tramite l’API di accesso del dispositivo. */
    suspend fun activate(code: String, requestId: String): EnrollmentPermit = withContext(Dispatchers.IO) {
        mutex.withLock {
            val result = request("/activate", JSONObject().put("code", code).put("request_id", requestId))
            fetchPolicy()
            repository.allowEnrollment(result.getString("grant_id"), result.getString("user_id"))
        }
    }

    /** Sincronizza le abilitazioni a intervalli regolari e riprova dopo errori di rete. */
    suspend fun run() {
        while (currentCoroutineContext().isActive) {
            try {
                val config = repository.cloudConfig.load()
                if (config?.has("access_token") == true) syncOnce()
                else repository.accessStatus.value = "Accessi cloud non configurati"
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { repository.accessStatus.value = "Accessi non sincronizzati · PIN salvati validi offline" }
            delay(15_000)
        }
    }
}
