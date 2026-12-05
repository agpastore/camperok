package cc.pastore.camperok.migration

import android.app.Application
import android.app.Instrumentation
import android.content.ContentValues
import android.content.pm.ApplicationInfo
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.spec.MGF1ParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

/** Supporto temporaneo all’esportazione o importazione dell’identità e dei dati del vecchio package Android.
 *
 * Explicit ADB-only migration, signed with the same debug certificate as both targets.
 * Has no exported Activity, receiver, provider, service or network permission.
 * Never obtains a PIN. Plain verifiers exist only briefly in the target process memory.
 * Remove both helper APKs after use.
 */
class PackageMigration : Instrumentation() {
    private lateinit var action: String
    private val source = "it.camperok.app.debug"
    private val destination = "cc.pastore.camperok"
    private val pinAlias = "camperok.pin.verifiers.v1"
    private val transportAlias = "camperok.package.migration.v1"
    /** Ricava il valore dai dati correnti di questa istanza quando viene letto. */
    private val store get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    /** Ricava il valore dai dati correnti di questa istanza quando viene letto. */
    private val folder get() = File(targetContext.filesDir, "package-migration")
    /** Ricava il valore dai dati correnti di questa istanza quando viene letto. */
    private val oaep get() = OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT)

    /** Inizializza l’instrumentation di migrazione con i parametri della singola operazione. */
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        action = arguments?.getString("action") ?: ""
        start()
    }

    /** Controlla l’inizializzazione dell’app durante l’esecuzione dello strumento di migrazione. */
    // Do not run repository initialization, cloud synchronization or GPS during transfer.
    override fun callApplicationOnCreate(app: Application) = Unit

    /** Sceglie fra preparazione, esportazione e importazione usando gli argomenti forniti dall’operatore. */
    override fun onStart() {
        try {
            check(targetContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
            val count = when (action) {
                "prepare" -> { check(targetContext.packageName == destination); prepare(); 0 }
                "export" -> { check(targetContext.packageName == source); exportCredentials() }
                "import" -> { check(targetContext.packageName == destination); importCredentials() }
                "cleanup" -> {
                    check(targetContext.packageName in setOf(source, destination))
                    folder.deleteRecursively()
                    store.deleteEntry(transportAlias)
                    0
                }
                else -> error("Unsupported action")
            }
            finish(-1, Bundle().apply { putString("migration", "ok"); putInt("credentials", count) })
        } catch (e: Exception) {
            // No credential values, SQL bindings, identifiers or keys in instrumentation output.
            finish(0, Bundle().apply { putString("migration", "failed"); putString("failure_type", e.javaClass.simpleName) })
        }
    }

    /** Predispone il materiale crittografico usato per il passaggio delle credenziali tra installazioni. */
    private fun prepare() {
        check(!targetContext.getDatabasePath("camperok.db").exists())
        check(!store.containsAlias(transportAlias))
        val pair = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore").apply {
            initialize(KeyGenParameterSpec.Builder(transportAlias, KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(2048).setDigests(KeyProperties.DIGEST_SHA256)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP).build())
        }.generateKeyPair()
        check(folder.mkdirs() || folder.isDirectory)
        File(folder, "public.der").writeBytes(pair.public.encoded)
    }

    /** Apre o individua l’archivio Room specifico dell’installazione in migrazione. */
    private fun database(readOnly: Boolean) = SQLiteDatabase.openDatabase(
        targetContext.getDatabasePath("camperok.db").path, null,
        if (readOnly) SQLiteDatabase.OPEN_READONLY else SQLiteDatabase.OPEN_READWRITE,
        { throw IllegalStateException("Invalid archive; migration never deletes database files") })
    /** Serializza il dato nel formato previsto dal destinatario. */
    private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
    /** Interpreta il contenuto ricevuto secondo il formato previsto. */
    private fun decode(value: String) = Base64.decode(value, Base64.NO_WRAP)
    /** Calcola l’impronta per confrontare il contenuto canonico durante una riconsegna. */
    private fun digest(bytes: ByteArray) = encode(MessageDigest.getInstance("SHA-256").digest(bytes))
    /** Legge l’identità del dispositivo da preservare nella nuova installazione. */
    private fun identity(db: SQLiteDatabase): String = db.rawQuery("SELECT deviceId FROM device_state WHERE id=1", null).use {
        check(it.moveToFirst()); digest(it.getString(0).toByteArray())
    }
    /** Legge il verificatore protetto con la chiave Keystore del package di origine. */
    private fun decryptLocal(encrypted: ByteArray, key: SecretKey): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, encrypted.copyOfRange(0, 12)))
            doFinal(encrypted.copyOfRange(12, encrypted.size))
        }
    /** Protegge il verificatore migrato con la chiave disponibile alla nuova installazione. */
    private fun sealLocal(plain: ByteArray, key: SecretKey): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, key)
            iv + doFinal(plain)
        }

    /** Prepara per il nuovo package la copia cifrata dei verificatori locali del telefono. */
    private fun exportCredentials(): Int {
        val publicKey = KeyFactory.getInstance("RSA").generatePublic(
            X509EncodedKeySpec(File(folder, "public.der").readBytes()))
        val pinKey = store.getKey(pinAlias, null) as SecretKey
        val entries = JSONArray()
        database(true).use { db ->
            check(db.version == 5)
            db.rawQuery("SELECT id, salt, encryptedVerifier FROM pin_credentials ORDER BY id", null).use { cursor ->
                while (cursor.moveToNext()) {
                    val encrypted = cursor.getBlob(2)
                    val plain = decryptLocal(encrypted, pinKey)
                    try {
                        check(plain.size == 32)
                        val wrapped = Cipher.getInstance("RSA/ECB/OAEPPadding").run {
                            init(Cipher.ENCRYPT_MODE, publicKey, oaep)
                            doFinal(plain)
                        }
                        entries.put(JSONObject().put("id", cursor.getString(0)).put("wrapped", encode(wrapped))
                            .put("original", digest(cursor.getBlob(1) + encrypted)))
                    } finally { plain.fill(0) }
                }
            }
            check(entries.length() > 0)
            val payload = JSONObject().put("format", 1).put("source", source).put("destination", destination)
                .put("identity", identity(db)).put("credentials", entries)
            File(folder, "credentials.json").writeText(payload.toString())
        }
        return entries.length()
    }

    /** Verifica l’identità attesa e importa i verificatori nel deposito della nuova installazione. */
    private fun importCredentials(): Int {
        val payload = JSONObject(File(folder, "credentials.json").readText())
        check(payload.getInt("format") == 1 && payload.getString("source") == source &&
            payload.getString("destination") == destination)
        val entries = payload.getJSONArray("credentials")
        val privateKey = store.getKey(transportAlias, null) as PrivateKey
        check(!store.containsAlias(pinAlias))
        val pinKey = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(pinAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
        try {
            database(false).use { db ->
                check(db.version == 5 && identity(db) == payload.getString("identity"))
                db.beginTransaction()
                try {
                    val count = db.rawQuery("SELECT COUNT(*) FROM pin_credentials", null).use { it.moveToFirst(); it.getInt(0) }
                    check(count == entries.length())
                    val seen = mutableSetOf<String>()
                    for (i in 0 until entries.length()) {
                        val entry = entries.getJSONObject(i)
                        val id = entry.getString("id")
                        check(seen.add(id))
                        db.rawQuery("SELECT salt, encryptedVerifier FROM pin_credentials WHERE id=?", arrayOf(id)).use {
                            check(it.moveToFirst())
                            check(digest(it.getBlob(0) + it.getBlob(1)) == entry.getString("original"))
                        }
                        val plain = Cipher.getInstance("RSA/ECB/OAEPPadding").run {
                            init(Cipher.DECRYPT_MODE, privateKey, oaep)
                            doFinal(decode(entry.getString("wrapped")))
                        }
                        try {
                            check(plain.size == 32)
                            val sealed = sealLocal(plain, pinKey)
                            val verified = decryptLocal(sealed, pinKey)
                            try { check(MessageDigest.isEqual(plain, verified)) } finally { verified.fill(0) }
                            check(db.update("pin_credentials", ContentValues().apply { put("encryptedVerifier", sealed) },
                                "id=?", arrayOf(id)) == 1)
                        } finally { plain.fill(0) }
                    }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }
        } catch (e: Exception) {
            store.deleteEntry(pinAlias)
            throw e
        }
        folder.deleteRecursively()
        store.deleteEntry(transportAlias)
        return entries.length()
    }
}
