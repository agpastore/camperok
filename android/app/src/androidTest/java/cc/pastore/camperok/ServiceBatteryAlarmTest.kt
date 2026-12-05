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
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Suite di regressione dedicata a allarme della batteria servizi. */
@RunWith(AndroidJUnit4::class)
class ServiceBatteryAlarmTest {
    /** Verifica che l’allarme BMS abbia una soglia propria anche a sistema disarmato e sia accodato una sola volta prima del recupero. */
    @Test fun disarmedBmsAlarmsHaveIndependentThresholdAndQueueOnceUntilRecovery() = runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=Room.inMemoryDatabaseBuilder(context,CamperDatabase::class.java).build()
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO);val sounds=mutableListOf<FeedbackSound>()
        try {
            var repo=CamperRepository(context,db,scope,sounds::add);repo.initialize()
            withTimeout(5000){repo.state.filterNotNull().first()}
            repo.enroll("012345".toCharArray(),null){true}
            val session=checkNotNull(repo.authorize(repo.openPin(Action.SETTINGS),"012345".toCharArray()).session)
            repo.savePhonePowerThreshold(session,10)
            repo.saveBatteryAlarm(session,BatteryAlarmConfig(BatteryAlarmMode.CHARGE,12_000,30))
            val dao=db.camperDao();val before=checkNotNull(dao.state());assertFalse(before.armed)
            var time=SystemClock.elapsedRealtime()-1000
            repo.recordPhonePower(PhonePowerSample(true,5),0,1) // Low phone does not trigger BMS alarm.
            repo.recordServiceBattery(ServiceBatteryReading(time++,13.0,60.0));assertEquals(0,dao.queueCount())
            repo.recordServiceBattery(ServiceBatteryReading(time++,13.0,30.0))
            repo.recordServiceBattery(ServiceBatteryReading(time++,13.0,10.0))
            assertEquals(1,dao.queueCount());assertEquals(listOf(FeedbackSound.LOW_BATTERY),sounds)
            repo=CamperRepository(context,db,scope,sounds::add);repo.initialize()
            repo.recordServiceBattery(ServiceBatteryReading(time++,13.0,10.0));assertEquals(1,dao.queueCount())
            repo.recordServiceBattery(ServiceBatteryReading(time++,13.0,34.9));assertTrue(dao.batteryAlarm()!!.latched)
            repo.recordServiceBattery(ServiceBatteryReading(time++,13.0,35.0));assertFalse(dao.batteryAlarm()!!.latched)
            assertEquals(1,dao.queueCount()) // No recovery notification.
            repo.recordServiceBattery(ServiceBatteryReading(time++,13.0,0.0));assertEquals(2,dao.queueCount())
            assertEquals(10,dao.phonePower()!!.thresholdPercent);assertEquals(30,dao.batteryAlarm()!!.chargePercent)
            assertEquals(before,dao.state());assertFalse(dao.phonePower()!!.lossReported)
            val batch=checkNotNull(repo.delivery("events"))
            val events=JSONObject(batch.payload).getJSONArray("events")
            assertEquals(2,events.length())
            for(i in 0 until events.length()) {
                assertEquals("service_battery_low",events.getJSONObject(i).getString("type"))
                assertFalse(events.getJSONObject(i).getJSONObject("payload").getBoolean("armed"))
            }
            File(context.filesDir,"service-battery-events.json").writeText(batch.payload)
            assertEquals(batch,repo.delivery("events"));repo.receipt(batch.batchId,"event_recorded","")
            assertEquals(0,dao.queueCount());assertTrue(dao.unbatched(true).isEmpty())
        } finally {scope.coroutineContext[Job]!!.cancelAndJoin();db.close()}
    }

    /** Provoca un guasto di salvataggio e verifica che l’avviso resti ripetibile e silenzioso finché l’evento non è persistito. */
    @Test fun storageFailureDoesNotLatchOrSoundBeforeDurableEventAndSameSampleCanRetry() = runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=Room.inMemoryDatabaseBuilder(context,CamperDatabase::class.java).build()
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO);val sounds=mutableListOf<FeedbackSound>()
        try {
            val repo=CamperRepository(context,db,scope,sounds::add);repo.initialize()
            val dao=db.camperDao();dao.saveBatteryAlarm(BatteryAlarmSettings(mode="VOLTAGE"))
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_alarm BEFORE INSERT ON outbox BEGIN SELECT RAISE(ABORT, 'test storage failure'); END")
            val sample=ServiceBatteryReading(SystemClock.elapsedRealtime()-100,11.9)
            try {repo.recordServiceBattery(sample);fail("Expected failed event persistence")} catch (_:android.database.sqlite.SQLiteException) {}
            assertFalse(dao.batteryAlarm()!!.latched);assertEquals(0,dao.queueCount());assertTrue(sounds.isEmpty())
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_alarm")
            repo.recordServiceBattery(sample)
            assertTrue(dao.batteryAlarm()!!.latched);assertEquals(1,dao.queueCount())
            assertEquals(listOf(FeedbackSound.LOW_BATTERY),sounds)
        } finally {scope.coroutineContext[Job]!!.cancelAndJoin();db.close()}
    }

    /** Verifica la gestione di scadenze, durata e freschezza dei dati e la distinzione fra zero, valore mancante e dato non disponibile. */
    @Test fun disabledStaleAndMissingBmsReadingsNeverCreateAnAlarm() = runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=Room.inMemoryDatabaseBuilder(context,CamperDatabase::class.java).build()
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        try {
            val repo=CamperRepository(context,db,scope);repo.initialize();val dao=db.camperDao()
            val now=SystemClock.elapsedRealtime()
            repo.recordServiceBattery(ServiceBatteryReading(now-1000,11.0,0.0));assertEquals(0,dao.queueCount())
            dao.saveBatteryAlarm(BatteryAlarmSettings(mode="CHARGE"))
            repo.recordServiceBattery(ServiceBatteryReading(now-130_000,11.0,0.0))
            repo.recordServiceBattery(ServiceBatteryReading(now-900,11.0,null))
            repo.recordServiceBattery(ServiceBatteryReading(now-800,11.0,Double.NaN))
            assertEquals(0,dao.queueCount());assertFalse(dao.batteryAlarm()!!.latched)
        } finally {scope.coroutineContext[Job]!!.cancelAndJoin();db.close()}
    }
}
