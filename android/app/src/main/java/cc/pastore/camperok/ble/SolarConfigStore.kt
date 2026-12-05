package cc.pastore.camperok.ble

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import cc.pastore.camperok.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Contiene indirizzo BLE, chiave Instant Readout e identificativo da usare per la sorgente energetica. */
class SolarConfig(val address: String, val key: ByteArray, val sourceId: String)
/** Conserva una configurazione Instant Readout cifrata per ciascuna categoria Victron. */
class SolarConfigStore(private val context: Context, private val kind: String = "solar", private val label: String = "SmartSolar") {
    /** Rifiuta subito una configurazione che viola i vincoli del modello. */
    init { require(kind in setOf("solar", "charger", "orion")) }
    private val file = AtomicFile(File(context.filesDir, "$kind-config.enc"))
    val configured = MutableStateFlow(false)
    val revision = MutableStateFlow(0)
    /** Espone l’errore osservabile quando il lettore non può aprire o interpretare la configurazione. */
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
    /** Valida indirizzo e chiave di lettura esadecimale prima di ricavare l’identità della sorgente. */
    private fun parse(json: JSONObject): SolarConfig {
        val raw = json.getString("mac_address").replace(":", "").replace("-", "").trim()
        require(raw.matches(Regex("[0-9a-fA-F]{12}"))) { "Indirizzo Bluetooth non valido" }
        val hex = json.getString("advertisement_key").trim()
        require(hex.matches(Regex("[0-9a-fA-F]{32}"))) { "Chiave richiesta: 32 cifre esadecimali" }
        val source = java.util.UUID.fromString(json.getString("source_id")).toString()
        return SolarConfig(raw.uppercase().chunked(2).joinToString(":"),hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray(),source)
    }
    /** Cifra e salva la configurazione Victron, poi segnala allo scanner che deve rileggerla. */
    @Synchronized fun save(address: String, secret: String) {
        val previous = load()
        val normalized = address.replace(":", "").replace("-", "").trim().uppercase()
        val source = previous?.takeIf { it.address.replace(":", "") == normalized }?.sourceId ?: java.util.UUID.randomUUID().toString()
        val json = JSONObject().put("mac_address",address).put("advertisement_key",secret).put("source_id",source)
        write(json); revision.value++
    }
    /** Scrive la configurazione Instant Readout in un file atomico protetto dalla chiave Android. */
    private fun write(json: JSONObject) {
        parse(json)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE,key()) }
        val stream = file.startWrite()
        try { stream.write(cipher.iv + cipher.doFinal(json.toString().toByteArray())); file.finishWrite(stream) }
        catch (e: Exception) { file.failWrite(stream); throw e }
        configured.value = true; problem = null
    }
    /** Rilegge il profilo Victron ed espone l’esito di caricamento allo scanner e alla schermata impostazioni. */
    @Synchronized fun load(): SolarConfig? = try {
        val imported = File(context.filesDir,"$kind-import.json")
        if (BuildConfig.DEBUG && imported.isFile) {
            val json = JSONObject(imported.readText())
            val old = readEncrypted()
            val normalized = json.getString("mac_address").replace(":", "").replace("-", "").trim().uppercase()
            json.put("source_id",old?.takeIf { it.address.replace(":", "") == normalized }?.sourceId
                ?: java.util.UUID.randomUUID().toString())
            write(json); check(imported.delete())
        }
        readEncrypted().also { configured.value = it != null; problem = null }
    } catch (_: Exception) { problem = "Configurazione $label non leggibile"; configured.value = false; null }
    /** Legge il file protetto e lo decifra prima di interpretare i dati. */
    private fun readEncrypted(): SolarConfig? {
        if (!file.baseFile.exists()) return null
        val bytes = file.readFully()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,bytes.copyOfRange(0,12)))
        }
        return parse(JSONObject(String(cipher.doFinal(bytes.copyOfRange(12,bytes.size)))))
    }

}
