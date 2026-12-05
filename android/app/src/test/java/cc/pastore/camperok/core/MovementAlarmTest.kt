package cc.pastore.camperok.core

import org.junit.Assert.*
import org.junit.Test

/** Suite di regressione dedicata a allarme spostamento. */
class MovementAlarmTest {
    private val config = MovementConfig()
    /** Costruisce il dato di prova usato per riprodurre le condizioni iniziali per allarme spostamento. */
    private fun fix(t: Long, northM: Double = 0.0, accuracy: Double = 8.0) = MovementFix(northM / 111_194.9266, 0.0, accuracy, t)
    /** Costruisce il dato di prova usato per riprodurre le condizioni iniziali per allarme spostamento. */
    private fun start() = MovementAlarm.start(1, "episode", "boot", 0)
    /** Controlla se il valore ricevuto può aggiornare lo stato corrente per allarme spostamento. */
    private fun accept(s: MovementState, t: Long, north: Double = 0.0, accuracy: Double = 8.0) =
        MovementAlarm.accept(s, config, fix(t, north, accuracy), t)
    /** Costruisce il dato di prova usato per riprodurre le condizioni iniziali per allarme spostamento. */
    private fun ready(): MovementState = listOf(0L, 5_000L, 10_000L).fold(start()) { s, t -> accept(s, t) }

    /** Verifica la gestione di scadenze, durata e freschezza dei dati e i limiti di misura e le transizioni ai valori di soglia. */
    @Test fun referenceRequiresThreeStableFreshFixesSpanningTenSeconds() {
        var s = accept(start(), 0)
        s = accept(s, 1_000)
        s = accept(s, 2_000)
        assertNull(s.reference)
        s = accept(s, 10_000)
        assertEquals(MovementPhase.READY, s.phase)
        assertEquals(0L, s.reference!!.elapsedMs)
    }
    /** Confronta il risultato osservato con quello atteso per i dati di questo scenario. */
    @Test fun movingDuringAcquisitionNeverCreatesAReference() {
        var s = start()
        repeat(20) { s = accept(s, it * 5_000L, it * 20.0) }
        assertNull(s.reference)
    }
    /** Verifica i limiti di misura e le transizioni ai valori di soglia. */
    @Test fun jitterAndUncertaintyMarginDoNotStartAlarm() {
        var s = ready()
        for (i in 1..30) s = accept(s, 10_000L + i * 5_000L, if (i % 2 == 0) 65.0 else -2.0)
        assertEquals(MovementPhase.READY, s.phase)
        assertEquals(0.0, s.reference!!.latitude, 0.0)
    }
    /** Confronta il risultato osservato con quello atteso per i dati di questo scenario. */
    @Test fun departureRequiresConsecutiveConfirmationsAndLatchesUntilDisarm() {
        var s = accept(ready(), 15_000, 90.0)
        assertEquals(MovementPhase.CONFIRMING, s.phase)
        s = accept(s, 20_000, 95.0)
        assertEquals(MovementPhase.CONFIRMING, s.phase)
        s = accept(s, 25_000, 100.0)
        assertEquals(MovementPhase.ALARM, s.phase)
        assertEquals(s, accept(s, 30_000, 0.0))
        assertEquals(s, MovementAlarm.tick(s, 999_999, false))
    }
    /** Verifica il comportamento quando l’operazione viene interrotta o disabilitata. */
    @Test fun singleSpikeAndReturnClearConfirmation() {
        val s = accept(accept(ready(), 15_000, 100.0), 20_000)
        assertEquals(MovementPhase.READY, s.phase)
        assertEquals(1, accept(s, 25_000, 100.0).count)
    }
    /** Verifica i limiti di misura e le transizioni ai valori di soglia. */
    @Test fun PoorAccuracyAndGapsResetConfirmationWithoutMovingReference() {
        val s = accept(ready(), 15_000, 100.0)
        val degraded = accept(s, 20_000, 100.0, 80.0)
        assertEquals(MovementPhase.DEGRADED, degraded.phase)
        assertEquals(s.reference, degraded.reference)
        assertEquals(1, accept(degraded, 25_000, 100.0).count)
        assertEquals(1, accept(s, 40_000, 100.0).count)
        assertEquals(MovementPhase.DEGRADED, MovementAlarm.tick(s, 31_000, true).phase)
    }
    /** Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata e il comportamento quando l’operazione viene interrotta o disabilitata. */
    @Test fun duplicateAndOutOfOrderCannotConfirmOrClear() {
        val s = accept(ready(), 15_000, 100.0)
        assertEquals(s, accept(s, 15_000, 0.0))
        assertEquals(s, accept(s, 14_000, 0.0))
    }
    /** Verifica la gestione di scadenze, durata e freschezza dei dati e il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse. */
    @Test fun staleFuturePreArmAndInvalidFixesNeverAcquire() {
        val s = MovementAlarm.start(1, "e", "b", 10_000)
        assertEquals(s, MovementAlarm.accept(s, config, fix(9_999), 10_000))
        for (f in listOf(fix(10_000), fix(50_000), fix(30_000, accuracy = 0.0),
            fix(30_000, accuracy = Double.NaN), fix(30_000).copy(latitude = 91.0))) {
            assertNull(MovementAlarm.accept(s, config, f, 30_000).reference)
            assertEquals(0, MovementAlarm.accept(s, config, f, 30_000).count)
        }
    }
    /** Verifica la conservazione dei dati e dello stato già registrati e il ripristino dello stato dopo riavvio o ricreazione. */
    @Test fun rebootRetainsReferenceAndAlarmButNeverCarriesConfirmation() {
        val s = accept(ready(), 15_000, 100.0)
        val reboot = MovementAlarm.reboot(s, "newboot", 100)
        assertEquals(s.reference, reboot.reference)
        assertEquals(MovementPhase.DEGRADED, reboot.phase)
        assertEquals(0, reboot.count)
        assertEquals(1, accept(reboot, 200, 100.0).count)
        val alarm = accept(accept(s, 20_000, 100.0), 25_000, 100.0)
        assertEquals(MovementPhase.ALARM, MovementAlarm.reboot(alarm, "newboot", 100).phase)
    }
    /** Verifica i limiti di misura e le transizioni ai valori di soglia. */
    @Test fun tenMetreRadiusRequiresFiveMetreAccuracy() {
        val small = MovementConfig(10)
        assertEquals(0, MovementAlarm.accept(start(), small, fix(0, accuracy = 8.0), 0).count)
        assertEquals(1, MovementAlarm.accept(start(), small, fix(0, accuracy = 4.0), 0).count)
    }
    /** Verifica i limiti di misura e le transizioni ai valori di soglia e il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse. */
    @Test fun inactiveNeverAlarmsAndInvalidRadiusIsRejected() {
        assertEquals(MovementState(), accept(MovementState(), 100, 500.0))
        for (r in listOf(0, 9, 501)) try { MovementConfig(r); fail() } catch (_: IllegalArgumentException) { }
    }
}
