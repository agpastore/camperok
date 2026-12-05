package cc.pastore.camperok.core

import org.junit.Assert.*
import org.junit.Test

/** Suite di regressione dedicata a acquisizione GPS. */
class TrackingTest {
    /** Confronta il risultato osservato con quello atteso per i dati di questo scenario. */
    @Test fun armedRequestsAreMoreFrequent() {
        val config = TrackingConfig(5_000, 30_000)
        assertEquals(5_000L, config.interval(true))
        assertEquals(30_000L, config.interval(false))
    }
    /** Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse. */
    @Test fun invalidProfilesAreRejected() {
        for ((armed, disarmed) in listOf(0L to 30_000L, 30_000L to 5_000L, 5_000L to 5_000L)) {
            assertThrows(IllegalArgumentException::class.java) { TrackingConfig(armed, disarmed) }
        }
    }
    /** Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata e la compatibilità con versioni, schemi o dati precedenti. */
    @Test fun duplicateDesiredStateDoesNotIncrementVersion() {
        assertEquals(ArmedState(true, 8), transition(ArmedState(true, 8), true, 8))
    }
    /** Verifica la gestione di scadenze, durata e freschezza dei dati. */
    @Test fun staleRemoteOrLocalIntentCannotOverwriteANewerAction() {
        val afterLocal = transition(ArmedState(false, 12), true, 12)
        assertThrows(IllegalArgumentException::class.java) { transition(afterLocal, false, 12) }
        assertEquals(13L, afterLocal.version)
    }
    /** Verifica il comportamento quando l’operazione viene interrotta o disabilitata. */
    @Test fun cancelledHashWorkCannotExecute() {
        val gate = PinGate { 1_000 }
        val request = PinRequest("a", Action.ARM, 2, 20_000)
        gate.open(request)
        gate.cancel()
        assertFalse(gate.consume(request, 2))
    }
    /** Verifica la gestione di scadenze, durata e freschezza dei dati. */
    @Test fun expiryIsCheckedAtCommitAndNotOnlyWhenOpeningKeypad() {
        var now = 100L
        val gate = PinGate { now }
        val request = PinRequest("a", Action.DISARM, 2, 20_000)
        gate.open(request)
        assertTrue(gate.valid(request, 2))
        now = 20_000
        assertFalse(gate.consume(request, 2))
    }
    /** Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse e la compatibilità con versioni, schemi o dati precedenti. */
    @Test fun requestsAreOneUseAndReopeningInvalidatesOldWork() {
        val gate = PinGate { 100 }
        val first = PinRequest("a", Action.ARM, 1, 20_000)
        val second = first.copy(id = "b")
        gate.open(first); gate.open(second)
        assertFalse(gate.consume(first, 1))
        assertTrue(gate.consume(second, 1))
        assertFalse(gate.consume(second, 1))
    }
    /** Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse e l’applicazione della modifica e i suoi effetti sullo stato successivo. */
    @Test fun remoteChangeInvalidatesArmingButNotConfigurationRequest() {
        val gate = PinGate { 100 }
        val arm = PinRequest("a", Action.ARM, 1, 20_000)
        gate.open(arm)
        assertFalse(gate.consume(arm, 2))
        val settings = arm.copy(action = Action.SETTINGS)
        gate.open(settings)
        assertTrue(gate.consume(settings, 2))
    }
    /** Verifica il corretto rispetto dei limiti configurati. */
    @Test fun lockoutGrowsAndRemainsBounded() {
        assertEquals(0L, cooldownMs(4))
        assertEquals(30_000L, cooldownMs(5))
        assertEquals(60_000L, cooldownMs(6))
        assertEquals(900_000L, cooldownMs(20))
    }
}
