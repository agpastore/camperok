package cc.pastore.camperok

import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.pastore.camperok.core.*
import cc.pastore.camperok.updates.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Raggruppa stato e operazioni per sessioni PackageInstaller. */
internal class SessionFixture {
    val ins=InstrumentationRegistry.getInstrumentation()
    val context=ins.targetContext
    val app=context.applicationContext as CamperApplication
    val preferences=context.getSharedPreferences("ota-install",0)
    private val metadata=ins.context.assets.open("ota-fixture.json").use{otaFixtureManifest(it.readBytes())}
    private val bytes=ins.context.assets.open("ota-fixture.apk").use{it.readBytes()}
    val updater=AndroidUpdater(context,File(context.filesDir,"session-test-apk"), baseUrl = OTA_FIXTURE_ORIGIN){url->
        object:HttpURLConnection(URL(url)) {
            /** Coordina questo passaggio nel flusso per sessioni PackageInstaller usando i dati forniti dal chiamante. */
            override fun connect(){};/* Coordina questo passaggio nel flusso per sessioni PackageInstaller usando i dati forniti dal chiamante. */ override fun disconnect(){};/* Coordina questo passaggio nel flusso per sessioni PackageInstaller usando i dati forniti dal chiamante. */ override fun usingProxy()=false
            /** Restituisce il dato richiesto dal componente chiamante per sessioni PackageInstaller. */
            override fun getResponseCode()=200
            /** Restituisce il dato richiesto dal componente chiamante per sessioni PackageInstaller. */
            override fun getInputStream()=ByteArrayInputStream(if(url.endsWith("manifest.json"))metadata else bytes)
            /** Restituisce il dato richiesto dal componente chiamante per sessioni PackageInstaller. */
            override fun getHeaderFieldLong(name:String,default:Long)=if(url.endsWith("manifest.json"))metadata.size.toLong() else bytes.size.toLong()
        }
    }
    /** Predispone fixture e stato iniziale isolati per ciascuna prova. */
    suspend fun prepare():Pair<AndroidUpdate,File> {
        check(Build.HARDWARE.contains("ranchu") || Build.FINGERPRINT.contains("generic")){"Emulator only"}
        check(!File(context.filesDir,"cloud.json").exists()){"Synthetic emulator without provisioning required"}
        withTimeout(5000){app.repository.state.filterNotNull().first()}
        check(!app.repository.state.value!!.armed)
        if(app.installer.status.value.active)app.installer.cancel()
        preferences.edit().clear().commit();app.installer.reconcile()
        app.repository.phonePowerSample.value=PhonePowerSample(true,100)
        val update=checkNotNull(updater.check());return update to updater.download(update)
    }
    /** Rilascia dati e risorse temporanee al termine del caso di prova. */
    suspend fun clean() {
        if(app.installer.status.value.active)app.installer.cancel()
        preferences.edit().clear().commit();app.installer.reconcile();updater.clear()
    }
}

/** Suite di regressione dedicata a sessioni PackageInstaller. */
@RunWith(AndroidJUnit4::class)
class SessionInstallerTest {
    /** Verifica la conservazione dei dati e dello stato già registrati e il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse. */
    @Test fun failedSessionFallsBackToVisibleInstallerAndCancelledReturnKeepsApk()=runBlocking {
        val f=SessionFixture();val(update,source)=f.prepare()
        val file=File(f.context.filesDir,"updates/fallback-test.apk").apply {parentFile!!.mkdirs();source.copyTo(this,overwrite=true)}
        try {
            f.preferences.edit().putString("phase","failed").putLong("version",update.versionCode)
                .putLong("attempted_version",update.versionCode).putInt("session",-1).commit()
            f.app.installer.reconcile()
            f.app.repository.phonePowerSample.value=PhonePowerSample(false,100)
            try {f.app.installer.install(update,file,f.updater,automatic=false);fail("Unpowered fallback accepted")}
            catch(_:IllegalStateException){}
            assertEquals("failed",f.app.installer.status.value.phase)
            f.app.repository.phonePowerSample.value=PhonePowerSample(true,100)
            f.app.installer.install(update,file,f.updater,automatic=false)
            withTimeout(8000){while(f.ins.uiAutomation.rootInActiveWindow?.packageName?.toString()?.contains("packageinstaller")!=true)delay(100)}
            assertEquals("external",f.app.installer.status.value.phase)
            f.app.installer.reconcile();assertEquals("external",f.app.installer.status.value.phase)
            assertEquals(-1,f.app.installer.status.value.sessionId)
            assertFalse(f.app.installer.shouldAttempt(update));assertTrue(file.exists())
            f.ins.uiAutomation.executeShellCommand("input keyevent KEYCODE_BACK").close()
            f.app.installer.dashboardVisible()
            assertEquals("failed",f.app.installer.status.value.phase);assertTrue(file.exists())
            assertEquals(BuildConfig.VERSION_CODE.toLong(),f.context.packageManager.getPackageInfo(f.context.packageName,0).longVersionCode)
        }finally{f.clean();file.delete()}
    }
    /** Verifica la distinzione fra zero, valore mancante e dato non disponibile. */
    @Test fun missingPowerPreventsCreatingAnInstallSession()=runBlocking {
        val f=SessionFixture();val (update,file)=f.prepare()
        try {
            f.app.repository.phonePowerSample.value=PhonePowerSample(false,100)
            try {f.app.installer.install(update,file,f.updater,automatic=true);fail("Unpowered install accepted")}
            catch(_:IllegalStateException){}
            assertFalse(f.app.installer.status.value.active)
            assertEquals(BuildConfig.VERSION_CODE.toLong(),f.context.packageManager.getPackageInfo(f.context.packageName,0).longVersionCode)
        }finally{f.clean()}
    }
    /** Verifica la conservazione dei dati e dello stato già registrati e l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata. */
    @Test fun androidConfirmationIsRetainedAndForgeryCannotCompleteItOrCauseRetryLoop()=runBlocking {
        val f=SessionFixture();val (update,file)=f.prepare()
        try {
            f.app.installer.install(update,file,f.updater,automatic=false,forceConfirmation=true)
            withTimeout(12_000){while(f.app.installer.status.value.phase!="confirmation")delay(100)}
            val before=f.app.installer.status.value
            assertFalse(f.app.installer.shouldAttempt(update))
            f.app.installer.receive(Intent(SessionInstaller.RESULT_ACTION).setData(Uri.parse("camperok-update://result/forged"))
                .putExtra(PackageInstaller.EXTRA_SESSION_ID,before.sessionId).putExtra(PackageInstaller.EXTRA_STATUS,PackageInstaller.STATUS_SUCCESS))
            assertEquals(before,f.app.installer.status.value)
            val recreated=SessionInstaller(f.context,f.app.repository::authorizeAutomaticUpdate)
            recreated.reconcile();assertEquals("confirmation",recreated.status.value.phase)
            assertFalse(recreated.shouldAttempt(update))
            f.app.installer.cancel();assertEquals("cancelled",f.app.installer.status.value.phase)
            assertFalse(f.app.installer.shouldAttempt(update));assertTrue(file.exists())
            assertEquals(BuildConfig.VERSION_CODE.toLong(),f.context.packageManager.getPackageInfo(f.context.packageName,0).longVersionCode)
        }finally{f.clean()}
    }
    /** Verifica un nuovo controllo di alimentazione e protezione prima del commit dell’APK e l’assenza di tentativi ripetuti dopo il guasto. */
    @Test fun conditionsAreCheckedAgainBeforeCommitAndFailureDoesNotRepeat()=runBlocking {
        val f=SessionFixture();val (update,file)=f.prepare();var checks=0
        val installer=SessionInstaller(f.context){check(++checks==1){"Synthetic power loss before commit"}}
        try {
            try{installer.install(update,file,f.updater,automatic=true);fail("Second guard ignored")}
            catch(_:IllegalStateException){}
            assertEquals(2,checks);assertEquals("failed",installer.status.value.phase)
            assertFalse(installer.shouldAttempt(update));assertTrue(file.exists())
            assertNull(f.context.packageManager.packageInstaller.getSessionInfo(installer.status.value.sessionId))
        }finally{f.app.installer.reconcile();f.clean()}
    }
    /** Confronta il risultato osservato con quello atteso per i dati di questo scenario. */
    @Test fun manualContinuationOpensAndroidConfirmationWithoutAnotherDownload()=runBlocking {
        val f=SessionFixture();val(update,file)=f.prepare()
        try {
            f.app.installer.install(update,file,f.updater,automatic=false,forceConfirmation=true)
            withTimeout(12_000){while(f.app.installer.status.value.phase!="confirmation")delay(100)}
            val session=f.app.installer.status.value.sessionId
            f.app.installer.install(update,file,f.updater,automatic=false)
            withTimeout(8_000){while(f.ins.uiAutomation.rootInActiveWindow?.packageName?.toString()?.contains("packageinstaller")!=true)delay(100)}
            assertEquals(session,f.app.installer.status.value.sessionId);assertTrue(file.exists())
            f.ins.uiAutomation.executeShellCommand("input keyevent KEYCODE_BACK").use {fd->java.io.FileInputStream(fd.fileDescriptor).use{it.readBytes()}}
            withTimeout(8_000){while(f.app.installer.status.value.active)delay(100)}
            assertFalse(f.app.installer.shouldAttempt(update))
            assertEquals(BuildConfig.VERSION_CODE.toLong(),f.context.packageManager.getPackageInfo(f.context.packageName,0).longVersionCode)
        }finally{f.clean()}
    }
    /** Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse. */
    @Test fun corruptApkFailsBeforeSessionAndAutomaticPreferenceIsRespected()=runBlocking {
        val f=SessionFixture();val (update,file)=f.prepare()
        try {
            f.app.installer.setAutomatic(false);assertFalse(f.app.installer.shouldAttempt(update))
            f.app.installer.setAutomatic(true);assertTrue(f.app.installer.shouldAttempt(update))
            file.appendBytes(byteArrayOf(0))
            try{f.app.installer.install(update,file,f.updater,automatic=true);fail("Corrupt APK accepted")}
            catch(_:IllegalStateException){}
            assertEquals("failed",f.app.installer.status.value.phase);assertFalse(f.app.installer.shouldAttempt(update))
        }finally{f.clean()}
    }
}

/** Suite di regressione dedicata a aggiornamento Android.
 * Explicitly invoked separately: replacement kills this instrumentation process. Verify externally afterwards. */
@RunWith(AndroidJUnit4::class)
class SelfUpdateCommitTest {
    /** Verifica l’applicazione della modifica e i suoi effetti sullo stato successivo. */
    @Test fun seedAndCommitRealSelfUpdate()=runBlocking {
        check(InstrumentationRegistry.getArguments().getString("confirm_emulator_self_update")=="yes")
        val f=SessionFixture();val (update,file)=f.prepare();val repo=f.app.repository
        val userCount=repo.credentialCount.first()
        if(userCount==0)repo.enroll("012345".toCharArray(),null){true}
        repo.panel.save(repo.panel.settings.value.copy(enabled=true,autoStart=true,idleSeconds=300))
        File(f.context.filesDir,"self-update-preserve.txt").writeText("synthetic-preserve-25-to-26")
        f.context.startActivity(Intent(f.context,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        delay(1000)
        repo.phonePowerSample.value=PhonePowerSample(true,100)
        f.app.installer.install(update,file,f.updater,automatic=true)
        File(f.context.filesDir,"self-update-committed.txt").writeText("commit returned")
    }
}

/** Suite di regressione dedicata a aggiornamento Android. */
@RunWith(AndroidJUnit4::class)
class SelfUpdateRecoveryTest {
    /** Verifica la compatibilità con versioni, schemi o dati precedenti e le transizioni in caso di interruzione e successiva ripresa del collegamento. */
    @Test fun newVersionRecoversDataAndCompletedSession()=runBlocking {
        val ins=InstrumentationRegistry.getInstrumentation();val context=ins.targetContext
        check(Build.HARDWARE.contains("ranchu"))
        val app=context.applicationContext as CamperApplication
        withTimeout(5000){app.repository.state.filterNotNull().first()}
        assertEquals(26L,context.packageManager.getPackageInfo(context.packageName,0).longVersionCode)
        app.installer.reconcile();assertEquals("success",app.installer.status.value.phase)
        assertEquals("synthetic-preserve-25-to-26",File(context.filesDir,"self-update-preserve.txt").readText())
        val request=app.repository.openPin(Action.SETTINGS)
        assertNotNull(app.repository.authorize(request,"012345".toCharArray()).session)
        app.repository.cancelAccess();assertFalse(app.repository.state.value!!.armed)
        assertTrue(app.repository.panel.settings.value.enabled);assertTrue(app.repository.panel.settings.value.autoStart)
    }
}
