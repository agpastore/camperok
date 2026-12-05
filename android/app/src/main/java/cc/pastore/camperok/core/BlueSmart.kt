package cc.pastore.camperok.core

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import javax.crypto.spec.IvParameterSpec

/** Rappresenta le misure elettriche disponibili di una singola uscita del caricabatterie. */
data class ChargerOutput(val voltage: Double?, val current: Double?)
/** Stato e misure del caricabatterie IP22 dopo la decodifica del payload BLE. */
data class ChargerReading(val modelId: Int, val counter: Int, val state: Int?, val error: Int?,
    val outputs: List<ChargerOutput>, val temperature: Double?, val acCurrent: Double?)

/** Interpreta le letture Instant Readout del caricabatterie IP22 e delle relative uscite.
 * Victron AC Charger (0x08), packed LSB-first fields; no connection or writes. */
object BlueSmart {
    /** Verifica l’annuncio IP22 e ricava stato, errore e misure delle uscite decodificate. */
    fun decode(data: ByteArray, key: ByteArray): ChargerReading? {
        if (key.size != 16 || data.size < 21 || data[0].toInt() and 255 != 0x10 || data[4].toInt() and 255 != 8) return null
        require(data[7] == key[0]) { "Chiave lettura istantanea non corrispondente" }
        val iv = ByteArray(16).also { it[0] = data[5]; it[1] = data[6] }
        // All 104 bits fit in the first AES-CTR block. Ignore future extensions.
        val payload = Cipher.getInstance("AES/CTR/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key,"AES"), IvParameterSpec(iv))
            doFinal(data.copyOfRange(8,21))
        }
        /** Estrae un campo di lunghezza variabile dal payload IP22 all’offset richiesto. */
        fun bits(start: Int, size: Int): Int = (0 until size).fold(0) { value, bit ->
            value or (((payload[(start + bit) / 8].toInt() ushr ((start + bit) % 8)) and 1) shl bit)
        }
        /** Traduce il campo di misura IP22 in un valore scalato o mancante secondo il protocollo. */
        fun number(start: Int, size: Int, divisor: Double) = bits(start,size)
            .takeUnless { it == (1 shl size) - 1 }?.div(divisor)
        /** Legge come intero senza segno il campo a 16 bit del payload. */
        fun u16(start: Int) = (data[start].toInt() and 255) or ((data[start + 1].toInt() and 255) shl 8)
        return ChargerReading(u16(2),u16(5),bits(0,8).takeUnless { it == 255 },bits(8,8).takeUnless { it == 255 },
            (0..2).map { ChargerOutput(number(16 + it * 24,13,100.0),number(29 + it * 24,11,10.0)) },
            number(88,7,1.0)?.minus(40.0),number(95,9,10.0))
    }
    /** Traduce il codice di stato del dispositivo nell’etichetta mostrata nella dashboard. */
    fun stateLabel(value: Int?) = when(value) {
        1 -> "Bassa potenza"; 8 -> "Alimentatore"; 9 -> "Inversione polarità"; 11 -> "Ripristino"
        246 -> "Assorbimento ripetuto"; 247 -> "Equalizzazione automatica"; 248 -> "BatterySafe"
        else -> SmartSolar.stateLabel(value)
    }
}
