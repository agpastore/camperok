package cc.pastore.camperok.cloud

import cc.pastore.camperok.BuildConfig
import cc.pastore.camperok.data.CamperRepository
import cc.pastore.camperok.data.ConfigSession
import com.hivemq.client.mqtt.MqttClient
import com.hivemq.client.mqtt.datatypes.MqttQos
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Espone al pannello codice temporaneo, messaggio e stato di attesa della procedura di associazione. */
data class EnrollmentStatus(val code:String="",val message:String="Genera un codice e autorizzalo dal sito.",val pending:Boolean=false)

/** Coordina l’associazione con approvazione via web e conserva la richiesta per riprenderla dopo un’interruzione. */
class CloudEnrollment(private val repository:CamperRepository,
    private val request:(String,String,JSONObject)->JSONObject = ::enrollmentRequest,
    private val probe:(JSONObject)->Unit = ::probeCredentials) {
    private val mutex=Mutex()
    /** Accede al deposito che conserva configurazione attiva e ticket di associazione pendente. */
    private val store get()=repository.cloudConfig
    val status=MutableStateFlow(EnrollmentStatus())
    /** Usa il server già configurato quando disponibile e l’origine della build come valore iniziale. */
    fun defaultServer():String = runCatching {store.load()?.optString("access_url")?.removeSuffix("/api/v1/device-access")}
        .getOrNull()?.takeIf {it.isNotBlank()} ?: BuildConfig.OTA_BASE_URL

    /** Avvia una richiesta di associazione con nuovo identificativo e segreto dopo il controllo delle condizioni locali. */
    suspend fun begin(server:String,session:ConfigSession?)=withContext(Dispatchers.IO) {
        mutex.withLock {
            repository.authorizeCloudEnrollment(session)
            check(store.pending()==null) {"Completa la richiesta già in corso."}
            val base=server.trim().trimEnd('/');validateEnrollmentServer(base)
            val secret=ByteArray(32).also {SecureRandom().nextBytes(it)}.joinToString("") {"%02x".format(it)}
            val pending=JSONObject().put("server",base).put("request_id",UUID.randomUUID().toString())
                .put("request_secret",secret).put("device_id",checkNotNull(repository.state.value).deviceId)
            store.pending(pending)
            status.value=EnrollmentStatus(message="Richiesta del codice…",pending=true)
        }
    }
    /** Abbandona la procedura locale in corso mantenendo la configurazione cloud già attiva. */
    suspend fun discard(session:ConfigSession?)=withContext(Dispatchers.IO) {
        mutex.withLock {
            repository.authorizeCloudEnrollment(session)
            store.pending(null)
            status.value=EnrollmentStatus(message="Codice scartato. Se già autorizzato, annullalo sul sito prima di generarne un altro.")
        }
    }
    /** Controlla periodicamente lo stato dell’associazione in background mentre il servizio è attivo. */
    suspend fun run() {
        while(currentCoroutineContext().isActive) {
            try {tick()} catch(cancelled:CancellationException){throw cancelled}
            catch(_:Exception){status.value=status.value.copy(message="Collegamento non riuscito. Riprovo automaticamente.",pending=true)}
            delay(3000)
        }
    }
    /** Recupera l’approvazione, prova le credenziali e finalizza l’associazione preservando lo stato in caso di risposta persa. */
    suspend fun tick()=withContext(Dispatchers.IO) {
        mutex.withLock {
            val pending=store.pending() ?: return@withLock
            val code=pending.optString("code")
            status.value=EnrollmentStatus(code,"In attesa dell’autorizzazione sul sito…",true)
            if(repository.state.value?.armed!=false) {
                status.value=status.value.copy(message="Per proseguire lascia il sistema NON ATTIVO.");return@withLock
            }
            val server=pending.getString("server");validateEnrollmentServer(server)
            val body=JSONObject().put("request_id",pending.getString("request_id")).put("request_secret",pending.getString("request_secret"))
            try {
                if(!pending.has("code")) {
                    val result=request(server,"/start",JSONObject(body.toString()).put("device_id",pending.getString("device_id")))
                    pending.put("code",result.getString("code")).put("expires_at",result.getString("expires_at"));store.pending(pending)
                    status.value=EnrollmentStatus(result.getString("code"),"Inserisci questo codice sul sito → Associa o rinnova un telefono. Scade in 15 minuti.",true)
                    return@withLock
                }
                var candidate=pending.optJSONObject("config")
                val result=request(server,"/status",body)
                if(result.getString("status")=="expired") {
                    store.pending(null);status.value=EnrollmentStatus(message="Codice scaduto o annullato. Generane uno nuovo.");return@withLock
                }
                if(result.getString("status")=="completed" && candidate!=null) {
                    store.save(candidate);store.pending(null)
                    status.value=EnrollmentStatus(message="Collegamento cloud completato. Identità, PIN e dati conservati.");return@withLock
                }
                if(candidate==null) {
                    when(result.getString("status")) {
                        "waiting" -> return@withLock
                        "expired" -> {store.pending(null);status.value=EnrollmentStatus(message="Codice scaduto o annullato. Generane uno nuovo.");return@withLock}
                        "approved" -> {
                            candidate=result.getJSONObject("config")
                            CloudConfigStore.validate(candidate)
                            require(candidate.getString("device_id")==pending.getString("device_id"))
                            require(candidate.getString("access_url")==server+"/api/v1/device-access")
                            require(candidate.getString("url")=="wss://"+URI(server).rawAuthority+"/mqtt")
                            pending.put("config",candidate);store.pending(pending)
                        }
                        else -> error("Risposta non valida")
                    }
                }
                val config=checkNotNull(candidate)
                if(!pending.optBoolean("mqtt_verified")) {
                    status.value=status.value.copy(message="Autorizzato. Verifico la nuova connessione MQTT…")
                    probe(config)
                    pending.put("mqtt_verified",true);store.pending(pending)
                }
                if(repository.state.value?.armed!=false)return@withLock
                status.value=status.value.copy(message="Confermo le nuove credenziali…")
                request(server,"/complete",JSONObject(body.toString()).put("access_token",config.getString("access_token")))
                store.save(config);store.pending(null)
                status.value=EnrollmentStatus(message="Collegamento cloud completato. Identità, PIN e dati conservati.")
            } catch(expired:EnrollmentRefused) {
                store.pending(null)
                status.value=EnrollmentStatus(message="Richiesta scaduta o non autorizzata. Genera un nuovo codice.")
            }
        }
    }
}

/** Segnala che il server ha rifiutato la richiesta di associazione. */
internal class EnrollmentRefused:Exception()
/** Accetta un’origine HTTPS senza percorso, credenziali o query e consente HTTP loopback nella build debug. */
internal fun validateEnrollmentServer(server:String) {
    val uri=URI(server)
    require((uri.scheme=="https" || (BuildConfig.DEBUG && uri.scheme=="http" && uri.host=="127.0.0.1")) && !uri.host.isNullOrBlank() && uri.userInfo==null && uri.query==null && uri.fragment==null && uri.path.isNullOrEmpty()) {
        "Inserisci l’indirizzo HTTPS del server, senza percorsi aggiuntivi."
    }
}
/** Invia la richiesta JSON all’endpoint di associazione e traduce una risposta di rifiuto in un errore dedicato. */
internal fun enrollmentRequest(server:String,path:String,body:JSONObject):JSONObject {
    validateEnrollmentServer(server)
    val c=URI(server+"/api/v1/enrollment"+path).toURL().openConnection() as HttpURLConnection
    try {
        c.instanceFollowRedirects=false;c.connectTimeout=8000;c.readTimeout=10000;c.useCaches=false
        c.requestMethod="POST";c.doOutput=true;c.setRequestProperty("Content-Type","application/json")
        c.outputStream.use {it.write(body.toString().toByteArray(Charsets.UTF_8))}
        if(c.responseCode==403)throw EnrollmentRefused()
        check(c.responseCode==200)
        val bytes=c.inputStream.use {input->val out=java.io.ByteArrayOutputStream();val buffer=ByteArray(4096)
            while(true){val n=input.read(buffer);if(n<0)break;check(out.size()+n<=16384);out.write(buffer,0,n)};out.toByteArray()}
        return JSONObject(String(bytes,Charsets.UTF_8))
    } finally {c.disconnect()}
}
/** Prova le nuove credenziali MQTT e le sottoscrizioni necessarie prima di confermare l’associazione. */
internal fun probeCredentials(config:JSONObject) {
    val uri=URI(config.getString("url"))
    val client=MqttClient.builder().useMqttVersion5().identifier("probe-"+UUID.randomUUID())
        .serverHost(uri.host).serverPort(if(uri.port>0)uri.port else 443)
        .webSocketConfig().serverPath(uri.path).applyWebSocketConfig().sslWithDefaultConfig().buildAsync()
    try {
        val connack=client.connectWith().cleanStart(true).sessionExpiryInterval(0)
            .simpleAuth().username(config.getString("username")).password(config.getString("password").toByteArray()).applySimpleAuth().send().get(12,TimeUnit.SECONDS)
        check(!connack.reasonCode.isError)
        for(lane in listOf("commands","receipts")) {
            val ack=client.subscribeWith().topicFilter("camperok/v1/devices/"+config.getString("device_id")+"/"+lane)
                .qos(MqttQos.AT_LEAST_ONCE).send().get(8,TimeUnit.SECONDS)
            check(ack.reasonCodes.none {it.isError})
        }
    } finally {runCatching {client.disconnect().get(3,TimeUnit.SECONDS)}}
}
