package cc.pastore.camperok.ble

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import cc.pastore.camperok.BuildConfig
import cc.pastore.camperok.core.BmsProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Rappresenta l’identificativo BLE, la sorgente della telemetria, l’abilitazione e il protocollo BMS attivo. */
data class BmsConfig(val identifier: String, val sourceId: String, val enabled: Boolean, val protocol: BmsProtocol) {
    /** Ricava il nome da cercare tramite BLE quando la configurazione usa un nome e non un indirizzo. */
    val bluetoothName get() = identifier.takeUnless { android.bluetooth.BluetoothAdapter.checkBluetoothAddress(it) }
}

/** Conserva le impostazioni dei profili BMS e il profilo attivo in un file protetto da Android Keystore. */
class BmsConfigStore(private val context: Context) {
    private val kind = "bms"
    private val file = AtomicFile(File(context.filesDir, "$kind-config.enc"))
    val configured = MutableStateFlow(false)
    val revision = MutableStateFlow(0)
    /** Espone alla configurazione il problema rilevato leggendo o decifrando il profilo BMS. */
    var problem: String? = null; private set
    /** Riapre la configurazione persistita alla creazione del gestore. */
    init { load() }
    /** Recupera o crea la chiave custodita in Android Keystore usata dal componente. */
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("camperok.$kind",null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("camperok.$kind",KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    /** Valida l’indirizzo Bluetooth o il nome di annuncio ammesso dal profilo LiTime. */
    private fun normalize(identifier: String, protocol: BmsProtocol): String {
        val value = identifier.trim()
        val raw = value.replace(":", "").replace("-", "")
        if (raw.matches(Regex("[0-9a-fA-F]{12}"))) return raw.uppercase().chunked(2).joinToString(":")
        require(protocol == BmsProtocol.LITIME && value.matches(Regex("(?:L|LT)-[A-Za-z0-9][A-Za-z0-9-]{2,40}"))) {
            "Indirizzo o nome Bluetooth non valido"
        }
        return value
    }
    /** Legge e verifica i campi JSON di un profilo BMS prima di utilizzarlo. */
    private fun parse(json: JSONObject, protocol: BmsProtocol): BmsConfig {
        val source = java.util.UUID.fromString(json.getString("source_id")).toString()
        val identifier = if (json.has("bluetooth_name")) json.getString("bluetooth_name") else json.getString("mac_address")
        return BmsConfig(normalize(identifier, protocol), source, json.optBoolean("enabled",true), protocol)
    }

    /** Aggiorna la configurazione del profilo richiesto e lo seleziona per le letture successive. */
    @Synchronized fun save(address: String, enabled: Boolean, protocol: BmsProtocol = BmsProtocol.JBD) {
        storeProfile(readEncrypted() ?: JSONObject().put("profiles", JSONObject()), address, enabled, protocol)
    }
    /** Sospende o riprende la lettura del profilo corrente conservandone l’identità. */
    @Synchronized fun setEnabled(enabled: Boolean) {
        val config = checkNotNull(load()) { "BMS non configurato" }
        save(config.identifier, enabled, config.protocol)
    }
    /** Salva il profilo nella raccolta mantenendo separate le configurazioni dei diversi protocolli. */
    private fun storeProfile(json: JSONObject, address: String, enabled: Boolean, protocol: BmsProtocol) {
        val profiles = json.getJSONObject("profiles")
        val normalized = normalize(address, protocol)
        val previous = profiles.optJSONObject(protocol.key)?.let { parse(it, protocol) }
        val source = previous?.takeIf { it.identifier == normalized }?.sourceId ?: java.util.UUID.randomUUID().toString()
        val field = if (android.bluetooth.BluetoothAdapter.checkBluetoothAddress(normalized)) "mac_address" else "bluetooth_name"
        profiles.put(protocol.key, JSONObject().put(field, normalized).put("enabled", enabled).put("source_id", source))
        json.put("active", protocol.key)
        write(json)
        revision.value++
    }
    /** Scrive atomicamente il profilo cifrato senza esporre il JSON in chiaro su disco. */
    private fun write(json: JSONObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE,key()) }
        val stream = file.startWrite()
        try { stream.write(cipher.iv + cipher.doFinal(json.toString().toByteArray())); file.finishWrite(stream) }
        catch (e: Exception) { file.failWrite(stream); throw e }
        configured.value = true; problem = null
    }
    /** Recupera le impostazioni del protocollo richiesto per precompilare la schermata. */
    @Synchronized fun profile(protocol: BmsProtocol): BmsConfig? = readEncrypted()
        ?.getJSONObject("profiles")?.optJSONObject(protocol.key)?.let { parse(it, protocol) }

    /** Recupera il profilo BMS attivo e aggiorna lo stato osservabile dal lettore. */
    @Synchronized fun load(): BmsConfig? = try {
        var saved = readEncrypted()
        val imported = File(context.filesDir,"$kind-import.json")
        if (BuildConfig.DEBUG && imported.isFile) {
            val json = JSONObject(imported.readText())
            saved = saved ?: JSONObject().put("profiles", JSONObject())
            val protocol = BmsProtocol.fromKey(json.optString("protocol", BmsProtocol.JBD.key))
            val identifier = if (json.has("bluetooth_name")) json.getString("bluetooth_name") else json.getString("mac_address")
            storeProfile(saved, identifier, json.optBoolean("enabled", true), protocol)
            check(imported.delete())
        }
        saved?.let {
            val protocol = BmsProtocol.fromKey(it.getString("active"))
            parse(it.getJSONObject("profiles").getJSONObject(protocol.key), protocol)
        }.also { configured.value = it != null; problem = null }
    } catch (_: Exception) { problem = "Configurazione BMS non leggibile"; configured.value = false; null }
    /** Legge il file protetto e lo decifra prima di interpretare i dati. */
    private fun readEncrypted(): JSONObject? {
        if (!file.baseFile.exists() && !File(file.baseFile.path+".bak").exists()) return null
        val bytes = file.readFully()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,bytes.copyOfRange(0,12)))
        }
        val json = JSONObject(String(cipher.doFinal(bytes.copyOfRange(12,bytes.size))))
        return if (json.has("profiles")) json else JSONObject()
            .put("active", BmsProtocol.JBD.key).put("profiles", JSONObject().put(BmsProtocol.JBD.key, json))
    }

}
