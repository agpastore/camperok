package cc.pastore.camperok

import android.content.Context
import android.os.SystemClock
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import cc.pastore.camperok.core.*
import cc.pastore.camperok.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Suite di regressione dedicata a consistenza del repository Room. */
@RunWith(AndroidJUnit4::class)
class GpsWatchRepositoryTest {
    /** Verifica che l’episodio GPS e la coda siano persistiti insieme e che il disarmo remoto chiuda l’episodio senza effetti sonori. */
    @Test fun gpsEpisodeAndOutboxAreAtomicPersistedSilentAndClosedOnRemoteDisarm() = runBlocking {
        val context=ApplicationProvider.getApplicationContext<Context>()
        val db=Room.inMemoryDatabaseBuilder(context,CamperDatabase::class.java).build()
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val sounds=mutableListOf<FeedbackSound>()
        try {
            var repo=CamperRepository(context,db,scope,sounds::add);repo.initialize()
            val dao=db.camperDao();val initial=dao.state()!!
            /** Costruisce il dato di prova usato per riprodurre le condizioni iniziali per consistenza del repository Room. */
            fun command(armed:Boolean,version:Long,revision:Long)=RemoteCommand(UUID.randomUUID().toString(),
                initial.deviceId,UUID.randomUUID().toString(),revision,version,1000,61000,armed)
            repo.applyRemote(command(true,0,1),1000)
            val watch=dao.gpsWatch()!!
            dao.saveGpsWatch(watch.withState(watch.state().copy(startedMs=SystemClock.elapsedRealtime()-301_000)))
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_gps BEFORE INSERT ON outbox WHEN NEW.kind='gps_watch_alarm' BEGIN SELECT RAISE(ABORT, 'test storage failure'); END")
            try {repo.refreshMovementHealth();fail("Expected rollback")}catch(_:android.database.sqlite.SQLiteException){}
            assertNull(dao.gpsWatch()!!.state().episodeId)
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_gps")
            repo.refreshMovementHealth();repo.refreshMovementHealth()
            val episode=dao.gpsWatch()!!.state().episodeId;assertNotNull(episode)
            assertEquals(1,dao.unbatched(false).count{it.kind=="gps_watch_alarm"})
            repo=CamperRepository(context,db,scope,sounds::add);repo.initialize();repo.refreshMovementHealth()
            assertEquals(episode,dao.gpsWatch()!!.state().episodeId)
            val disarm=command(false,1,2);repo.applyRemote(disarm,1000);repo.applyRemote(disarm,1000)
            repo.refreshMovementHealth()
            val events=dao.unbatched(false).filter{it.kind=="gps_watch_alarm"}.map{JSONObject(it.payload).getJSONObject("payload")}
            assertEquals(listOf("started","closed"),events.map{it.getString("phase")})
            assertEquals(setOf(episode),events.map{it.getString("episode_id")}.toSet())
            assertEquals(listOf(FeedbackSound.ARMED,FeedbackSound.DISARMED),sounds)
            val batch=repo.delivery("events")!!;assertEquals(batch.payload,repo.delivery("events")!!.payload)
            repo.receipt(batch.batchId,"event_recorded","");assertEquals(0,dao.queueCount())
        } finally {scope.coroutineContext[Job]!!.cancelAndJoin();db.close()}
    }

    /** Verifica il controllo dei permessi e dell’identità associata all’operazione. */
    @Test fun gpsConfigurationRequiresPinAndDisarmedState()=runBlocking {
        val context=ApplicationProvider.getApplicationContext<Context>()
        val db=Room.inMemoryDatabaseBuilder(context,CamperDatabase::class.java).build()
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        try {
            val repo=CamperRepository(context,db,scope);repo.initialize()
            withTimeout(5000){repo.state.filterNotNull().first()}
            repo.enroll("012345".toCharArray(),null){true}
            val session=checkNotNull(repo.authorize(repo.openPin(Action.SETTINGS),"012345".toCharArray()).session)
            repo.saveGpsWatchConfig(session,GpsWatchConfig(absentSeconds=90,moderateAccuracyM=60,severeAccuracyM=120))
            assertEquals(90,db.camperDao().gpsWatch()!!.absentSeconds)
            assertEquals(60,db.camperDao().gpsWatch()!!.moderateAccuracyM)
            assertEquals(120,db.camperDao().gpsWatch()!!.severeAccuracyM)
            db.camperDao().save(db.camperDao().state()!!.copy(armed=true,version=1))
            try{repo.saveGpsWatchConfig(session,GpsWatchConfig());fail("Armed edit accepted")}catch(_:IllegalStateException){}
            repo.cancelAccess()
            try{repo.saveGpsWatchConfig(session,GpsWatchConfig());fail("Expired PIN accepted")}catch(_:IllegalStateException){}
        } finally {scope.coroutineContext[Job]!!.cancelAndJoin();db.close()}
    }
}
