package cc.pastore.camperok.core

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import javax.crypto.spec.IvParameterSpec

/** Misure decodificate del regolatore solare con stato, potenza e contatori disponibili. */
data class SolarReading(val modelId: Int, val counter: Int, val state: Int?, val error: Int?,
    val voltage: Double?, val chargeCurrent: Double?, val yieldKwh: Double?, val pvPower: Int?, val loadCurrent: Double?)

/** Decodifica gli annunci cifrati Victron del regolatore solare e distingue misure e valori indisponibili. */
object SmartSolar {
    /** Identificativo previsto dal protocollo o dalla risorsa Android. */
    const val COMPANY = 0x02e1
    /** Valida tipo e chiave dell’annuncio e converte i campi solari in misure utilizzabili. */
    // Manufacturer data excludes the two-byte Bluetooth company identifier.
    fun decode(data: ByteArray, key: ByteArray): SolarReading? {
        if (key.size != 16 || data.size < 20 || data[0].toInt() and 255 != 0x10 || data[4].toInt() and 255 != 1) return null
        require(data[7] == key[0]) { "Chiave lettura istantanea non corrispondente" }
        val iv = ByteArray(16); iv[0] = data[5]; iv[1] = data[6]
        // All Solar Charger fields fit in the first CTR block. Ignore future extensions.
        // Only one partial block is decoded: CTR counter increment endianness
        // cannot differ within it (Victron uses a little-endian counter).
        val p = Cipher.getInstance("AES/CTR/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            doFinal(data.copyOfRange(8,20))
        }
        /** Legge il byte come intero senza segno. */
        fun u8(i: Int) = p[i].toInt() and 255
        /** Legge come intero senza segno il campo a 16 bit del payload. */
        fun u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
        /** Interpreta il valore binario preservandone il segno. */
        fun signed(i: Int, scale: Double) = u16(i).takeUnless { it == 0x7fff }?.toShort()?.toDouble()?.times(scale)
        return SolarReading((data[2].toInt() and 255) or ((data[3].toInt() and 255) shl 8),
            (data[5].toInt() and 255) or ((data[6].toInt() and 255) shl 8),
            u8(0).takeUnless { it == 255 },u8(1).takeUnless { it == 255 },signed(2,.01),signed(4,.1),
            u16(6).takeUnless { it == 65535 }?.times(.01),u16(8).takeUnless { it == 65535 },
            (u16(10) and 511).takeUnless { it == 511 }?.times(.1))
    }
    /** Traduce il codice di stato del dispositivo nell’etichetta mostrata nella dashboard. */
    fun stateLabel(value: Int?) = when(value) {
        null -> "Stato non disponibile"; 0 -> "Spento"; 2 -> "Errore"; 3 -> "Bulk"; 4 -> "Assorbimento"
        5 -> "Mantenimento"; 6 -> "Storage"; 7 -> "Equalizzazione"; 245 -> "Avvio"; 252 -> "Controllo esterno"
        else -> "Stato $value"
    }
}
