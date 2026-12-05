package cc.pastore.camperok.updates

import android.app.*
import android.app.role.RoleManager
import android.content.*
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import cc.pastore.camperok.*
import cc.pastore.camperok.core.AndroidUpdate
import cc.pastore.camperok.data.PanelPreferences
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID

/** Raccoglie fase, versione, identità della sessione e configurazione dell’installazione automatica. */
data class InstallStatus(val phase:String="idle",val version:Long=0,val sessionId:Int=-1,
    val message:String="",val automatic:Boolean=true) {
    /** Ricava il valore dai dati correnti di sessioni PackageInstaller quando viene letto. */
    val active get()=phase in setOf("preparing","installing","confirmation","external")
}

/** Mantiene e riconcilia la sessione PackageInstaller anche dopo la terminazione o sostituzione del processo.
 * Official self-update sessions. Never simulates clicks or bypasses a system confirmation. */
class SessionInstaller(private val context:Context,private val requireConditions:suspend ()->Unit) {
    private val prefs=context.getSharedPreferences("ota-install",Context.MODE_PRIVATE)
    private val packages=context.packageManager.packageInstaller
    private val mutex=Mutex()
    private var confirmation:Intent?=null
    private val mutable=MutableStateFlow(read())
    val status=mutable.asStateFlow()
    /** Ricostruisce fase, versione, identità e opzioni della sessione dai valori persistiti. */
    private fun read()=InstallStatus(prefs.getString("phase","idle")!!,prefs.getLong("version",0),
        prefs.getInt("session",-1),prefs.getString("message","")!!,prefs.getBoolean("automatic",true))
    /** Conserva fase e messaggio della sessione e pubblica il nuovo stato per la dashboard. */
    private fun save(phase:String,message:String) {
        check(prefs.edit().putString("phase",phase).putString("message",message).commit())
        mutable.value=read()
    }
    /** Salva la scelta di consentire i tentativi automatici di installazione. */
    fun setAutomatic(enabled:Boolean) {
        check(!status.value.active){"Attendi o annulla il tentativo in corso"}
        check(prefs.edit().putBoolean("automatic",enabled).commit());mutable.value=read()
    }
    /** Determina se il candidato è idoneo a un tentativo automatico evitando di ripetere una versione già tentata. */
    fun shouldAttempt(update:AndroidUpdate)=Build.VERSION.SDK_INT>=31 && status.value.automatic &&
        !status.value.active && prefs.getLong("attempted_version",0)!=update.versionCode && context.packageManager.canRequestPackageInstalls()
    /** Legge da Android il numero di versione del pacchetto installato. */
    @Suppress("DEPRECATION")
    private fun installedVersion():Long {
        val info=context.packageManager.getPackageInfo(context.packageName,0)
        return if(Build.VERSION.SDK_INT>=28)info.longVersionCode else info.versionCode.toLong()
    }
    /** Confronta la fase persistita con il pacchetto effettivamente installato e con le sessioni riconosciute da Android. */
    fun reconcile() {
        val current=read()
        if(current.version>0 && installedVersion()>=current.version && current.phase!="success") {
            confirmation=null;save("success","Aggiornamento installato correttamente")
        } else if(current.active && current.phase!="external" && packages.getSessionInfo(current.sessionId)==null) {
            confirmation=null;save("failed","Tentativo interrotto. Puoi riprovare manualmente.")
        } else mutable.value=current
    }
    /** Tenta l’installazione tramite PackageInstaller dopo aver verificato di nuovo APK, alimentazione e protezione. */
    suspend fun install(update:AndroidUpdate,file:File,updater:AndroidUpdater,automatic:Boolean,
        authorize:suspend ()->Unit=requireConditions,forceConfirmation:Boolean=false) = mutex.withLock {
        reconcile()
        check(!automatic || shouldAttempt(update)){"Installazione automatica non disponibile per questo tentativo"}
        authorize()
        check(updater.installationAllowed()){"Autorizza CamperOk a installare applicazioni"}
        if(!automatic && status.value.phase in setOf("failed","cancelled","external")) {
            // A terminal failure may be an OEM refusal even with unknown-sources allowed.
            // Retry through the visible system installer, never the same rejected session.
            withContext(Dispatchers.IO){updater.verifyFile(file,update)}
            authorize()
            check(prefs.edit().putLong("version",update.versionCode).putLong("attempted_version",update.versionCode)
                .putInt("session",-1).remove("token").commit())
            confirmation=null
            save("external","Completa l’installazione nella schermata di Android. Poi riapri CamperOk.")
            try {updater.openInstaller(file)}
            catch(error:Exception) {save("failed","Impossibile aprire l’installatore Android. Riprova.");throw error}
            return@withLock
        }
        if(!automatic && status.value.phase=="confirmation" && status.value.version==update.versionCode && confirmation!=null) {
            // Only an explicit, PIN-authorized UI action opens an intent returned by Android.
            authorize();context.startActivity(Intent(confirmation).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));return@withLock
        }
        check(status.value.phase !in setOf("preparing","installing")){"Installazione già in corso"}
        if(status.value.phase=="confirmation")cancelLocked()
        if(Build.VERSION.SDK_INT<31) {
            check(!automatic){"Conferma manuale richiesta su questa versione Android"}
            withContext(Dispatchers.IO){updater.verifyFile(file,update)};authorize();updater.openInstaller(file);return@withLock
        }
        // Persist the attempted version before preparation, including verifier/storage failures.
        check(prefs.edit().putLong("attempted_version",update.versionCode).putLong("version",update.versionCode).commit())
        val params=PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName);setSize(update.sizeBytes)
            setRequireUserAction(if(forceConfirmation)PackageInstaller.SessionParams.USER_ACTION_REQUIRED else PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id=try {
            withContext(Dispatchers.IO){updater.verifyFile(file,update)}
            packages.createSession(params)
        } catch(error:Exception) {
            save("failed","Preparazione non riuscita. Verifica l’APK e riprova manualmente.")
            throw error
        }
        val token=UUID.randomUUID().toString()
        check(prefs.edit().putInt("session",id).putLong("version",update.versionCode).putString("token",token)
            .putBoolean("dashboard_return_requested",false).putBoolean("dashboard_return_confirmed",false)
            .putLong("attempted_version",update.versionCode).putString("phase","preparing")
            .putString("message","Preparazione installazione…").commit())
        mutable.value=read();confirmation=null
        try {
            withContext(Dispatchers.IO) {
                packages.openSession(id).use { session ->
                    session.openWrite("base.apk",0,update.sizeBytes).use { output ->
                        file.inputStream().use {input->
                            val buffer=ByteArray(65536)
                            while(true) {currentCoroutineContext().ensureActive();val n=input.read(buffer);if(n<0)break;output.write(buffer,0,n)}
                        }
                        session.fsync(output)
                    }
                    // Both manual and automatic paths recheck the actual repository immediately before commit.
                    authorize()
                    val callback=Intent(context,InstallResultReceiver::class.java).setAction(RESULT_ACTION)
                        .setData(Uri.parse("camperok-update://result/$token"))
                    val sender=PendingIntent.getBroadcast(context,id,callback,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                    save("installing","Installazione affidata ad Android…")
                    session.commit(sender.intentSender)
                }
            }
        } catch(error:Exception) {
            runCatching{packages.abandonSession(id)}
            save("failed","Installazione non completata. Puoi riprovare manualmente.")
            throw error
        }
    }
    /** Annulla l’installazione corrente coordinando l’accesso alla sessione PackageInstaller. */
    suspend fun cancel()=mutex.withLock {cancelLocked()}
    /** Annulla la sessione attiva e aggiorna lo stato locale senza cancellare l’APK valido. */
    private fun cancelLocked() {
        if(status.value.active && status.value.phase!="external")packages.abandonSession(status.value.sessionId)
        confirmation=null;save("cancelled","Tentativo annullato. APK conservato; puoi riprovare manualmente.")
        context.getSystemService(NotificationManager::class.java).cancel(NOTICE_ID)
    }
    /** Verifica che il risultato Android appartenga alla sessione e gestisce conferma, riuscita o errore. */
    @Suppress("DEPRECATION")
    fun receive(intent:Intent) {
        val token=prefs.getString("token",null)?:return
        if(intent.action!=RESULT_ACTION || intent.data?.toString()!="camperok-update://result/$token" ||
            intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID,-1)!=prefs.getInt("session",-2))return
        // Ignore delayed callbacks after cancellation/completion and callbacks from older sessions.
        if(!read().active)return
        when(val code=intent.getIntExtra(PackageInstaller.EXTRA_STATUS,PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                confirmation=intent.getParcelableExtra(Intent.EXTRA_INTENT)
                save("confirmation","Android richiede una conferma. Apri Aggiornamenti app.")
                notice("Aggiornamento · conferma richiesta","Apri Ingranaggio → Aggiornamenti app")
            }
            PackageInstaller.STATUS_SUCCESS -> {
                if(installedVersion()>=status.value.version) {save("success","Aggiornamento installato correttamente");recoverDashboard()}
                else save("failed","Versione installata non confermata. Verifica e riprova.")
            }
            else -> {
                confirmation=null;save("failed",if(code==PackageInstaller.STATUS_FAILURE_ABORTED || code==PackageInstaller.STATUS_FAILURE_BLOCKED)"Android ha annullato o rifiutato l’installazione. Premi Apri installatore Android per riprovare."
                    else "Android non ha completato l’installazione (codice $code). Riprova manualmente.")
                notice("Aggiornamento non completato","Apri Aggiornamenti app per i dettagli")
            }
        }
    }
    /** Riconcilia lo stato dopo la sostituzione del pacchetto e prepara la riapertura della dashboard in caso di riuscita. */
    fun packageReplaced() {reconcile();if(status.value.phase=="success")recoverDashboard()}
    /** Predispone il rientro nell’app dopo l’aggiornamento seguendo i limiti di avvio imposti da Android. */
    private fun recoverDashboard() {
        notice("CamperOk aggiornato","Tocca per tornare alla dashboard")
        // Only a configured dedicated Home may try to regain its panel; respect Android's launch policy.
        val home=Build.VERSION.SDK_INT>=29 && context.getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_HOME)
        if(home && PanelPreferences(context).settings.value.enabled) {
            runCatching {context.startActivity(Intent(context,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))}
            prefs.edit().putBoolean("dashboard_return_requested",true).apply()
        }
    }
    /** Conferma il rientro dell’utente nella dashboard dopo la sostituzione del pacchetto. */
    fun dashboardVisible() {
        reconcile()
        if(status.value.phase=="external")save("failed","Installazione non completata. Puoi riaprire l’installatore Android senza riscaricare l’APK.")
        if(status.value.phase=="success") {
            prefs.edit().putBoolean("dashboard_return_confirmed",true).apply()
            context.getSystemService(NotificationManager::class.java).cancel(NOTICE_ID)
        }
    }
    /** Mostra un messaggio di recupero o aggiornamento attraverso una notifica Android. */
    private fun notice(title:String,text:String) {
        val manager=context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("updates","Aggiornamenti app",NotificationManager.IMPORTANCE_LOW))
        val open=PendingIntent.getActivity(context,NOTICE_ID,Intent(context,MainActivity::class.java),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        try {manager.notify(NOTICE_ID,NotificationCompat.Builder(context,"updates").setSmallIcon(R.drawable.ic_tracking)
            .setContentTitle(title).setContentText(text).setContentIntent(open).setSilent(true).setOnlyAlertOnce(true).setAutoCancel(true).build())}
        catch(_:SecurityException){}
    }
    /** Funzioni e valori condivisi dalle istanze di questo tipo. */
    companion object {/* Valore di configurazione condiviso dal componente. */ const val RESULT_ACTION="cc.pastore.camperok.UPDATE_RESULT";/* Identificativo previsto dal protocollo o dalla risorsa Android. */ private const val NOTICE_ID=43}
}

/** Riceve dal sistema il risultato della sessione di installazione e lo passa al coordinatore del processo. */
class InstallResultReceiver:BroadcastReceiver() {
    /** Inoltra al coordinatore il risultato consegnato da Android per una sessione di installazione. */
    override fun onReceive(context:Context,intent:Intent) {
        (context.applicationContext as CamperApplication).installer.receive(intent)
    }
}
