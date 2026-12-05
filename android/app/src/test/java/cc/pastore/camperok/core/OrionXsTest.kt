package cc.pastore.camperok.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** Suite di regressione dedicata a telemetria Orion XS. */
class OrionXsTest {
    /** Rappresenta i byte come caratteri esadecimali. */
    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private val key = hex("00112233445566778899aabbccddeeff")
    // Synthetic fixtures encrypted outside the Android decoder with OpenSSL.
    private val charging = hex("1000d2040f123400821b8fd619eebf3f9adf")

    /** Verifica la conservazione dei dati e dello stato già registrati e la corrispondenza tra rappresentazione dei dati e contratto atteso. */
    @Test fun keepsInputAndOutputDistinctAndDecodesSignedCurrents() {
        assertEquals(OrionReading(0x3412, 3, 0, 14.2, 37.6, 13.46, 40.0), OrionXs.decode(charging, key))
        val reverse = hex("1000d2040f123400811b2bd6d4107f3fcf21")
        assertEquals(OrionReading(0x3412, 0, 0, 13.2, -7.5, 14.1, -5.9), OrionXs.decode(reverse, key))
    }

    /** Verifica la distinzione fra zero, valore mancante e dato non disponibile. */
    @Test fun distinguishesUnavailableMeasurementsFromValidZeros() {
        val missing = hex("1000d2040f1234007ee4fcac9e9002c5f521")
        assertEquals(OrionReading(0x3412, null, null, null, null, null, null), OrionXs.decode(missing, key))
        val zero = hex("1000d2040f123400811b03d361effd3a0ade")
        assertEquals(OrionReading(0x3412, 0, 0, 0.0, 0.0, 0.0, 0.0), OrionXs.decode(zero, key))
    }

    /** Confronta il risultato osservato con quello atteso per i dati di questo scenario. */
    @Test fun refusesTruncatedPacketsOtherRecordsAndMismatchedKeyHint() {
        assertNull(OrionXs.decode(charging.copyOf(17), key))
        assertNull(OrionXs.decode(charging.copyOf().apply { this[4] = 0x08 }, key))
        assertThrows(IllegalArgumentException::class.java) {
            OrionXs.decode(charging, key.copyOf().apply { this[0] = 1 })
        }
    }
}
