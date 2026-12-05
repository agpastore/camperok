package cc.pastore.camperok

import android.app.Application
import androidx.room.Room
import cc.pastore.camperok.data.CamperDatabase
import cc.pastore.camperok.data.CamperRepository
import cc.pastore.camperok.audio.AppSounds
import cc.pastore.camperok.cloud.AccessSync
import kotlinx.coroutines.*

/** Crea e condivide le dipendenze di durata pari al processo, incluse Room, repository, gestione accessi e aggiornamenti. */
class CamperApplication : Application() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** Repository condiviso da dashboard e servizio di acquisizione per tutto il processo. */
    lateinit var repository: CamperRepository
        private set
    /** Motore dei suoni locali istanziato una volta per il processo Android. */
    lateinit var sounds: AppSounds
        private set
    /** Coordinatore dell’associazione HTTPS del telefono. */
    lateinit var cloudEnrollment: cc.pastore.camperok.cloud.CloudEnrollment
        private set
    /** Client HTTPS per sincronizzare le concessioni dei PIN del telefono. */
    lateinit var accessSync: AccessSync
        private set
    /** Gestore del catalogo, della cache e della pianificazione OTA. */
    lateinit var updates: cc.pastore.camperok.updates.UpdateManager
        private set
    /** Coordinatore delle sessioni PackageInstaller e dei risultati Android. */
    lateinit var installer: cc.pastore.camperok.updates.SessionInstaller
        private set
    /** Inizializza il repository e collega i flussi di accesso, suoni e aggiornamenti usati da attività e servizio. */
    override fun onCreate() {
        super.onCreate()
        val database = Room.databaseBuilder(this, CamperDatabase::class.java, "camperok.db").build()
        sounds = AppSounds(this)
        repository = CamperRepository(this, database, scope, sounds::play)
        accessSync = AccessSync(this, repository)
        cloudEnrollment = cc.pastore.camperok.cloud.CloudEnrollment(repository)
        installer = cc.pastore.camperok.updates.SessionInstaller(this, repository::authorizeAutomaticUpdate)
        updates = cc.pastore.camperok.updates.UpdateManager(this, cc.pastore.camperok.updates.AndroidUpdater(this),
            { repository.state.value?.armed == false && repository.phonePowerSample.value?.connected == true }, installer=installer)
        scope.launch {
            try { repository.initialize() }
            catch (_: Exception) { repository.storageError.value = "Archivio locale non disponibile"; return@launch }
            installer.reconcile()
            launch { updates.run() }
            launch { cloudEnrollment.run() }
            accessSync.run()
        }
    }
}
