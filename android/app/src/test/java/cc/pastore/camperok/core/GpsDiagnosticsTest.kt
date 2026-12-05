package cc.pastore.camperok.core

import org.junit.Assert.*
import org.junit.Test

/** Suite di regressione dedicata a diagnostica GPS. */
class GpsDiagnosticsTest {
    private val second = 1_000_000_000L

    /** Simula piccoli scostamenti del provider GPS e verifica che i profili da cinque e trenta secondi non perdano un campione su due. */
    @Test fun smallProviderJitterDoesNotHalveFiveOrThirtySecondProfiles() {
        for (interval in listOf(5_000L, 30_000L)) {
            val gate = GpsFixGate(second, interval, 1, 1)
            val period = interval * 1_000_000
            val points = listOf(second, second + period - 1_000_000,
                second + period * 2, second + period * 3 - 1_000_000, second + period * 4)
            points.forEach { assertTrue(gate.accept(it, 8f, true, it + second)) }
            assertEquals(5L, gate.diagnostics.accepted)
            assertEquals(2L, gate.diagnostics.legacyWouldDrop)
        }
    }

    /** Verifica che un fix ricevuto subito e poi dal timer venga conservato una sola volta. */
    @Test fun immediateAndPeriodicCopiesOfTheSameFixAreStoredOnce() {
        val gate = GpsFixGate(second, 5_000, 1, 1)
        assertTrue(gate.accept(2 * second, 8f, true, 3 * second))
        assertFalse(gate.accept(2 * second, 8f, true, 4 * second))
        assertFalse(gate.accept(second, 8f, true, 4 * second))
        assertTrue(gate.accept(7 * second, 8f, true, 8 * second))
        assertEquals(2L, gate.diagnostics.accepted)
        assertEquals(2L, gate.diagnostics.duplicateOrOutOfOrder)
    }

    /** Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse. */
    @Test fun invalidCachedAndFutureFixesCannotReplaceTheCurrentPosition() {
        val gate = GpsFixGate(10 * second, 5_000, 1, 1)
        assertFalse(gate.accept(9 * second, 8f, true, 20 * second))
        for (accuracy in listOf(null, -1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertFalse(gate.accept(11 * second, accuracy, true, 20 * second))
        }
        assertFalse(gate.accept(11 * second, 8f, false, 20 * second))
        assertFalse(gate.accept(21 * second, 8f, true, 20 * second))
        assertTrue(gate.accept(11 * second, 180f, true, 20 * second)) // Poor accuracy is retained in history.
        assertEquals(1L, gate.diagnostics.obsolete)
        assertEquals(6L, gate.diagnostics.invalid)
        assertEquals(1L, gate.diagnostics.accepted)
    }

    /** Verifica la compatibilità con versioni, schemi o dati precedenti. */
    @Test fun aNewProfileDoesNotWaitForTheOldProfilesInterval() {
        val slow = GpsFixGate(second, 30_000, 1, 1)
        assertTrue(slow.accept(2 * second, 8f, true, 2 * second))
        val fast = GpsFixGate(3 * second, 5_000, 2, 1)
        assertFalse(fast.accept(2 * second, 8f, true, 4 * second))
        assertTrue(fast.accept(4 * second, 8f, true, 4 * second))
        assertEquals(0L, fast.diagnostics.legacyWouldDrop)
    }

    /** Verifica le risposte del trasporto e gli esiti prodotti per il chiamante. */
    @Test fun storageOutcomesRemainDistinctFromProviderAcceptance() {
        val gate = GpsFixGate(second, 5_000, 1, 1)
        listOf(2L, 7L, 12L).forEach { assertTrue(gate.accept(it * second, 8f, true, it * second)) }
        gate.recorded(true)
        gate.recorded(false)
        gate.storageFailed()
        assertEquals(3L, gate.diagnostics.accepted)
        assertEquals(1L, gate.diagnostics.stored)
        assertEquals(1L, gate.diagnostics.supersededWrites)
        assertEquals(1L, gate.diagnostics.storageFailures)
    }

    /** Verifica la gestione di scadenze, durata e freschezza dei dati e i limiti di misura e le transizioni ai valori di soglia. */
    @Test fun greenExpiresWithoutANewFixAndLowAccuracyNeverAppearsGreen() {
        assertEquals(GpsQuality.RECENT, gpsQuality(true, true, 15, 20f, 5_000))
        assertEquals(GpsQuality.STALE, gpsQuality(true, true, 16, 8f, 5_000))
        assertEquals(GpsQuality.RECENT, gpsQuality(true, true, 65, 8f, 30_000))
        assertEquals(GpsQuality.STALE, gpsQuality(true, true, 66, 8f, 30_000))
        assertEquals(GpsQuality.IMPRECISE, gpsQuality(true, true, 1, 21f, 5_000))
        assertEquals(GpsQuality.IMPRECISE, gpsQuality(true, true, 1, Float.NaN, 5_000))
        assertEquals(GpsQuality.SEARCHING, gpsQuality(true, true, null, 8f, 5_000))
        assertEquals(GpsQuality.OFF, gpsQuality(false, true, 1, 8f, 5_000))
        assertEquals(GpsQuality.OFF, gpsQuality(true, false, 1, 8f, 5_000))
    }
}
