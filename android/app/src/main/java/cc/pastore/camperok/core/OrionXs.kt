package cc.pastore.camperok.core

import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Misure di ingresso e di uscita, stato e contatore dell’annuncio Orion XS. */
data class OrionReading(
    val counter: Int,
    val state: Int?,
    val error: Int?,
    val outputVoltage: Double?,
    val outputCurrent: Double?,
    val inputVoltage: Double?,
    val inputCurrent: Double?,
)

/** Decodifica le misure Instant Readout del convertitore DC-DC Orion XS.
 * Victron Instant Readout record 0x0F. The four measurements fit in the first AES block. */
object OrionXs {
    /** Decifra e ricava le misure del record Instant Readout Orion XS, ignorando record incompatibili. */
    fun decode(data: ByteArray, key: ByteArray): OrionReading? {
        if (key.size != 16 || data.size < 18 || data[0] != 0x10.toByte() || data[4] != 0x0F.toByte()) return null
        require(data[7] == key[0]) { "Chiave lettura istantanea non corrispondente" }
        val iv = ByteArray(16).also { it[0] = data[5]; it[1] = data[6] }
        val payload = Cipher.getInstance("AES/CTR/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            doFinal(data.copyOfRange(8, 18))
        }
        /** Interpreta un valore binario senza estendere il bit di segno. */
        fun unsigned(offset: Int) = payload[offset].toUByte().toInt()
        /** Compone i byte del campo in una parola a 16 bit seguendo l’ordine del protocollo. */
        fun word(offset: Int) = unsigned(offset) or (unsigned(offset + 1) shl 8)
        /** Converte il valore dell’uscita DC-DC rispettando la scala e il valore riservato dal protocollo. */
        fun outputNumber(offset: Int, scale: Double) = word(offset)
            .takeUnless { it == 0x7FFF }?.toShort()?.div(scale)
        return OrionReading(
            counter = data[5].toUByte().toInt() or (data[6].toUByte().toInt() shl 8),
            state = unsigned(0).takeUnless { it == 0xFF },
            error = unsigned(1).takeUnless { it == 0xFF },
            outputVoltage = outputNumber(2, 100.0),
            outputCurrent = outputNumber(4, 10.0),
            inputVoltage = word(6).takeUnless { it == 0xFFFF }?.div(100.0),
            inputCurrent = word(8).takeUnless { it == 0xFFFF }?.toShort()?.div(10.0),
        )
    }

    /** Traduce il codice di stato del dispositivo nell’etichetta mostrata nella dashboard. */
    fun stateLabel(state: Int?) = when (state) {
        242 -> "Carica inversa bloccata"
        243 -> "Carica inversa"
        else -> BlueSmart.stateLabel(state)
    }
}
