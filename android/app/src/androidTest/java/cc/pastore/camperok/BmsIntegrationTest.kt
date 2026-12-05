package cc.pastore.camperok

import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cc.pastore.camperok.ble.*
import cc.pastore.camperok.core.*
import cc.pastore.camperok.data.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

/** Suite di regressione dedicata a acquisizione e persistenza delle letture BMS. */
class BmsIntegrationTest {
    /** Confronta il risultato osservato con quello atteso per i dati di questo scenario. */
    @Test fun encryptedSourceAndPausePersistWithoutTouchingVictron(){
        val context=ApplicationProvider.getApplicationContext<Context>()
        val dir=File(context.cacheDir,"bms-test-${UUID.randomUUID()}").apply{mkdirs()}
        val isolated=object:ContextWrapper(context){/* Restituisce il dato richiesto dal componente chiamante per acquisizione e persistenza delle letture BMS. */ override fun getFilesDir()=dir}
        try {
            val store=BmsConfigStore(isolated);store.save("AABBCCDDEE03",true);val source=store.load()!!.sourceId
            store.setEnabled(false)
            val restarted=BmsConfigStore(isolated);assertFalse(restarted.load()!!.enabled);assertEquals(source,restarted.load()!!.sourceId)
            assertFalse(File(dir,"bms-config.enc").readText().contains("AA:BB"))
            File(dir,"bms-import.json").writeText("""{"mac_address":"AABBCCDDEE03","enabled":true}""")
            val imported=BmsConfigStore(isolated);assertTrue(imported.load()!!.enabled);assertEquals(source,imported.load()!!.sourceId)
            assertFalse(File(dir,"bms-import.json").exists())
            assertThrows(IllegalArgumentException::class.java){store.save("bad",true)}
            assertEquals(source,store.load()!!.sourceId)
            store.save("L-12320BNNW19-TEST", true, BmsProtocol.LITIME)
            val litime = BmsConfigStore(isolated).load()!!
            assertEquals(BmsProtocol.LITIME, litime.protocol)
            assertEquals("L-12320BNNW19-TEST", litime.bluetoothName)
            assertNotEquals(source, litime.sourceId)
            val old = store.profile(BmsProtocol.JBD)!!
            store.save(old.identifier, old.enabled, BmsProtocol.JBD)
            assertEquals(source, store.load()!!.sourceId)
            assertEquals(litime, store.profile(BmsProtocol.LITIME))
        } finally {dir.deleteRecursively()}
    }
    /** Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata e i limiti di misura e le transizioni ai valori di soglia. */
    @Test fun signedBmsReadingsJoinTelemetryQueueWithStableRetry()=runBlocking {
        val context=ApplicationProvider.getApplicationContext<Context>()
        val db=Room.inMemoryDatabaseBuilder(context,CamperDatabase::class.java).build()
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        try {
            val repo=CamperRepository(context,db,scope);repo.initialize();val before=db.camperDao().state()
            val r=BmsReading(13.2,-2.5,80,120.0,150.0,22,emptyList(),4,102,0,3,0)
            repo.recordBms(UUID.randomUUID().toString(),LiveBms(r,123000000000,1792317600000))
            assertTrue(db.camperDao().unbatched(false).isEmpty());assertEquals(before,db.camperDao().state())
            val first=repo.delivery("telemetry")!!;assertEquals(first,repo.delivery("telemetry"))
            val p=org.json.JSONObject(first.payload).getJSONArray("events").getJSONObject(0).getJSONObject("payload")
            assertEquals(-2.5,p.getDouble("current"),0.001);assertTrue(p.isNull("rssi"));assertTrue(p.isNull("temperature"))
            assertFalse(p.has("mac_address"));assertEquals(0,p.getJSONArray("temperatures").length())
            repo.receipt(first.batchId,"stored","");assertNull(repo.delivery("telemetry"))

            val litime = r.copy(softwareVersion = null, fetBits = null)
            repo.recordBms(UUID.randomUUID().toString(), LiveBms(litime, 124000000000, 1792317601000, BmsProtocol.LITIME))
            val delivery = checkNotNull(repo.delivery("telemetry"))
            val payload = org.json.JSONObject(delivery.payload).getJSONArray("events").getJSONObject(0).getJSONObject("payload")
            assertEquals("litime", payload.getString("protocol"))
            assertTrue(payload.has("software_version") && payload.isNull("software_version"))
            assertTrue(payload.has("fet_bits") && payload.isNull("fet_bits"))
        } finally {scope.coroutineContext[Job]!!.cancelAndJoin();db.close()}
    }
}
