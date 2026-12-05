package cc.pastore.camperok.core

import org.junit.Assert.*
import org.junit.Test

/** Suite di regressione dedicata a alimentazione del telefono. */
class PhonePowerAlarmTest {
    /** Ricava il valore da usare nel passaggio successivo del flusso per alimentazione del telefono. */
    private fun step(s: PhonePowerState = PhonePowerState(), time: Long = 0, powered: Boolean? = false,
        percent: Int? = 80, armed: Boolean = true, version: Long = 1, boot: Int = 1, threshold: Int = 20) =
        PhonePowerAlarm.step(s, PhonePowerSample(powered, percent), armed, version, threshold, boot, time) { "episode-$time" }
    /** Confronta il risultato osservato con quello atteso per i dati di questo scenario. */
    @Test fun requiresMoreThanThirtyContinuousSeconds() {
        val start = step().state
        assertTrue(step(start,30_000).events.isEmpty())
        val loss = step(start,30_001)
        assertEquals(listOf(PhonePowerEvent.LOST),loss.events)
        assertTrue(step(loss.state,60_000).events.isEmpty())
    }
    /** Verifica le transizioni in caso di interruzione e successiva ripresa del collegamento. */
    @Test fun briefDisconnectsDoNotAccumulate() {
        val start=step().state
        val restored=step(start,29_000,true)
        assertTrue(restored.events.isEmpty())
        val again=step(restored.state,30_000).state
        assertTrue(step(again,59_999).events.isEmpty())
        assertEquals(listOf(PhonePowerEvent.LOST),step(again,60_001).events)
    }
    /** Confronta il risultato osservato con quello atteso per i dati di questo scenario. */
    @Test fun fullButPluggedDoesNotAlarmAndUnarmedDoesNotStartTimer() {
        assertNull(step(powered=true,percent=100).state.pendingSinceMs)
        assertNull(step(armed=false,version=0).state.pendingSinceMs)
        val pending=step().state
        assertNull(step(pending,20_000,armed=false,version=2).state.pendingSinceMs)
    }
    /** Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata e i limiti di misura e le transizioni ai valori di soglia. */
    @Test fun lowBatteryOnlyBelowThresholdAfterLossOncePerInterruption() {
        val first=step(percent=19).state
        val loss=step(first,30_001,percent=20)
        assertEquals(listOf(PhonePowerEvent.LOST),loss.events)
        val low=step(loss.state,31_000,percent=19)
        assertEquals(listOf(PhonePowerEvent.BATTERY_LOW),low.events)
        assertTrue(step(low.state,32_000,percent=5).events.isEmpty())
        assertTrue(step(low.state,33_000,percent=90).events.isEmpty())
        val recovered=step(low.state,34_000,true)
        assertEquals(listOf(PhonePowerEvent.RESTORED),recovered.events)
        val next=step(recovered.state,35_000,percent=5).state
        assertEquals(listOf(PhonePowerEvent.LOST,PhonePowerEvent.BATTERY_LOW),step(next,65_001,percent=5).events)
    }
    /** Verifica le transizioni in caso di interruzione e successiva ripresa del collegamento. */
    @Test fun powerRecoveryIsRecordedAfterDisarmButNoNewLowAlarm() {
        val loss=step(step().state,30_001).state
        val disarmed=step(loss,40_000,percent=1,armed=false,version=2)
        assertTrue(disarmed.events.isEmpty());assertTrue(disarmed.state.lossReported)
        assertEquals(listOf(PhonePowerEvent.RESTORED),step(disarmed.state,50_000,true,armed=false,version=2).events)
    }
    /** Verifica la conservazione dei dati e dello stato già registrati e il ripristino dello stato dopo riavvio o ricreazione. */
    @Test fun processRestartPreservesEpisodeButRebootResetsUnconfirmedTimer() {
        val start=step().state
        assertEquals(listOf(PhonePowerEvent.LOST),step(start,50_000).events)
        val reboot=step(start,100,boot=2)
        assertTrue(reboot.events.isEmpty());assertEquals(100L,reboot.state.pendingSinceMs)
        val loss=step(start,30_001).state
        assertTrue(step(loss,100,boot=2).events.isEmpty())
        assertEquals(listOf(PhonePowerEvent.RESTORED),step(loss,100,true,boot=2).events)
    }
    /** Confronta il risultato osservato con quello atteso per i dati di questo scenario. */
    @Test fun unknownSupplyBreaksUnconfirmedIntervalAndUnknownPercentDoesNotInventLowBattery() {
        val unknown=step(step().state,29_000,powered=null)
        assertNull(unknown.state.pendingSinceMs)
        val start=step(unknown.state,30_000,percent=null).state
        assertEquals(listOf(PhonePowerEvent.LOST),step(start,61_000,percent=null).events)
    }
    /** Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata e i limiti di misura e le transizioni ai valori di soglia. */
    @Test fun rearmingStartsNewPendingWindowAndNewThresholdCanTriggerOnce() {
        val start=step().state
        assertTrue(step(start,35_000,version=3).events.isEmpty())
        val loss=step(start,30_001).state
        val low=step(loss,40_000,percent=40,threshold=50)
        assertEquals(listOf(PhonePowerEvent.BATTERY_LOW),low.events)
        assertTrue(step(low.state,41_000,percent=40,threshold=90).events.isEmpty())
    }
}
