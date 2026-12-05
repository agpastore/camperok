package cc.pastore.camperok.cloud

import android.content.Context
import android.os.SystemClock
import com.hivemq.client.mqtt.MqttClient
import com.hivemq.client.mqtt.datatypes.MqttQos
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient
import cc.pastore.camperok.BuildConfig
import cc.pastore.camperok.core.RemoteCommand
import cc.pastore.camperok.core.ServerClock
import cc.pastore.camperok.data.CamperRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.time.Instant
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Collega la coda Room al broker MQTT e gestisce stato, ricevute applicative e comandi remoti.
 * Lives with the foreground GPS service. Room owns retries, not the MQTT session. */
class CloudSync(private val context: Context, private val repository: CamperRepository) {
    private val clock = ServerClock()

    /** Si riconnette al server configurato con attese crescenti e interrompe la sessione quando cambiano le credenziali. */
    suspend fun run() {
        var retryMs = 1_000L
        while (currentCoroutineContext().isActive) {
            val configRevision = repository.cloudConfig.revision.value
            val config = runCatching { repository.cloudConfig.load() }.getOrNull()
            if (config == null) {
                repository.cloudStatus.value = "Cloud non configurato"
                delay(5_000)
                continue
            }
            var client: Mqtt5AsyncClient? = null
            try {
                val state = repository.state.filterNotNull().first()
                require(config.getString("device_id") == state.deviceId)
                CloudConfigStore.validate(config)
                val uri = URI(config.getString("url"))
                require(uri.userInfo == null && uri.fragment == null && uri.query == null)
                require(uri.scheme == "wss" || (BuildConfig.DEBUG && uri.scheme == "ws" && uri.host == "127.0.0.1"))
                val builder = MqttClient.builder().useMqttVersion5().identifier(state.deviceId)
                    .serverHost(uri.host).serverPort(if (uri.port > 0) uri.port else if (uri.scheme == "wss") 443 else 80)
                    .webSocketConfig().serverPath(uri.path.ifEmpty { "/mqtt" }).applyWebSocketConfig()
                val transport = if (uri.scheme == "wss") builder.sslWithDefaultConfig() else builder
                client = transport.buildAsync()
                repository.cloudStatus.value = "Connessione MQTT…"
                client.connectWith().cleanStart(true).sessionExpiryInterval(0).keepAlive(30)
                    .simpleAuth().username(config.getString("username")).password(config.getString("password").toByteArray())
                    .applySimpleAuth().send().get(15, TimeUnit.SECONDS)
                retryMs = 1_000
                connected(client, state.deviceId, configRevision)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                repository.cloudStatus.value = "Cloud scollegato · nuovo tentativo"
            } finally {
                clock.clear()
                runCatching { client?.disconnect()?.get(3, TimeUnit.SECONDS) }
            }
            delay(retryMs)
            retryMs = (retryMs * 2).coerceAtMost(30_000)
        }
    }

    /** Gestisce le corsie MQTT, aggiorna il contatto cloud e ritenta le consegne non ancora confermate dall’applicazione server. */
    private suspend fun connected(client: Mqtt5AsyncClient, deviceId: String, configRevision: Long) {
        val prefix = "camperok/v1/devices/$deviceId/"
        val incoming = LinkedBlockingQueue<Pair<String, String>>(128)
        for (lane in listOf("commands", "receipts")) {
            val ack = client.subscribeWith().topicFilter(prefix + lane).qos(MqttQos.AT_LEAST_ONCE)
                .callback { message ->
                    if (!message.isRetain && message.payloadAsBytes.size <= 131072)
                        incoming.offer(lane to String(message.payloadAsBytes, Charsets.UTF_8))
                }.send().get(10, TimeUnit.SECONDS)
            check(ack.reasonCodes.none { it.isError })
        }
        val sessionId = UUID.randomUUID().toString()
        val sessionStartedAt = Instant.now().toString()
        var sequence = 0L
        val probes = mutableMapOf<String, Long>()
        val sent = mutableMapOf<String, Long>()
        val failedDeliveries = mutableSetOf<String>()
        var nextState = 0L
        var reportedVersion = -1L
        var lastServerContact = 0L
        while (currentCoroutineContext().isActive && client.state.isConnected && repository.cloudConfig.revision.value == configRevision) {
            val now = SystemClock.elapsedRealtime()
            val version = repository.state.value?.version ?: -1
            if (now >= nextState || version != reportedVersion) {
                val id = UUID.randomUUID().toString()
                probes.entries.removeAll { now - it.value > 10_000 }
                probes[id] = now
                publish(client, prefix + "state", repository.cloudSnapshot(sessionId, sessionStartedAt, ++sequence, id), 15)
                reportedVersion = version
                nextState = now + 10_000
            }
            repeat(32) {
                val item = incoming.poll() ?: return@repeat
                try {
                    val payload = JSONObject(item.second)
                    require(payload.getInt("schema_version") == 1 && payload.getString("device_id") == deviceId)
                    if (item.first == "receipts") {
                        val id = payload.getString("reference_id")
                        val status = payload.getString("status")
                        if (status == "state_recorded") {
                            val started = probes.remove(id)
                            if (started != null && clock.accept(Instant.parse(payload.getString("server_time")).toEpochMilli(),
                                    started, SystemClock.elapsedRealtime())) lastServerContact = SystemClock.elapsedRealtime()
                        } else {
                            repository.receipt(id, status, payload.optString("reason"))
                            if (status == "retryable_error" && sent.containsKey(id)) failedDeliveries.add(id)
                            if (status in listOf("stored", "event_recorded", "command_result_recorded", "rejected")) {
                                sent.remove(id)
                                failedDeliveries.remove(id)
                            }
                        }
                    } else {
                        repository.applyRemote(parseCommand(payload), clock.now(SystemClock.elapsedRealtime()))
                        nextState = 0
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { repository.cloudStatus.value = "Messaggio cloud non valido · dati conservati" }
            }
            // Gli eventi urgenti viaggiano su una corsia separata, anche se le posizioni restano in attesa di ClickHouse.
            val activeIds = mutableSetOf<String>()
            for (lane in listOf("events", "telemetry")) {
                repository.delivery(lane)?.let { batch ->
                    activeIds.add(batch.batchId)
                    if (now - (sent[batch.batchId] ?: -10_000L) >= 8_000) {
                        publish(client, prefix + lane, batch.payload, 30)
                        sent[batch.batchId] = now
                    }
                }
            }
            for (result in repository.pendingRemoteResults()) {
                activeIds.add(result.commandId)
                if (now - (sent[result.commandId] ?: -10_000L) >= 5_000) {
                    publish(client, prefix + "command-results", result.payload, 30)
                    sent[result.commandId] = now
                }
            }
            sent.keys.retainAll(activeIds)
            failedDeliveries.retainAll(activeIds)
            repository.cloudStatus.value = when {
                lastServerContact == 0L || now - lastServerContact >= 30_000 -> "MQTT connesso · server non confermato"
                failedDeliveries.isNotEmpty() -> "Cloud raggiungibile · salvataggio in attesa"
                else -> "Cloud confermato"
            }
            delay(200)
        }
        repository.cloudStatus.value = "Cloud scollegato · nuovo tentativo"
    }

    /** Pubblica un payload con QoS 1, durata limitata e senza conservarlo sul broker dopo la consegna. */
    private fun publish(client: Mqtt5AsyncClient, topic: String, payload: String, expiry: Long) {
        val result = client.publishWith().topic(topic).payload(payload.toByteArray()).qos(MqttQos.AT_LEAST_ONCE)
            .retain(false).messageExpiryInterval(expiry).send().get(10, TimeUnit.SECONDS)
        if (result.error.isPresent) throw result.error.get()
        // Intentionally no Room deletion here: PUBACK is only transport confirmation.
    }

    /** Convalida tipi, identificativi, revisione e scadenza prima di costruire il comando remoto. */
    private fun parseCommand(json: JSONObject): RemoteCommand {
        require(json.keys().asSequence().toSet() == setOf("schema_version", "command_id", "device_id", "actor_user_id",
            "revision", "expected_state_version", "issued_at", "expires_at", "type", "parameters"))
        require(json.getString("type") == "set_armed")
        val parameters = json.getJSONObject("parameters")
        require(parameters.keys().asSequence().toSet() == setOf("armed") && parameters.get("armed") is Boolean)
        /** Convalida in forma canonica l’identificativo UUID contenuto nel comando. */
        fun id(key: String) = json.getString(key).also { require(UUID.fromString(it).toString() == it) }
        /** Legge i campi numerici del comando senza accettare tipi incompatibili con il contratto. */
        fun number(key: String): Long {
            val value = json.get(key)
            require(value is Long || value is Int)
            return (value as Number).toLong()
        }
        return RemoteCommand(id("command_id"), id("device_id"), id("actor_user_id"), number("revision"),
            number("expected_state_version"), Instant.parse(json.getString("issued_at")).toEpochMilli(),
            Instant.parse(json.getString("expires_at")).toEpochMilli(), parameters.getBoolean("armed"))
    }
}
