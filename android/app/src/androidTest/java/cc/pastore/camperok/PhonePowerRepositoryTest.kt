package cc.pastore.camperok

import android.content.Context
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

/** Suite di regressione dedicata a alimentazione del telefono. */
@RunWith(AndroidJUnit4::class)
class PhonePowerRepositoryTest {
    /** Verifica la conservazione dei dati e dello stato già registrati e l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata. */
    @Test fun alarmsSurviveRestartAndQueueOfflineWithoutRepeats() = runBlocking {
        val context=ApplicationProvider.getApplicationContext<Context>()
        val db=Room.inMemoryDatabaseBuilder(context,CamperDatabase::class.java).build()
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        try {
            var repo=CamperRepository(context,db,scope);repo.initialize()
            val dao=db.camperDao();val original=checkNotNull(dao.state());dao.save(original.copy(armed=true,version=1))
            repo.recordPhonePower(PhonePowerSample(false,80),0,1)
            repo.recordPhonePower(PhonePowerSample(false,80),30_000,1)
            assertEquals(0,dao.queueCount())
            repo.recordPhonePower(PhonePowerSample(false,80),30_001,1)
            assertEquals(1,dao.queueCount())
            repo=CamperRepository(context,db,scope);repo.initialize()
            repo.recordPhonePower(PhonePowerSample(false,19),50_000,1)
            repo.recordPhonePower(PhonePowerSample(false,1),60_000,1)
            assertEquals(2,dao.queueCount())
            dao.save(checkNotNull(dao.state()).copy(armed=false,version=2))
            repo.recordPhonePower(PhonePowerSample(true,1),100,2)
            assertEquals(3,dao.queueCount())
            val events=dao.unbatched(false).map { JSONObject(it.payload).getJSONObject("payload") }
            assertEquals(setOf("lost","battery_low","restored"),events.map { it.getString("phase") }.toSet())
            assertEquals(1,events.map { it.getString("episode_id") }.toSet().size)
            assertFalse(events.single { it.getString("phase")=="restored" }.getBoolean("armed"))
            assertTrue(dao.unbatched(true).isEmpty());assertFalse(checkNotNull(dao.phonePower()).lossReported)
            val batch=checkNotNull(repo.delivery("events"));repo.receipt(batch.batchId,"event_recorded","")
            assertEquals(0,dao.queueCount())
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin();db.close() }
    }
    /** Verifica il controllo dei permessi e dell’identità associata all’operazione e i limiti di misura e le transizioni ai valori di soglia. */
    @Test fun thresholdAndUpdateOperationsRequireValidPinAndSafeState() = runBlocking {
        val context=ApplicationProvider.getApplicationContext<Context>();val db=Room.inMemoryDatabaseBuilder(context,CamperDatabase::class.java).build()
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        try {
            val repo=CamperRepository(context,db,scope);repo.initialize()
            withTimeout(5000){repo.state.filterNotNull().first()}
            repo.enroll("012345".toCharArray(),null){true}
            val session=checkNotNull(repo.authorize(repo.openPin(Action.SETTINGS),"012345".toCharArray()).session)
            repo.savePhonePowerThreshold(session,30);assertEquals(30,db.camperDao().phonePower()!!.thresholdPercent)
            try { repo.authorizeUpdate(session);fail("Unknown supply accepted") } catch (_: IllegalStateException) {}
            repo.phonePowerSample.value=PhonePowerSample(true,80);repo.authorizeUpdate(session)
            db.camperDao().save(db.camperDao().state()!!.copy(armed=true,version=1))
            try { repo.authorizeUpdate(session);fail("Armed update accepted") } catch (_: IllegalStateException) {}
            repo.cancelAccess()
            try { repo.savePhonePowerThreshold(session,10);fail("Expired PIN accepted") } catch (_: IllegalStateException) {}
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin();db.close() }
    }
}
