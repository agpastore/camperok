package cc.pastore.camperok

import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.pastore.camperok.cloud.*
import cc.pastore.camperok.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Suite di regressione dedicata a associazione del telefono. */
@RunWith(AndroidJUnit4::class)
class CloudEnrollmentTest {
    /** Ricava il valore da usare nel passaggio successivo del flusso per associazione del telefono. */
    private fun context():Context {
        val base=InstrumentationRegistry.getInstrumentation().targetContext
        val folder=File(base.cacheDir,"cloud-fixture-"+UUID.randomUUID()).apply {mkdirs()}
        return object:ContextWrapper(base){/* Restituisce il dato richiesto dal componente chiamante per associazione del telefono. */ override fun getFilesDir():File=folder}
    }
    /** Coordina questo passaggio nel flusso per associazione del telefono usando i dati forniti dal chiamante. */
    private fun config(device:String)=JSONObject().put("device_id",device).put("username",device)
        .put("url","wss://fixture.invalid/mqtt").put("password","o".repeat(48))
        .put("access_url","https://fixture.invalid/api/v1/device-access").put("access_token","a".repeat(64))
    private val mock="http://127.0.0.1:4919"
    /** Verifica la conservazione dei dati e dello stato già registrati e il ripristino dello stato dopo riavvio o ricreazione. */
    @Test fun legacyMigrationEncryptsCredentialsAndSurvivesRestart() {
        val ctx=context();val data=config(UUID.randomUUID().toString())
        File(ctx.filesDir,"cloud.json").writeText(data.toString())
        val store=CloudConfigStore(ctx)
        assertEquals(data.toString(),store.load()!!.toString())
        assertFalse(File(ctx.filesDir,"cloud.json").exists())
        val raw=String(File(ctx.filesDir,"cloud-config.enc").readBytes(),Charsets.ISO_8859_1)
        assertFalse(raw.contains(data.getString("password")));assertFalse(raw.contains(data.getString("access_token")))
        assertEquals(data.toString(),CloudConfigStore(ctx).load()!!.toString())
        store.pending(JSONObject().put("request_secret","b".repeat(64)))
        assertEquals("b".repeat(64),CloudConfigStore(ctx).pending()!!.getString("request_secret"))
    }
    /** Verifica la conservazione dei dati e dello stato già registrati e il ripristino dello stato dopo riavvio o ricreazione. */
    @Test fun lostConfirmationResumesAfterRestartWithoutLosingIdentityOrQueue()=runBlocking {
        enrollmentRequest(mock,"/scenario",JSONObject().put("scenario","lost-complete"))
        val ctx=context();val db=Room.inMemoryDatabaseBuilder(ctx,CamperDatabase::class.java).build()
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        try {
            val repo=CamperRepository(ctx,db,scope);repo.initialize();val state=repo.state.filterNotNull().first()
            val old=config(state.deviceId);repo.cloudConfig.save(old)
            db.camperDao().enqueue(OutboxEvent("fixture","position",1,"{}"))
            var probes=0
            val transport={ _:String,path:String,body:JSONObject -> enrollmentRequest(mock,path,body) }
            val enrollment=CloudEnrollment(repo,transport,{probes++})
            enrollment.begin("https://fixture.invalid",null);enrollment.tick()
            assertEquals("01234567",enrollment.status.value.code)
            try {enrollment.tick();fail("Expected synthetic lost response")}catch(_:IllegalStateException){}
            assertEquals(old.toString(),repo.cloudConfig.load()!!.toString())
            assertNotNull(repo.cloudConfig.pending()!!.optJSONObject("config"))
            val resumed=CloudEnrollment(repo,transport,{probes++});resumed.tick()
            assertNull(repo.cloudConfig.pending());assertEquals(1,probes)
            assertEquals("t".repeat(64),repo.cloudConfig.load()!!.getString("access_token"))
            assertEquals(state.deviceId,db.camperDao().state()!!.deviceId)
            assertEquals(1,db.camperDao().queueCount())
            assertFalse(resumed.status.value.pending)
        } finally {scope.cancel();db.close()}
    }
    /** Verifica la compatibilità con versioni, schemi o dati precedenti. */
    @Test fun unsuccessfulMqttProbeNeverCommitsOrReplacesOldKeys()=runBlocking {
        enrollmentRequest(mock,"/scenario",JSONObject().put("scenario","success"))
        val ctx=context();val db=Room.inMemoryDatabaseBuilder(ctx,CamperDatabase::class.java).build()
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        try {
            val repo=CamperRepository(ctx,db,scope);repo.initialize();val state=repo.state.filterNotNull().first()
            val old=config(state.deviceId);repo.cloudConfig.save(old)
            var completed=0
            val enrollment=CloudEnrollment(repo,{_,path,body->if(path=="/complete")completed++;enrollmentRequest(mock,path,body)},
                {error("Synthetic broker unavailable")})
            enrollment.begin("https://fixture.invalid",null);enrollment.tick()
            try{enrollment.tick();fail("Expected broker failure")}catch(_:IllegalStateException){}
            assertEquals(0,completed);assertEquals(old.toString(),repo.cloudConfig.load()!!.toString())
            assertNotNull(repo.cloudConfig.pending())
        } finally {scope.cancel();db.close()}
    }
    /** Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse e le risposte del trasporto e gli esiti prodotti per il chiamante. */
    @Test fun realHttpRejectsRedirectAndOversizedResponse() {
        for(scenario in listOf("redirect","oversize")) {
            enrollmentRequest(mock,"/scenario",JSONObject().put("scenario",scenario))
            try{enrollmentRequest(mock,"/start",JSONObject());fail("Unsafe response accepted")}catch(_:IllegalStateException){}
            // Reset through a separate control route, which the fixture always accepts.
        }
    }
    /** Verifica la conservazione dei dati e dello stato già registrati e la compatibilità con versioni, schemi o dati precedenti. */
    @Test fun refusedTicketClearsPendingAndPreservesOldConfiguration()=runBlocking {
        enrollmentRequest(mock,"/scenario",JSONObject().put("scenario","success"))
        val ctx=context();val db=Room.inMemoryDatabaseBuilder(ctx,CamperDatabase::class.java).build()
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        try {
            val repo=CamperRepository(ctx,db,scope);repo.initialize();val state=repo.state.filterNotNull().first()
            val old=config(state.deviceId);repo.cloudConfig.save(old)
            val enrollment=CloudEnrollment(repo,{_,path,body->enrollmentRequest(mock,path,body)},{error("Must not probe")})
            enrollment.begin("https://fixture.invalid",null);enrollment.tick()
            enrollmentRequest(mock,"/scenario",JSONObject().put("scenario","refused"));enrollment.tick()
            assertNull(repo.cloudConfig.pending());assertFalse(enrollment.status.value.pending)
            assertEquals(old.toString(),repo.cloudConfig.load()!!.toString())
        } finally {scope.cancel();db.close()}
    }

}
