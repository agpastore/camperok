package cc.pastore.camperok.updates

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import androidx.core.app.NotificationCompat
import cc.pastore.camperok.MainActivity
import cc.pastore.camperok.R
import cc.pastore.camperok.core.AndroidUpdate
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Descrive candidato, disponibilità del file, operazione in corso e messaggio per la dashboard. */
data class UpdateStatus(val update: AndroidUpdate? = null, val ready: Boolean = false,
    val busy: Boolean = false, val message: String = "Ricerca automatica all’avvio e ogni 6 ore.")

/** Pianifica controllo, download e aggiornamento automatico e serializza gli accessi allo stesso candidato.
 * Runs in the app process kept alive by the existing tracking foreground service. */
class UpdateManager(private val context: Context, val updater: AndroidUpdater,
    private val canDownload: () -> Boolean,
    private val preferences: SharedPreferences = context.getSharedPreferences("ota-schedule", Context.MODE_PRIVATE),
    private val now: () -> Long = System::currentTimeMillis,
    private val notifyReady: ((AndroidUpdate?) -> Unit)? = null,
    val installer: SessionInstaller? = null) {
    private val mutex = Mutex()
    private val mutable = MutableStateFlow(UpdateStatus())
    val status = mutable.asStateFlow()
    private var restored = false
    private var announced: String? = null

    /** Avvia il ciclo periodico di controllo, download ed eventuale installazione. */
    suspend fun run() {
        var first=true
        while(currentCoroutineContext().isActive) {
            try { tick(first) } catch(cancelled:CancellationException) {throw cancelled}
            catch(_:Exception) { /* Next tick retries; tracking and BLE are independent. */ }
            first=false
            delay(60_000)
        }
    }
    /** Riapre lo stato della cache una sola volta acquisendo il mutex condiviso. */
    suspend fun restore() = mutex.withLock { restoreLocked() }
    /** Carica un APK verificato rimasto in cache e aggiorna la notifica mentre è detenuto il mutex. */
    private suspend fun restoreLocked() {
        if(restored)return
        val cached=updater.cached()
        mutable.value=if(cached==null) UpdateStatus() else UpdateStatus(cached.first,true,message="Aggiornamento scaricato e verificato. Pronto da installare.")
        restored=true
        announce(cached?.first)
    }
    /** Controlla se è scaduto un intervallo di pianificazione e gestisce gli spostamenti dell’orologio. */
    private fun due(key:String):Boolean {
        val time=preferences.getLong(key,0);val current=now()
        return current>=time || time-current>CHECK_INTERVAL // Recover from a wall-clock correction.
    }
    /** Registra il prossimo orario in cui ritentare il controllo o il download. */
    private fun defer(key:String,delay:Long) { preferences.edit().putLong(key,now()+delay).apply() }
    /** Riconcilia l’installazione, controlla il catalogo e avvia download o aggiornamento solo se la pianificazione e le condizioni lo consentono. */
    suspend fun tick(forceCheck:Boolean=false) = mutex.withLock {
        restoreLocked()
        installer?.reconcile()
        if(installer?.status?.value?.active==true)return@withLock
        if(forceCheck || due("check")) {
            try { checkLocked() }
            catch(cancelled:CancellationException){throw cancelled}
            catch(_:Exception){ /* Keep a verified cached APK available while offline. */ }
        }
        if(mutable.value.update!=null && !mutable.value.ready && canDownload() && due("download")) {
            try { downloadLocked() }
            catch(cancelled:CancellationException){throw cancelled}
            catch(_:Exception){ }
        }
        val candidate=mutable.value.update
        if(candidate!=null && mutable.value.ready && canDownload() && installer?.shouldAttempt(candidate)==true) {
            try {installer.install(candidate,updater.file(candidate),updater,automatic=true)}
            catch(cancelled:CancellationException){throw cancelled}
            catch(_:Exception){ /* The session records a terminal result; do not loop on the same version. */ }
        }
    }
    /** Richiede subito un controllo del catalogo senza sovrapporlo a un’altra operazione OTA. */
    suspend fun checkNow() = mutex.withLock { restoreLocked();checkLocked() }
    /** Controlla il catalogo, conserva il candidato ancora valido e pianifica il prossimo tentativo. */
    private suspend fun checkLocked() {
        check(installer?.status?.value?.active!=true){"Completa o annulla il tentativo di installazione in corso"}
        mutable.value=mutable.value.copy(busy=true,message="Verifica aggiornamenti…")
        try {
            val candidate=updater.check()
            val same=candidate?.sha256==mutable.value.update?.sha256
            if(!same || candidate==null) {updater.clear();announce(null)}
            val ready=same && mutable.value.ready && candidate!=null
            mutable.value=UpdateStatus(candidate,ready,message=when {
                candidate==null -> "Nessun aggiornamento disponibile. Ricerca automatica ogni 6 ore."
                ready -> "Aggiornamento scaricato e verificato. Pronto da installare."
                else -> "Nuova versione disponibile. Download automatico con alimentazione e sistema NON ATTIVO."
            })
            if(!same)preferences.edit().remove("download").apply()
            defer("check",CHECK_INTERVAL)
        } catch(cancelled:CancellationException){throw cancelled}
        catch(error:Exception){
            defer("check",RETRY_INTERVAL)
            mutable.value=mutable.value.copy(message="Verifica non riuscita. Nuovo tentativo automatico tra 15 minuti.")
            throw error
        } finally {mutable.value=mutable.value.copy(busy=false)}
    }
    /** Scarica su richiesta il candidato in attesa usando la mutua esclusione con i controlli periodici. */
    suspend fun downloadNow() = mutex.withLock { restoreLocked();downloadLocked() }
    /** Verifica le condizioni correnti, scarica il file e aggiorna stato e pianificazione in caso di esito o errore. */
    private suspend fun downloadLocked() {
        val candidate=checkNotNull(mutable.value.update){"Verifica prima gli aggiornamenti"}
        if(mutable.value.ready)return
        check(canDownload()) {"Collega l’alimentazione e lascia il sistema NON ATTIVO per scaricare l’aggiornamento."}
        mutable.value=mutable.value.copy(busy=true,message="Download e verifica APK in corso…")
        try {
            updater.download(candidate,canDownload)
            mutable.value=UpdateStatus(candidate,true,message="Aggiornamento scaricato e verificato. Pronto da installare.")
            preferences.edit().remove("download").apply()
            announce(candidate)
        } catch(cancelled:CancellationException){throw cancelled}
        catch(error:Exception){
            // A supply/state change should resume on the next eligible tick; network failures back off.
            defer("download",if(canDownload())RETRY_INTERVAL else 0)
            mutable.value=mutable.value.copy(message=if(canDownload()) "Download non riuscito. Nuovo tentativo automatico tra 15 minuti."
                else "Download in attesa: collega l’alimentazione e lascia NON ATTIVO.")
            throw error
        } finally {mutable.value=mutable.value.copy(busy=false)}
    }
    /** Consegna il file all’installatore soltanto dopo una nuova verifica, in mutua esclusione con i download.
     * Serialize verification/hand-off with automatic downloading. Authorization is rechecked by the caller. */
    suspend fun withReady(action:suspend (AndroidUpdate,java.io.File)->Unit) = mutex.withLock {
        restoreLocked()
        val update=checkNotNull(mutable.value.update){"Nessun aggiornamento disponibile"}
        check(mutable.value.ready){"Attendi il completamento del download"}
        val file=updater.file(update)
        try { withContext(Dispatchers.IO){updater.verifyFile(file,update)} }
        catch(cancelled:CancellationException){throw cancelled}
        catch(error:Exception){
            updater.clear();announce(null)
            mutable.value=UpdateStatus(update,message="APK non più valido. Ripeti il download.")
            preferences.edit().remove("download").apply()
            throw IllegalStateException("APK non più valido. Ripeti il download.",error)
        }
        action(update,file)
    }
    /** Mostra o rimuove la notifica di aggiornamento pronto evitando di annunciare di nuovo lo stesso APK. */
    private fun announce(update:AndroidUpdate?) {
        if(update?.sha256==announced && update!=null)return
        announced=update?.sha256
        if(notifyReady!=null){notifyReady.invoke(update);return}
        val notifications=context.getSystemService(NotificationManager::class.java)
        if(update==null){notifications.cancel(NOTIFICATION_ID);return}
        notifications.createNotificationChannel(NotificationChannel("updates","Aggiornamenti app",NotificationManager.IMPORTANCE_LOW))
        val open=PendingIntent.getActivity(context,NOTIFICATION_ID,Intent(context,MainActivity::class.java),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        try {
            notifications.notify(NOTIFICATION_ID,NotificationCompat.Builder(context,"updates")
                .setSmallIcon(R.drawable.ic_tracking).setContentTitle("CamperOk · aggiornamento pronto")
                .setContentText("${update.versionName} · Apri Ingranaggio → Aggiornamenti app")
                .setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(true).setSilent(true).build())
        }catch(_:SecurityException){ /* The dashboard notice remains available without notification permission. */ }
    }
    /** Funzioni e valori condivisi dalle istanze di questo tipo. */
    companion object {
        /** Durata usata dal componente per controlli temporali, attese o freschezza. */
        const val CHECK_INTERVAL=6*60*60*1000L
        /** Durata usata dal componente per controlli temporali, attese o freschezza. */
        const val RETRY_INTERVAL=15*60*1000L
        /** Identificativo previsto dal protocollo o dalla risorsa Android. */
        private const val NOTIFICATION_ID=42
    }
}
