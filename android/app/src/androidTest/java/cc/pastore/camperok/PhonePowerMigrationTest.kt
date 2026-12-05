package cc.pastore.camperok

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import cc.pastore.camperok.data.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Suite di regressione dedicata a alimentazione del telefono. */
@RunWith(AndroidJUnit4::class)
class PhonePowerMigrationTest {
    /** Verifica la conservazione dei dati e dello stato già registrati e il controllo dei permessi e dell’identità associata all’operazione. */
    @Test fun versionSixUpgradesWithoutLosingStatePinsQueueOrBatterySettings() = migrate(6)
    /** Verifica la conservazione dei dati e dello stato già registrati e i limiti di misura e le transizioni ai valori di soglia. */
    @Test fun versionSevenPreservesPowerThresholdAndAlarmEpisode() = migrate(7)
    /** Verifica la conservazione dei dati e dello stato già registrati e i limiti di misura e le transizioni ai valori di soglia. */
    @Test fun versionEightAddsThresholdsAndPreservesCustomTimesAndEpisode() = migrate(8)
    /** Ricava il valore da usare nel passaggio successivo del flusso per alimentazione del telefono. */
    private fun migrate(from:Int) = runBlocking {
        val ins=InstrumentationRegistry.getInstrumentation();val context=ins.targetContext
        val name="migration-power-test.db";context.deleteDatabase(name)
        val schema=JSONObject(ins.context.assets.open("cc.pastore.camperok.data.CamperDatabase/$from.json").bufferedReader().use { it.readText() }).getJSONObject("database")
        context.getDatabasePath(name).parentFile!!.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(name),null).use { sql ->
            val entities=schema.getJSONArray("entities")
            for(i in 0 until entities.length()) {
                val entity=entities.getJSONObject(i);val table=entity.getString("tableName")
                sql.execSQL(entity.getString("createSql").replace("\u0024{TABLE_NAME}",table))
                val indices=entity.optJSONArray("indices") ?: org.json.JSONArray()
                for(j in 0 until indices.length()) sql.execSQL(indices.getJSONObject(j).getString("createSql").replace("\u0024{TABLE_NAME}",table))
            }
            val setup=schema.getJSONArray("setupQueries")
            for(i in 0 until setup.length())sql.execSQL(setup.getString(i))
            sql.execSQL("INSERT INTO device_state (id,armed,version,armedIntervalMs,disarmedIntervalMs,configVersion,deviceId,initialMapZoom,lastRemoteRevision) VALUES (1,1,8,5000,30000,1,'synthetic-device',12.5,4)")
            sql.execSQL("INSERT INTO pin_credentials (id,userId,label,salt,encryptedVerifier) VALUES ('synthetic-pin','synthetic-user','Test',X'0102',X'0304')")
            sql.execSQL("INSERT INTO outbox (eventId,kind,observedAtMs,payload) VALUES ('synthetic-event','arming_changed',123,'{}')")
            sql.execSQL("INSERT INTO battery_alarm_settings (id,mode,voltageMv,chargePercent,latched) VALUES (1,'CHARGE',12000,25,1)")
            if(from>=7)sql.execSQL("INSERT INTO phone_power_protection (id,thresholdPercent,bootCount,pendingSinceMs,episodeId,armedVersion,lossReported,lowReported) VALUES (1,30,1,NULL,'synthetic-power-episode',8,1,1)")
            if(from==8)sql.execSQL("INSERT INTO gps_watch_protection (id,absentSeconds,degradedSeconds,acquisitionSeconds,recoverySeconds,session) VALUES (1,90,180,240,60,'{\"boot\":-1,\"version\":8,\"started\":0,\"established\":true,\"last\":0,\"accuracy\":70,\"bad\":0,\"stable\":null,\"episode\":\"persisted-gps\",\"reason\":\"degraded\"}')")
            sql.version=from
        }
        val db=Room.databaseBuilder(context,CamperDatabase::class.java,name).build()
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        try {
            val repo=CamperRepository(context,db,scope);repo.initialize();val dao=db.camperDao()
            val state=dao.state()!!;assertTrue(state.armed);assertEquals(8L,state.version);assertEquals(12.5,state.initialMapZoom,0.0)
            assertEquals(4L,state.lastRemoteRevision);assertEquals(1,dao.queueCount())
            val pin=dao.credentials().single();assertEquals("synthetic-pin",pin.id);assertArrayEquals(byteArrayOf(3,4),pin.encryptedVerifier)
            assertTrue(dao.batteryAlarm()!!.latched);assertEquals(25,dao.batteryAlarm()!!.chargePercent)
            if(from==6) {
                assertEquals(20,dao.phonePower()!!.thresholdPercent);assertFalse(dao.phonePower()!!.lossReported)
            } else {
                assertEquals(30,dao.phonePower()!!.thresholdPercent);assertTrue(dao.phonePower()!!.lossReported)
                assertTrue(dao.phonePower()!!.lowReported);assertEquals("synthetic-power-episode",dao.phonePower()!!.episodeId)
            }
            val gps=dao.gpsWatch()!!
            assertEquals(50,gps.moderateAccuracyM);assertEquals(100,gps.severeAccuracyM)
            if(from==8) {
                assertEquals(90,gps.absentSeconds);assertEquals(180,gps.degradedSeconds)
                assertEquals(240,gps.acquisitionSeconds);assertEquals(60,gps.recoverySeconds)
                assertEquals("persisted-gps",gps.state().episodeId)
                assertNull(gps.state().severeSinceMs)
            } else {assertEquals(60,gps.absentSeconds);assertNull(gps.state().episodeId)}
            assertEquals(9,db.openHelper.readableDatabase.version)
        } finally {scope.coroutineContext[Job]!!.cancelAndJoin();db.close();context.deleteDatabase(name)}
    }
}
