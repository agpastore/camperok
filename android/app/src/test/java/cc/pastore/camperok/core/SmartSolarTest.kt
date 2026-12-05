package cc.pastore.camperok.core

import org.junit.Assert.*
import org.junit.Test

/** Suite di regressione dedicata a telemetria SmartSolar. */
class SmartSolarTest {
    /** Rappresenta i byte come caratteri esadecimali. */
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val key = hex("00112233445566778899aabbccddeeff")
    // Synthetic protocol fixtures independently encrypted with OpenSSL AES-128-ECB
    // on counter block 2a00 followed by 14 zero bytes. No device credentials.
    private val normal = hex("100082a3012a000079a2a627536b02f241898527")
    /** Verifica la distinzione fra zero, valore mancante e dato non disponibile e la corrispondenza tra rappresentazione dei dati e contratto atteso. */
    @Test fun decodesSolarUnitsAndUnavailableLoad() {
        val r = SmartSolar.decode(normal,key)!!
        assertEquals(41858,r.modelId); assertEquals(42,r.counter)
        assertEquals(3,r.state); assertEquals(0,r.error)
        assertEquals(13.42,r.voltage!!,.00001); assertEquals(8.5,r.chargeCurrent!!,.00001)
        assertEquals(1.23,r.yieldKwh!!,.00001); assertEquals(120,r.pvPower); assertNull(r.loadCurrent)
        assertEquals(r,SmartSolar.decode(normal + byteArrayOf(1,2,3),key))
    }
    /** Verifica la distinzione fra zero, valore mancante e dato non disponibile. */
    @Test fun unavailableIsNotZero() {
        val r = SmartSolar.decode(hex("100082a3012a0000855d675df914860dc67685d9"),key)!!
        assertNull(r.state); assertNull(r.error); assertNull(r.voltage); assertNull(r.chargeCurrent)
        assertNull(r.yieldKwh); assertNull(r.pvPower); assertNull(r.loadCurrent)
    }
    /** Verifica la conservazione dei dati e dello stato già registrati e la distinzione fra zero, valore mancante e dato non disponibile. */
    @Test fun signedAndZeroArePreserved() {
        val r = SmartSolar.decode(hex("100082a3012a00007fa2a0ddf09479f239897a26"),key)!!
        assertEquals(-2.0,r.voltage!!,.00001); assertEquals(-1.0,r.chargeCurrent!!,.00001)
        assertEquals(0.0,r.yieldKwh!!,.00001); assertEquals(0,r.pvPower); assertEquals(0.0,r.loadCurrent!!,.00001)
    }
    /** Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse. */
    @Test fun rejectsTruncatedOtherRecordsAndWrongKeyHint() {
        assertNull(SmartSolar.decode(normal.copyOf(19),key))
        assertNull(SmartSolar.decode(normal.copyOf().apply { this[4]=2 },key))
        assertNull(SmartSolar.decode(normal.copyOf().apply { this[0]=0 },key))
        assertNull(SmartSolar.decode(normal,key.copyOf(15)))
        assertThrows(IllegalArgumentException::class.java) { SmartSolar.decode(normal,key.copyOf().apply { this[0]=1 }) }
    }
}
