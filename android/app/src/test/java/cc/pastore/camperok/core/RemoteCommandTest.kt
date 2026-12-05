package cc.pastore.camperok.core

import org.junit.Assert.*
import org.junit.Test

/** Suite di regressione dedicata a comandi remoti. */
class RemoteCommandTest {
    private val command = RemoteCommand("command", "device", "actor", 4, 12, 100_000, 160_000, false)
    /** Verifica la gestione di scadenze, durata e freschezza dei dati e l’applicazione della modifica e i suoi effetti sullo stato successivo. */
    @Test fun delayedDisarmCannotUndoLocalChange() {
        assertEquals("state_conflict", command.rejection(ArmedState(true, 13), 3, 110_000))
        assertEquals("expired", command.rejection(ArmedState(true, 12), 3, 160_000))
        assertEquals("stale_revision", command.rejection(ArmedState(true, 12), 4, 110_000))
        assertNull(command.rejection(ArmedState(true, 12), 3, 110_000))
    }
    /** Verifica la gestione di scadenze, durata e freschezza dei dati. */
    @Test fun clockRequiresFreshCorrelatedServerResponse() {
        val clock = ServerClock()
        assertNull(clock.now(100))
        assertFalse(clock.accept(100_000, 100, 10_101))
        assertNull(clock.now(10_101))
        assertTrue(clock.accept(100_000, 10_000, 10_100))
        assertEquals(100_200L, clock.now(10_200))
        assertNull(clock.now(40_101))
        assertEquals("clock_unavailable", command.rejection(ArmedState(true, 12), 3, clock.now(40_101)))
        clock.clear()
        assertNull(clock.now(10_100))
    }
}
