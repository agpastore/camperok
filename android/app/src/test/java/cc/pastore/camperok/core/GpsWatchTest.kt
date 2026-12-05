package cc.pastore.camperok.core

import org.junit.Assert.*
import org.junit.Test

/** Suite di regressione dedicata a sorveglianza GPS. */
class GpsWatchTest {
    private val config=GpsWatchConfig()
    /** Esegue il ciclo di lavoro finché il chiamante lo mantiene attivo per sorveglianza GPS. */
    private fun run(s:GpsWatchState,time:Long,fix:Double?=null,armed:Boolean=true,version:Long=1,
        ready:Boolean=true,boot:Int=1,available:Boolean=true,c:GpsWatchConfig=config) = GpsWatch.step(s,c,armed,version,boot,time,
        available,ready,fix?.let { GpsWatchFix(time,it) }) { "episode-$time" }
    /** Costruisce il dato di prova usato per riprodurre le condizioni iniziali per sorveglianza GPS. */
    private fun ready() = run(GpsWatchState(),0,5.0).state

    /** Verifica i limiti di misura e le transizioni ai valori di soglia e la compatibilità con versioni, schemi o dati precedenti. */
    @Test fun defaultsAndThresholdOrdering() {
        assertEquals(50,config.moderateAccuracyM);assertEquals(100,config.severeAccuracyM)
        assertEquals(300,config.degradedSeconds);assertEquals(300,config.recoverySeconds)
        for(pair in listOf(100 to 50,50 to 50,0 to 100,50 to 1001)) {
            try {config.copy(moderateAccuracyM=pair.first,severeAccuracyM=pair.second);fail("Invalid thresholds")}catch(_:IllegalArgumentException){}
        }
    }
    /** Confronta il risultato osservato con quello atteso per i dati di questo scenario. */
    @Test fun disarmedNeverAlertsAndAcquisitionHasSeparateGrace() {
        assertTrue(run(GpsWatchState(),999_000,armed=false,version=0).events.isEmpty())
        var s=run(GpsWatchState(),0,35.0,ready=false).state
        for(t in 10_000L..290_000L step 10_000) {val r=run(s,t,35.0,ready=false);assertTrue(r.events.isEmpty());s=r.state}
        assertEquals("acquisition",run(s,300_000,35.0,ready=false).events.single().reason)
        // Complete loss is severe even before a reference has been acquired.
        assertEquals("absent",run(run(GpsWatchState(),0,ready=false).state,60_000,ready=false).events.single().reason)
    }
    /** Verifica i limiti di misura e le transizioni ai valori di soglia e la compatibilità con versioni, schemi o dati precedenti. */
    @Test fun moderateThresholdIsIndependentOfMovementAndExactBoundaryIsGood() {
        var s=ready()
        for(t in 10_000L..900_000L step 10_000) {val r=run(s,t,50.0);assertTrue(r.events.isEmpty());s=r.state}
        assertEquals(20.0,MovementConfig(50).maxAccuracyM,0.0)
        val custom=config.copy(moderateAccuracyM=75,severeAccuracyM=150)
        assertTrue(run(s,910_000,70.0,c=custom).events.isEmpty())
        assertNull(run(s,910_000,70.0,c=custom).state.badSinceMs)
    }
    /** Verifica i limiti di misura e le transizioni ai valori di soglia e le transizioni in caso di interruzione e successiva ripresa del collegamento. */
    @Test fun moderateNeedsFiveMinutesAndRecoveryNeedsFiveStableMinutes() {
        var s=ready()
        for(t in 10_000L..300_000L step 10_000) {val r=run(s,t,70.0);assertTrue(r.events.isEmpty());s=r.state}
        val alarm=run(s,310_000,70.0);assertEquals("degraded",alarm.events.single().reason)
        assertEquals("moderate",alarm.events.single().severity);s=alarm.state
        for(t in 320_000L..610_000L step 10_000) {val r=run(s,t,40.0);assertTrue(r.events.isEmpty());s=r.state}
        val recovered=run(s,620_000,40.0);assertEquals("restored",recovered.events.single().phase)
        assertNull(recovered.state.episodeId)
    }
    /** Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata. */
    @Test fun severeTakesPriorityAndEscalatesOnceWithinSameEpisode() {
        val fast=config.copy(degradedSeconds=30)
        var s=ready()
        for(t in 10_000L..30_000L step 10_000)s=run(s,t,80.0,c=fast).state
        val moderate=run(s,40_000,80.0,c=fast);s=moderate.state
        assertEquals("moderate",moderate.events.single().severity)
        for(t in 50_000L..160_000L step 10_000){val r=run(s,t,101.0,c=fast);assertTrue(r.events.isEmpty());s=r.state}
        val severe=run(s,170_000,101.0,c=fast)
        assertEquals("escalated",severe.events.single().phase);assertEquals("severe",severe.events.single().reason)
        assertEquals(moderate.state.episodeId,severe.state.episodeId)
        assertTrue(run(severe.state,230_000,c=fast).events.isEmpty()) // absent shares severe episode
        var direct=ready()
        for(t in 10_000L..120_000L step 10_000)direct=run(direct,t,150.0).state
        assertEquals("severe",run(direct,130_000,150.0).events.single().reason)
    }
    /** Verifica il corretto rispetto dei limiti configurati. */
    @Test fun exactSevereBoundaryRemainsModerateAndGoodFixResetsPending() {
        var s=ready()
        for(t in 10_000L..130_000L step 10_000){val r=run(s,t,100.0);assertTrue(r.events.isEmpty());s=r.state}
        assertNull(s.severeSinceMs)
        s=run(s,140_000,5.0).state
        assertNull(s.badSinceMs);assertTrue(run(s,150_000,80.0).events.isEmpty())
    }
    /** Verifica le transizioni in caso di interruzione e successiva ripresa del collegamento. */
    @Test fun singleFixAndShortRecoveryCannotCloseAnEpisode() {
        var s=run(ready(),60_000).state
        s=run(s,65_000,5.0).state
        val gap=run(s,100_000);assertTrue(gap.events.isEmpty());assertNotNull(gap.state.episodeId)
        assertNull(gap.state.stableSinceMs)
    }
    /** Verifica la gestione di scadenze, durata e freschezza dei dati. */
    @Test fun disarmClosesAndRearmStartsFreshSession() {
        val alarm=run(ready(),60_000)
        val closed=run(alarm.state,61_000,armed=false,version=2)
        assertEquals("closed",closed.events.single().phase);assertEquals("disarmed",closed.events.single().reason)
        assertNull(closed.state.episodeId)
        val rearmed=run(closed.state,600_000,version=3,ready=false)
        assertTrue(rearmed.events.isEmpty());assertEquals(600_000L,rearmed.state.startedMs)
    }
    /** Verifica la conservazione dei dati e dello stato già registrati e il ripristino dello stato dopo riavvio o ricreazione. */
    @Test fun rebootRetainsEpisodeButRestartsAllPendingTimers() {
        val alarm=run(ready(),60_000).state
        val reboot=run(alarm,100,boot=2,ready=false)
        assertEquals(alarm.episodeId,reboot.state.episodeId);assertTrue(reboot.events.isEmpty())
        assertNull(reboot.state.severeSinceMs);assertNull(reboot.state.stableSinceMs)
        val pending=run(ready(),20_000,101.0).state
        val restarted=run(pending,100,boot=2,ready=false)
        assertTrue(restarted.events.isEmpty());assertNull(restarted.state.severeSinceMs)
    }
    /** Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata e la gestione di scadenze, durata e freschezza dei dati. */
    @Test fun duplicateFutureStaleInvalidFixesCannotHideLoss() {
        val s=ready()
        for(fix in listOf(GpsWatchFix(0,5.0),GpsWatchFix(60_001,5.0),GpsWatchFix(20_000,5.0),GpsWatchFix(60_000,Double.NaN))) {
            val result=GpsWatch.step(s,config,true,1,1,60_000,true,true,fix){"test"}
            assertEquals("absent",result.events.single().reason)
        }
    }
}
