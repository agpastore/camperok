package cc.pastore.camperok.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec

/** Genera sali, deriva i verificatori PIN e li protegge tramite una chiave custodita in Android Keystore.
 * Local PIN derivation and Keystore sealing. Verifiers never leave this phone. */
class PinCrypto {
    private val alias = "camperok.pin.verifiers.v1"
    /** Recupera o crea la chiave custodita in Android Keystore usata dal componente. */
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    /** Genera il sale casuale associato a una nuova credenziale. */
    fun salt() = ByteArray(16).also { SecureRandom().nextBytes(it) }
    /** Deriva un verificatore dal PIN e dal sale per evitare di conservare il PIN in chiaro. */
    private fun derive(pin: CharArray, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin, salt, 120_000, 256)
        return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
        finally { spec.clearPassword() }
    }
    /** Cifra il verificatore prima di consegnarlo al livello di persistenza. */
    fun seal(pin: CharArray, salt: ByteArray): ByteArray {
        val bytes = derive(pin, salt)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
            cipher.iv + cipher.doFinal(bytes)
        } finally { bytes.fill(0) }
    }
    /** Ricostruisce il verificatore candidato e lo confronta con quello associato alla credenziale locale. */
    fun matches(pin: CharArray, credential: PinCredential): Boolean {
        val bytes = derive(pin, credential.salt)
        val encrypted = credential.encryptedVerifier
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, encrypted.copyOfRange(0, 12)))
        }
        val expected = cipher.doFinal(encrypted.copyOfRange(12, encrypted.size))
        return try { MessageDigest.isEqual(bytes, expected) }
        finally { bytes.fill(0); expected.fill(0) }
    }
}
