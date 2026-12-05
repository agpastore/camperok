package cc.pastore.camperok

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.pastore.camperok.updates.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import android.graphics.Bitmap
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import cc.pastore.camperok.core.Action
import cc.pastore.camperok.core.PhonePowerSample
import cc.pastore.camperok.data.CamperDatabase
import cc.pastore.camperok.data.CamperRepository
import cc.pastore.camperok.ui.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

/** Suite di regressione dedicata a controllo e download automatico degli aggiornamenti. */
@RunWith(AndroidJUnit4::class)
class AutomaticUpdateTest {
    /** Campi e tipi condivisi dai chiamanti per controllo e download automatico degli aggiornamenti. */
    private class Response(url:String,private val bytes:ByteArray,private val status:Int=200):HttpURLConnection(URL(url)) {
        /** Coordina questo passaggio nel flusso per controllo e download automatico degli aggiornamenti usando i dati forniti dal chiamante. */
        override fun connect(){};/* Coordina questo passaggio nel flusso per controllo e download automatico degli aggiornamenti usando i dati forniti dal chiamante. */ override fun disconnect(){};/* Coordina questo passaggio nel flusso per controllo e download automatico degli aggiornamenti usando i dati forniti dal chiamante. */ override fun usingProxy()=false
        /** Restituisce il dato richiesto dal componente chiamante per controllo e download automatico degli aggiornamenti. */
        override fun getResponseCode()=status
        /** Restituisce il dato richiesto dal componente chiamante per controllo e download automatico degli aggiornamenti. */
        override fun getInputStream()=ByteArrayInputStream(bytes)
        /** Restituisce il dato richiesto dal componente chiamante per controllo e download automatico degli aggiornamenti. */
        override fun getHeaderFieldLong(name:String,default:Long)=bytes.size.toLong()
    }
    /** Coordina questo passaggio nel flusso per controllo e download automatico degli aggiornamenti usando i dati forniti dal chiamante. */
    private suspend fun scenario(test:suspend Fixture.()->Unit) {
        val f=Fixture()
        try{f.test()}finally{f.folder.deleteRecursively();f.prefs.edit().clear().commit()}
    }
    /** Raggruppa stato e operazioni per controllo e download automatico degli aggiornamenti. */
    private class Fixture {
        val ins=InstrumentationRegistry.getInstrumentation()
        val context=ins.targetContext
        val folder=File(context.filesDir,"auto-update-test").apply{deleteRecursively();mkdirs()}
        val prefs=context.getSharedPreferences("auto-update-test",0).apply{edit().clear().commit()}
        val metadata=ins.context.assets.open("ota-fixture.json").use{otaFixtureManifest(it.readBytes())}
        val bytes=ins.context.assets.open("ota-fixture.apk").use{it.readBytes()}
        var time=1_000_000L
        var powered=false
        var armed=false
        var code=200
        var corrupt=false
        var checks=0
        var downloads=0
        var notices=0
        val updater=AndroidUpdater(context,folder, baseUrl = OTA_FIXTURE_ORIGIN){url->
            if(url.endsWith("manifest.json")){checks++;Response(url,metadata,code)}
            else {downloads++;Response(url,if(corrupt)bytes.copyOf(bytes.size-1) else bytes)}
        }
        /** Coordina questo passaggio nel flusso per controllo e download automatico degli aggiornamenti usando i dati forniti dal chiamante. */
        fun manager()=UpdateManager(context,updater,{powered&&!armed},prefs,{time},{if(it!=null)notices++})
    }
    /** Verifica il ripristino dello stato dopo riavvio o ricreazione. */
    @Test fun automaticDownloadWaitsForPowerAndDisarmAndPersistsAcrossRecreation()=runBlocking {
        scenario {
            val manager=manager();manager.tick()
            assertEquals(1,checks);assertEquals(0,downloads);assertNotNull(manager.status.value.update)
            powered=true;armed=true;manager.tick();assertEquals(0,downloads)
            armed=false;manager.tick();assertEquals(1,downloads);assertTrue(manager.status.value.ready)
            manager.tick();assertEquals(1,downloads);assertEquals(1,checks);assertEquals(1,notices)
            val again=manager();again.restore()
            assertTrue(again.status.value.ready);assertEquals(1,downloads)
            assertEquals(manager.status.value.update,again.status.value.update)
            // Going offline or losing power must not discard a completed download.
            powered=false;code=503;time+=UpdateManager.CHECK_INTERVAL;again.tick()
            assertTrue(again.status.value.ready);assertEquals(1,downloads)
        }
    }
    /** Verifica l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata e la consistenza tra lo stato e le scritture correlate in caso di guasto. */
    @Test fun failedChecksAndDownloadsBackOffWithoutDuplicatesOrPartialReadyFiles()=runBlocking {
        scenario {
            powered=true;code=503;val manager=manager();manager.tick()
            assertEquals(1,checks);assertEquals(0,downloads)
            time+=UpdateManager.RETRY_INTERVAL-1;manager.tick();assertEquals(1,checks)
            time++;code=200;corrupt=true;manager.tick()
            assertEquals(2,checks);assertEquals(1,downloads);assertFalse(manager.status.value.ready)
            assertFalse(File(folder,"download.part").exists());assertNull(updater.cached())
            time+=UpdateManager.RETRY_INTERVAL-1;manager.tick();assertEquals(1,downloads)
            time++;corrupt=false;manager.tick();assertEquals(2,downloads);assertTrue(manager.status.value.ready)
            assertEquals(1,notices)
        }
    }
    /** Verifica il comportamento quando l’operazione viene interrotta o disabilitata. */
    @Test fun concurrentAutomaticAndManualChecksShareOneDownloadAndWithdrawalClearsNotice()=runBlocking {
        scenario {
            powered=true;val manager=manager()
            coroutineScope { awaitAll(async{manager.tick()},async{manager.checkNow()},async{manager.tick()}) }
            assertEquals(1,downloads);assertTrue(manager.status.value.ready)
            code=204;manager.checkNow();assertFalse(manager.status.value.ready);assertNull(manager.status.value.update)
            assertNull(updater.cached())
        }
    }
    /** Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse. */
    @Test fun corruptPersistedApkIsNeverOfferedAndCanBeDownloadedAgain()=runBlocking {
        scenario {
            powered=true;val manager=manager();manager.tick()
            val update=manager.status.value.update!!;updater.file(update).appendBytes(byteArrayOf(0))
            try{manager.withReady{_,_->fail("Corrupt APK handed to installer")};fail("Corrupt APK accepted")}
            catch(_:IllegalStateException){}
            assertFalse(manager.status.value.ready)
            manager.downloadNow();assertTrue(manager.status.value.ready);assertEquals(2,downloads)
            updater.file(update).writeBytes(byteArrayOf(1))
            assertNull(updater.cached())
        }
    }
    /** Verifica la consistenza tra lo stato e le scritture correlate in caso di guasto e l’applicazione della modifica e i suoi effetti sullo stato successivo. */
    @Test fun supplyChangeDuringTransferLeavesNoPartialAndDoesNotConsumeRelease()=runBlocking {
        scenario {
            val update=updater.check()!!;var calls=0
            try{updater.download(update){++calls<4};fail("Interrupted download completed")}
            catch(_:IllegalStateException){}
            assertNull(updater.cached());assertFalse(File(folder,"download.part").exists())
            updater.download(update);assertNotNull(updater.cached());assertEquals(2,downloads)
        }
    }
    /** Confronta il risultato osservato con quello atteso per i dati di questo scenario. */
    @Test fun installWithoutPowerShowsVisibleModalEvenWithFullBattery()=runBlocking {
        check(Build.FINGERPRINT.contains("generic") || Build.HARDWARE.contains("ranchu")){"Emulator only"}
        scenario {
            powered=true;val manager=manager();manager.tick();assertTrue(manager.status.value.ready)
            val db=Room.inMemoryDatabaseBuilder(context,CamperDatabase::class.java).build()
            val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
            try {
                val repo=CamperRepository(context,db,scope);repo.initialize()
                withTimeout(5000){repo.state.filterNotNull().first()}
                repo.enroll("012345".toCharArray(),null){true}
                val session=checkNotNull(repo.authorize(repo.openPin(Action.SETTINGS),"012345".toCharArray()).session)
                repo.phonePowerSample.value=PhonePowerSample(false,100)
                ActivityScenario.launch(MainActivity::class.java).use { activity ->
                    activity.onActivity {it.setContent {
                        CompositionLocalProvider(LocalPanelEnabled provides true) {
                            MaterialTheme {UpdateSettings(repo,session,Modifier.fillMaxSize(),manager)}
                        }
                    }}
                    /** Ricava il valore da usare nel passaggio successivo del flusso per controllo e download automatico degli aggiornamenti. */
                    fun nodes(root:AccessibilityNodeInfo?):List<AccessibilityNodeInfo> = if(root==null)emptyList()
                        else listOf(root)+(0 until root.childCount).flatMap{nodes(root.getChild(it))}
                    withTimeout(8000) {
                        while(true) {
                            val all=nodes(ins.uiAutomation.rootInActiveWindow)
                            val button=all.firstOrNull{it.text?.toString()=="Installa aggiornamento" && it.isVisibleToUser}
                            if(button!=null){
                                var clickable:AccessibilityNodeInfo?=button
                                while(clickable!=null&&!clickable.isClickable)clickable=clickable.parent
                                assertTrue(clickable!!.performAction(AccessibilityNodeInfo.ACTION_CLICK));break
                            }
                            all.firstOrNull{it.isScrollable}?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                            delay(250)
                        }
                    }
                    withTimeout(5000) {
                        while(nodes(ins.uiAutomation.rootInActiveWindow).none{it.text?.toString()=="Collega l’alimentazione prima di aggiornare"})delay(100)
                    }
                    assertTrue(nodes(ins.uiAutomation.rootInActiveWindow).any{it.text?.toString()=="Aggiornamento non avviato"})
                    val screenshot=ins.uiAutomation.takeScreenshot()
                    File(context.filesDir,"ota-power-required.png").outputStream().use{screenshot.compress(Bitmap.CompressFormat.PNG,100,it)}
                    screenshot.recycle()
                    assertTrue(manager.status.value.ready);assertEquals(1,downloads)
                    assertEquals(BuildConfig.VERSION_CODE.toLong(),context.packageManager.getPackageInfo(context.packageName,0).longVersionCode)
                }
            }finally{scope.coroutineContext[Job]!!.cancelAndJoin();db.close()}
        }
    }
}
