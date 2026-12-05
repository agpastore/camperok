package cc.pastore.camperok

import android.content.Context
import android.location.Location
import android.os.SystemClock
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import cc.pastore.camperok.core.*
import cc.pastore.camperok.data.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Suite di regressione dedicata a consistenza del repository Room. */
@RunWith(AndroidJUnit4::class)
class MovementRepositoryTest {
    /** Ricrea il repository e verifica che episodio e coda persistano e che il disarmo remoto chiuda l’allarme una sola volta. */
    @Test fun alarmAndOutboxSurviveRecreationAndRemoteDisarmClosesExactlyOnce() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, CamperDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val sounds = mutableListOf<FeedbackSound>()
        try {
            var repo = CamperRepository(context, db, scope, sounds::add)
            repo.initialize()
            val dao = db.camperDao()
            val initial = dao.state()!!
            /** Costruisce il dato di prova usato per riprodurre le condizioni iniziali per consistenza del repository Room. */
            fun command(armed: Boolean, version: Long, revision: Long) = RemoteCommand(UUID.randomUUID().toString(),
                initial.deviceId, UUID.randomUUID().toString(), revision, version, 1000, 61000, armed)
            repo.applyRemote(command(true, 0, 1), 1000)
            val armed = dao.state()!!
            assertEquals(MovementPhase.ACQUIRING, dao.movement()!!.state().phase)
            val now = SystemClock.elapsedRealtime()
            val ready = dao.movement()!!.state().copy(startedMs = now - 30_000, phase = MovementPhase.READY,
                reference = MovementFix(45.0, 9.0, 8.0, now - 20_000), lastMs = now - 15_000, lastGoodMs = now - 15_000)
            dao.saveMovement(dao.movement()!!.withState(ready))
            for (offset in listOf(-10_000L, -5_000L, 0L)) {
                val fix = Location("gps").apply {
                    latitude = 45.001; longitude = 9.0; accuracy = 8f
                    elapsedRealtimeNanos = (now + offset) * 1_000_000
                    time = System.currentTimeMillis() + offset
                }
                if (offset == 0L) {
                    db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_alarm BEFORE INSERT ON outbox WHEN NEW.kind='movement_alarm' BEGIN SELECT RAISE(ABORT, 'test storage failure'); END")
                    try { repo.recordPosition(fix, armed); fail("Expected rollback") } catch (_: android.database.sqlite.SQLiteException) { }
                    assertEquals(MovementPhase.CONFIRMING, dao.movement()!!.state().phase)
                    assertEquals(3, dao.queueCount()) // Arming plus the first two positions only.
                    db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_alarm")
                }
                assertTrue(repo.recordPosition(fix, armed))
            }
            val alarm = dao.movement()!!.state()
            assertEquals(MovementPhase.ALARM, alarm.phase)
            assertEquals(listOf(FeedbackSound.ARMED), sounds) // Never movement audio.
            val batch = repo.delivery("events")!!
            val events = JSONObject(batch.payload).getJSONArray("events")
            assertEquals(2, events.length())
            val movement = (0 until events.length()).map { events.getJSONObject(it) }.single { it.getString("type") == "movement_alarm" }
            assertEquals("started", movement.getJSONObject("payload").getString("phase"))
            assertEquals(batch.payload, repo.delivery("events")!!.payload) // Lost receipt/offline retry.
            repo = CamperRepository(context, db, scope, sounds::add)
            repo.initialize()
            assertEquals(alarm, dao.movement()!!.state())
            val disarm = command(false, 1, 2)
            repo.applyRemote(disarm, 1000)
            repo.applyRemote(disarm, 1000)
            assertEquals(MovementPhase.OFF, dao.movement()!!.state().phase)
            repo.receipt(batch.batchId, "event_recorded", "")
            val closed = JSONObject(repo.delivery("events")!!.payload).getJSONArray("events")
            assertEquals(2, closed.length())
            val ended = (0 until closed.length()).map { closed.getJSONObject(it) }.single { it.getString("type") == "movement_alarm" }.getJSONObject("payload")
            assertEquals("ended", ended.getString("phase"))
            assertEquals(alarm.episodeId, ended.getString("episode_id"))
            assertEquals(listOf(FeedbackSound.ARMED, FeedbackSound.DISARMED), sounds)
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin(); db.close() }
    }
}
