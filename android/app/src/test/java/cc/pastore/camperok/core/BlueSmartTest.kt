package cc.pastore.camperok.core

import org.junit.Assert.*
import org.junit.Test

/** Suite di regressione dedicata a misure IP22. */
class BlueSmartTest {
    /** Rappresenta i byte come caratteri esadecimali. */
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val key = hex("00112233445566778899aabbccddeeff")
    // Synthetic packed fields, encrypted independently by OpenSSL, never real device keys.
    private val normal = hex("1000d204082b00009b3a7ffab367aacc122266d9b9")
    /** Verifica la corrispondenza tra rappresentazione dei dati e contratto atteso e il corretto rispetto dei limiti configurati. */
    @Test fun decodesPackedChannelsIncludingCrossByteBoundaries() {
        val r = BlueSmart.decode(normal,key)!!
        assertEquals(1234,r.modelId); assertEquals(43,r.counter)
        assertEquals(3,r.state); assertEquals(0,r.error)
        assertEquals(14.2,r.outputs[0].voltage!!,.00001); assertEquals(12.3,r.outputs[0].current!!,.00001)
        assertEquals(13.1,r.outputs[1].voltage!!,.00001); assertEquals(0.0,r.outputs[1].current!!,.00001)
        assertNull(r.outputs[2].voltage); assertNull(r.outputs[2].current)
        assertEquals(25.0,r.temperature!!,.00001); assertEquals(1.0,r.acCurrent!!,.00001)
        assertEquals(r,BlueSmart.decode(normal + byteArrayOf(1,2,3),key))
    }
    /** Verifica la distinzione fra zero, valore mancante e dato non disponibile. */
    @Test fun unavailableRemainsNull() {
        val r = BlueSmart.decode(hex("1000d204082b000067c50c60438650331222666743"),key)!!
        assertNull(r.state); assertNull(r.error); assertNull(r.temperature); assertNull(r.acCurrent)
        r.outputs.forEach { assertNull(it.voltage); assertNull(it.current) }
    }
    /** Verifica la distinzione fra zero, valore mancante e dato non disponibile e il corretto rispetto dei limiti configurati. */
    @Test fun zeroAndLimitsAreNotConfusedWithSentinels() {
        val r = BlueSmart.decode(hex("1000d204082b0000903df39fbc877033ab58bc9843"),key)!!
        assertEquals(8,r.state); assertEquals(7,r.error)
        assertEquals(0.0,r.outputs[0].voltage!!,.00001); assertEquals(0.0,r.outputs[0].current!!,.00001)
        assertEquals(81.9,r.outputs[1].voltage!!,.00001); assertEquals(204.6,r.outputs[1].current!!,.00001)
        assertEquals(13.5,r.outputs[2].voltage!!,.00001); assertEquals(30.0,r.outputs[2].current!!,.00001)
        assertEquals(-40.0,r.temperature!!,.00001); assertEquals(51.0,r.acCurrent!!,.00001)
    }
    /** Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse. */
    @Test fun rejectsShortPacketsOtherTypesAndWrongKeyHint() {
        for (n in 0..20) assertNull(BlueSmart.decode(normal.copyOf(n),key))
        assertNull(BlueSmart.decode(normal.copyOf().apply { this[4]=1 },key))
        assertNull(BlueSmart.decode(normal.copyOf().apply { this[0]=0 },key))
        assertNull(BlueSmart.decode(normal,key.copyOf(15)))
        assertThrows(IllegalArgumentException::class.java) { BlueSmart.decode(normal,key.copyOf().apply { this[0]=1 }) }
        assertNull(SmartSolar.decode(normal,key))
    }
}
