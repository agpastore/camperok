package cc.pastore.camperok

import android.os.SystemClock
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.pastore.camperok.core.*
import cc.pastore.camperok.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Suite di regressione dedicata a consistenza del repository Room. */
@RunWith(AndroidJUnit4::class)
class FeedbackRepositoryTest {
    /** Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata e l’applicazione della modifica e i suoi effetti sullo stato successivo. */
    @Test fun committedLocalAndRemoteChangesSoundOnceAndReplaysStaySilent() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, CamperDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val sounds = mutableListOf<FeedbackSound>()
        try {
            val repo = CamperRepository(context, db, scope, sounds::add)
            repo.initialize()
            withTimeout(5_000) { repo.state.filterNotNull().first() }
            repo.enroll("012345".toCharArray(), null) { true }
            assertNotNull(repo.authorize(repo.openPin(Action.ARM), "654321".toCharArray()).message)
            assertTrue(sounds.isEmpty())
            assertNull(repo.authorize(repo.openPin(Action.ARM), "012345".toCharArray()).message)
            assertEquals(listOf(FeedbackSound.ARMED), sounds)
            val command = RemoteCommand("disarm", db.camperDao().state()!!.deviceId, "actor", 1, 1, 1_000, 61_000, false)
            repo.applyRemote(command, 2_000)
            repo.applyRemote(command, 2_000)
            repo.applyRemote(command.copy(id = "same-state", revision = 2, expectedVersion = 2), 2_000)
            repo.applyRemote(command.copy(id = "conflict", revision = 3, expectedVersion = 1, armed = true), 2_000)
            assertEquals(listOf(FeedbackSound.ARMED, FeedbackSound.DISARMED), sounds)
            CamperRepository(context, db, scope, sounds::add).initialize()
            assertEquals(2, sounds.size)
            // An audio backend failure cannot invalidate a committed remote command.
            val failingAudio = CamperRepository(context, db, scope) { error("Audio unavailable") }
            failingAudio.applyRemote(command.copy(id = "arm", revision = 4, expectedVersion = 2, armed = true), 2_000)
            assertTrue(db.camperDao().state()!!.armed)
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin(); db.close() }
    }

    /** Verifica la conservazione dei dati e dello stato già registrati e il ripristino dello stato dopo riavvio o ricreazione. */
    @Test fun batteryConfigRequiresPinPersistsAndEpisodeSurvivesRestart() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "battery-${java.util.UUID.randomUUID()}.db"
        var db = Room.databaseBuilder(context, CamperDatabase::class.java, name).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val sounds = mutableListOf<FeedbackSound>()
        try {
            val repo = CamperRepository(context, db, scope, sounds::add)
            repo.initialize()
            withTimeout(5_000) { repo.state.filterNotNull().first() }
            repo.enroll("012345".toCharArray(), null) { true }
            val session = checkNotNull(repo.authorize(repo.openPin(Action.SETTINGS), "012345".toCharArray()).session)
            val before = db.camperDao().state()
            val config = BatteryAlarmConfig(BatteryAlarmMode.VOLTAGE, 12_100, 25)
            repo.saveBatteryAlarm(session, config)
            assertEquals(before, db.camperDao().state())
            assertEquals(0, db.camperDao().queueCount())
            var timestamp = SystemClock.elapsedRealtime() - 100
            repo.recordServiceBattery(ServiceBatteryReading(timestamp++, 12.0))
            repo.recordServiceBattery(ServiceBatteryReading(timestamp++, 12.0))
            repo.saveBatteryAlarm(session, config) // Saving the same rule does not clear the latch.
            assertTrue(db.camperDao().batteryAlarm()!!.latched)
            repo.cancelAccess()
            try { repo.saveBatteryAlarm(session, config.copy(mode = BatteryAlarmMode.OFF)); fail("Cancelled session accepted") }
            catch (_: IllegalStateException) { }
            assertEquals(listOf(FeedbackSound.LOW_BATTERY), sounds)
            val observers = scope.coroutineContext[Job]!!.children.toList()
            observers.forEach { it.cancel() }
            observers.joinAll()
            db.close()
            db = Room.databaseBuilder(context, CamperDatabase::class.java, name).build()
            val restarted = CamperRepository(context, db, scope, sounds::add)
            restarted.initialize()
            assertEquals(config, db.camperDao().batteryAlarm()!!.config())
            restarted.recordServiceBattery(ServiceBatteryReading(timestamp++, 12.0))
            restarted.recordServiceBattery(ServiceBatteryReading(timestamp++, null))
            assertEquals(1, sounds.size)
            restarted.recordServiceBattery(ServiceBatteryReading(timestamp++, 12.4))
            restarted.recordServiceBattery(ServiceBatteryReading(timestamp - 2, 11.0)) // Out-of-order sample cannot reopen the episode.
            assertFalse(db.camperDao().batteryAlarm()!!.latched)
            restarted.recordServiceBattery(ServiceBatteryReading(timestamp++, 12.0))
            assertEquals(listOf(FeedbackSound.LOW_BATTERY, FeedbackSound.LOW_BATTERY), sounds)
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin(); db.close(); context.deleteDatabase(name) }
    }
}
