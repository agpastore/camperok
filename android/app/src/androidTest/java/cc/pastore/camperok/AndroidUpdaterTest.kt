package cc.pastore.camperok

import android.graphics.Bitmap
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.pastore.camperok.updates.AndroidUpdater
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

// Le fixture OTA usano un’origine fittizia anche quando la build installata appartiene a un’altra istanza.
internal const val OTA_FIXTURE_ORIGIN = "https://camperok.example.org"

/** Riconduce l’URL della fixture all’origine di prova mantenendo hash e firma del file. */
internal fun otaFixtureManifest(bytes: ByteArray): ByteArray = JSONObject(String(bytes)).apply {
    put("download_url", "$OTA_FIXTURE_ORIGIN/updates/android/apks/${getString("sha256")}.apk")
}.toString().toByteArray()

/** Suite di regressione dedicata a aggiornamento Android.
 * Real signed future APK from build/ota-test-assets; HTTP responses are local test doubles. */
@RunWith(AndroidJUnit4::class)
class AndroidUpdaterTest {
    /** Campi e tipi condivisi dai chiamanti per aggiornamento Android. */
    private class Response(url:String,private val body:ByteArray,private val code:Int=200,private val length:Long=body.size.toLong()):HttpURLConnection(URL(url)) {
        /** Coordina questo passaggio nel flusso per aggiornamento Android usando i dati forniti dal chiamante. */
        override fun connect(){};/* Coordina questo passaggio nel flusso per aggiornamento Android usando i dati forniti dal chiamante. */ override fun disconnect(){};/* Coordina questo passaggio nel flusso per aggiornamento Android usando i dati forniti dal chiamante. */ override fun usingProxy()=false
        /** Restituisce il dato richiesto dal componente chiamante per aggiornamento Android. */
        override fun getResponseCode()=code
        /** Restituisce il dato richiesto dal componente chiamante per aggiornamento Android. */
        override fun getInputStream()=ByteArrayInputStream(body)
        /** Restituisce il dato richiesto dal componente chiamante per aggiornamento Android. */
        override fun getHeaderFieldLong(name:String,default:Long)=if(name=="Content-Length")length else default
    }
    /** Confronta il risultato osservato con quello atteso per i dati di questo scenario. */
    @Test fun signedFutureApkIsVerifiedAndAndroidShowsConfirmation() = runBlocking {
        check(Build.FINGERPRINT.contains("generic") || Build.HARDWARE.contains("ranchu")) { "Emulator only" }
        val ins=InstrumentationRegistry.getInstrumentation();val context=ins.targetContext
        assumeTrue("Generate OTA fixture assets first",ins.context.assets.list("")!!.contains("ota-fixture.apk"))
        val metadata=ins.context.assets.open("ota-fixture.json").use { otaFixtureManifest(it.readBytes()) }
        val bytes=ins.context.assets.open("ota-fixture.apk").use { it.readBytes() }
        val installed=context.packageManager.getPackageInfo(context.packageName,0).longVersionCode
        val candidate=JSONObject(String(metadata)).getLong("version_code")
        assumeTrue("Run against the previous installed version or generate a newer fixture",candidate>installed)
        val updater=AndroidUpdater(context, baseUrl = OTA_FIXTURE_ORIGIN){url->Response(url,if(url.endsWith("manifest.json"))metadata else bytes)}
        val update=checkNotNull(updater.check());assertEquals(candidate,update.versionCode)
        val apk=updater.download(update);assertEquals(update.sizeBytes,apk.length());updater.verifyFile(apk,update)
        assertFalse(File(context.filesDir,"updates/download.part").exists())
        /** Coordina questo passaggio nel flusso per aggiornamento Android usando i dati forniti dal chiamante. */
        fun shell(command:String){ins.uiAutomation.executeShellCommand(command).use { fd ->java.io.FileInputStream(fd.fileDescriptor).use { it.readBytes() } }}
        shell("appops set cc.pastore.camperok REQUEST_INSTALL_PACKAGES allow")
        try {
            assertTrue(updater.installationAllowed())
            withContext(Dispatchers.Main){updater.openInstaller(apk)}
            withTimeout(10_000){while(ins.uiAutomation.rootInActiveWindow?.packageName?.toString()?.contains("packageinstaller")!=true)delay(200)}
            delay(500)
            val image=ins.uiAutomation.takeScreenshot()
            File(context.filesDir,"ota-install-confirmation.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG,100,it) };image.recycle()
            assertEquals(installed,context.packageManager.getPackageInfo(context.packageName,0).longVersionCode)
        }finally{shell("input keyevent KEYCODE_BACK")}
    }
    /** Verifica la consistenza tra lo stato e le scritture correlate in caso di guasto e il controllo dei permessi e dell’identità associata all’operazione. */
    @Test fun rejectsRedirectsTruncationWrongDigestAndSignerWithoutKeepingPartialFile() = runBlocking {
        val ins=InstrumentationRegistry.getInstrumentation();val context=ins.targetContext
        assumeTrue("Generate OTA fixture assets first",ins.context.assets.list("")!!.contains("ota-fixture.apk"))
        val metadata=ins.context.assets.open("ota-fixture.json").use { otaFixtureManifest(it.readBytes()) }
        val bytes=ins.context.assets.open("ota-fixture.apk").use { it.readBytes() }
        assumeTrue("Run against the previous installed version or generate a newer fixture",
            JSONObject(String(metadata)).getLong("version_code")>context.packageManager.getPackageInfo(context.packageName,0).longVersionCode)
        val catalog=AndroidUpdater(context, baseUrl = OTA_FIXTURE_ORIGIN){url->Response(url,metadata)};val update=checkNotNull(catalog.check())
        /** Coordina questo passaggio nel flusso per aggiornamento Android usando i dati forniti dal chiamante. */
        suspend fun rejected(updater:AndroidUpdater,candidate:cc.pastore.camperok.core.AndroidUpdate=update){
            try{updater.download(candidate);fail("Invalid APK accepted")}catch(_:IllegalStateException){}catch(_:IllegalArgumentException){}
            assertFalse(File(context.filesDir,"updates/download.part").exists())
        }
        rejected(AndroidUpdater(context, baseUrl = OTA_FIXTURE_ORIGIN){url->Response(url,bytes,302)})
        rejected(AndroidUpdater(context, baseUrl = OTA_FIXTURE_ORIGIN){url->Response(url,bytes.copyOf(bytes.size-1),length=update.sizeBytes)})
        rejected(AndroidUpdater(context, baseUrl = OTA_FIXTURE_ORIGIN){url->Response(url,bytes,length=update.sizeBytes+1)})
        val digest="c".repeat(64)
        rejected(AndroidUpdater(context, baseUrl = OTA_FIXTURE_ORIGIN){url->Response(url,bytes)},update.copy(sha256=digest,downloadUrl=update.downloadUrl.replace(update.sha256,digest)))
        rejected(AndroidUpdater(context, baseUrl = OTA_FIXTURE_ORIGIN){url->Response(url,bytes)},update.copy(signerSha256=digest))
        val empty=AndroidUpdater(context, baseUrl = OTA_FIXTURE_ORIGIN){url->Response(url,byteArrayOf(),204)};assertNull(empty.check())
    }
}
