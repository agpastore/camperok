package cc.pastore.camperok.cloud

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import cc.pastore.camperok.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Salva configurazione cloud e richieste di associazione in file cifrati e sostituiti atomicamente.
 * Credentials and in-flight enrollment survive process death, encrypted by Keystore. */
class CloudConfigStore(private val context: Context) {
    val revision = MutableStateFlow(0L)
    val configured = MutableStateFlow(false)
    private var cached: JSONObject? = null
    /** Individua il file atomico associato alla configurazione richiesta. */
    private fun file(name: String) = AtomicFile(File(context.filesDir, "$name.enc"))
    /** Recupera o crea la chiave custodita in Android Keystore usata dal componente. */
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("camperok.cloud", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("camperok.cloud", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    /** Recupera e decifra l’oggetto JSON contenuto nel file privato indicato. */
    private fun read(name: String): JSONObject? {
        val source=file(name)
        if (!source.baseFile.exists() && !File(source.baseFile.path+".bak").exists()) return null
        val bytes=source.readFully()
        require(bytes.size in 29..32768)
        val cipher=Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,bytes.copyOfRange(0,12)))
        }
        return JSONObject(String(cipher.doFinal(bytes.copyOfRange(12,bytes.size)),Charsets.UTF_8))
    }
    /** Cifra l’oggetto JSON e sostituisce atomicamente il file della configurazione indicata. */
    private fun write(name: String,json:JSONObject) {
        val bytes=json.toString().toByteArray(Charsets.UTF_8);require(bytes.size<=30000)
        val cipher=Cipher.getInstance("AES/GCM/NoPadding").apply {init(Cipher.ENCRYPT_MODE,key())}
        val target=file(name);val stream=target.startWrite()
        try {stream.write(cipher.iv+cipher.doFinal(bytes));target.finishWrite(stream)}
        catch(error:Exception){target.failWrite(stream);throw error}
    }
    /** Recupera la configurazione attiva e importa, se presente e valida, la precedente configurazione locale. */
    @Synchronized fun load(): JSONObject? {
        if(cached==null) {
            cached=read("cloud-config")
            val legacy=File(context.filesDir,"cloud.json")
            if(cached==null && legacy.isFile) {
                val json=JSONObject(legacy.readText());validate(json)
                write("cloud-config",json);cached=read("cloud-config")
            }
            if(cached!=null && legacy.exists()) check(legacy.delete())
            configured.value=cached!=null
        }
        return cached?.let {JSONObject(it.toString())}
    }
    /** Controlla e salva le credenziali cloud, quindi notifica ai client di ricaricarle. */
    @Synchronized fun save(json:JSONObject) {
        validate(json);write("cloud-config",json);cached=JSONObject(json.toString())
        File(context.filesDir,"cloud.json").delete()
        configured.value=true;revision.value++
    }
    /** Legge o aggiorna lo stato cifrato di un’associazione ancora in corso. */
    @Synchronized fun pending(): JSONObject? = read("cloud-enrollment")
    /** Legge o aggiorna lo stato cifrato di un’associazione ancora in corso. */
    @Synchronized fun pending(json:JSONObject?) {if(json==null) file("cloud-enrollment").delete() else write("cloud-enrollment",json)}
    /** Funzioni e valori condivisi dalle istanze di questo tipo. */
    companion object {
        /** Verifica identità, credenziali e URL HTTPS/WSS, con la sola eccezione loopback della build debug. */
        fun validate(json:JSONObject) {
            val device=UUID.fromString(json.getString("device_id")).toString()
            val username=json.getString("username")
            require(username==device || username.matches(Regex("phone-[0-9a-f]{32}")))
            require(json.getString("password").length in 40..128)
            val mqtt=URI(json.getString("url"))
            require(mqtt.userInfo==null && mqtt.query==null && mqtt.fragment==null && !mqtt.host.isNullOrBlank())
            require(mqtt.scheme=="wss" || (BuildConfig.DEBUG && mqtt.scheme=="ws" && mqtt.host=="127.0.0.1"))
            if(json.has("access_token")) {
                require(json.getString("access_token").matches(Regex("[A-Za-z0-9_-]{40,128}")))
                val api=URI(json.getString("access_url"))
                require(api.userInfo==null && api.query==null && api.fragment==null && !api.host.isNullOrBlank())
                require(api.scheme=="https" || (BuildConfig.DEBUG && api.scheme=="http" && api.host=="127.0.0.1"))
            }
        }
    }
}
