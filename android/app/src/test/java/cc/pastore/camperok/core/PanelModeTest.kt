package cc.pastore.camperok.core

import org.junit.Assert.*
import org.junit.Test

/** Suite di regressione dedicata a modalità pannello. */
class PanelModeTest {
    /** Verifica che il pannello consumi tutto il primo gesto per risvegliarsi e passi alla dashboard solo il gesto successivo. */
    @Test fun firstWholeGestureOnlyWakesAndNextGestureReachesDashboard() {
        val idle = PanelIdleController()
        idle.reset(100)
        idle.tick(true, 30_000, 30_099)
        assertFalse(idle.sleeping)
        idle.tick(true, 30_000, 30_100)
        assertTrue(idle.sleeping)
        assertTrue(idle.touch(down = true, finished = false, now = 30_101))
        assertFalse(idle.sleeping)
        idle.tick(true, 30_000, 30_102)
        assertTrue(idle.touch(down = false, finished = false, now = 30_103))
        assertTrue(idle.touch(down = false, finished = true, now = 30_104))
        assertFalse(idle.touch(down = true, finished = false, now = 30_105))
    }
    /** Verifica la gestione di scadenze, durata e freschezza dei dati e lo stato della finestra e la gestione delle interazioni con la dashboard. */
    @Test fun dialogsAndBackgroundPreventSleepAndResetTheTimeout() {
        val idle = PanelIdleController()
        idle.reset(0)
        idle.tick(false, 30_000, 120_000)
        assertFalse(idle.sleeping)
        idle.tick(true, 30_000, 149_999)
        assertFalse(idle.sleeping)
        idle.tick(true, 30_000, 150_000)
        assertTrue(idle.sleeping)
        idle.tick(false, 30_000, 150_001)
        assertFalse(idle.sleeping)
        assertFalse(idle.touch(true, false, 150_002))
    }
    /** Verifica che l’avvio automatico dipenda dalla preferenza, dallo sblocco e dai permessi di posizione richiesti. */
    @Test fun bootRequiresOptInUnlockedStorageAndBothLocationGrants() {
        assertEquals(BootDecision.DISABLED, bootDecision(false, true, true, true))
        assertEquals(BootDecision.LOCKED, bootDecision(true, false, true, true))
        assertEquals(BootDecision.NEED_LOCATION, bootDecision(true, true, false, true))
        assertEquals(BootDecision.NEED_BACKGROUND_LOCATION, bootDecision(true, true, true, false))
        assertEquals(BootDecision.START, bootDecision(true, true, true, true))
    }
}
