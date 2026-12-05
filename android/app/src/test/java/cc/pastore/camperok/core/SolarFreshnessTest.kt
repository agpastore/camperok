package cc.pastore.camperok.core

import org.junit.Assert.*
import org.junit.Test

/** Suite di regressione dedicata a freschezza delle letture BLE. */
class SolarFreshnessTest {
    /** Confronta il risultato osservato con quello atteso per i dati di questo scenario. */
    @Test fun newSamplesBetweenUiTicksRemainVisible() {
        val lastUiTick = 100_000_000_000L
        for (offset in listOf(1L, 120_000_000L, 499_000_000L)) {
            val received = lastUiTick + offset
            // Rendering caused by the BLE callback must use current time, not lastUiTick.
            assertTrue(isSolarSampleFresh(received, received + 1_000_000L))
        }
    }
    /** Verifica la gestione di scadenze, durata e freschezza dei dati e la distinzione fra zero, valore mancante e dato non disponibile. */
    @Test fun missingUpdatesStillExpireAfterThirtySeconds() {
        val received = 100_000_000_000L
        assertTrue(isSolarSampleFresh(received, received + 30_000_000_000L))
        assertFalse(isSolarSampleFresh(received, received + 30_000_000_001L))
        assertFalse(isSolarSampleFresh(received, received + 60_000_000_000L))
    }
    /** Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse. */
    @Test fun futureAndInvalidTimestampsAreNotAccepted() {
        assertFalse(isSolarSampleFresh(100,99))
        assertFalse(isSolarSampleFresh(-1,100))
    }
}
