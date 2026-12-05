package cc.pastore.camperok.data

import android.content.Context
import android.location.Location
import android.os.SystemClock
import android.provider.Settings
import androidx.room.withTransaction
import cc.pastore.camperok.BuildConfig
import cc.pastore.camperok.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.json.JSONArray
import java.time.Instant
import java.util.UUID

/** Autorizzazione temporanea, legata a utente e credenziale, per una sessione di configurazione. */
data class ConfigSession(val id: String, val userId: String, val credentialId: String, val deadlineMs: Long)
/** Raccoglie il messaggio da mostrare e l’eventuale sessione concessa dopo la verifica PIN. */
data class PinResult(val message: String? = null, val session: ConfigSession? = null)
/** Autorizzazione locale a tempo per associare un PIN alla concessione restituita dal server. */
data class EnrollmentPermit(val id: String, val grantId: String, val label: String, val deadlineMs: Long)

/** Coordina stato locale, preferenze, acquisizione di telemetria, accesso PIN e coda cloud in transazioni Room. */
class CamperRepository(private val context: Context, private val db: CamperDatabase, scope: CoroutineScope,
    private val feedback: (FeedbackSound) -> Unit = {}) {
    private val dao = db.camperDao()
    private val mutex = Mutex()
    private val crypto = PinCrypto()
    val cloudConfig = cc.pastore.camperok.cloud.CloudConfigStore(context)
    val solarConfig = cc.pastore.camperok.ble.SolarConfigStore(context)
    val solarReading = MutableStateFlow<cc.pastore.camperok.ble.LiveSolar?>(null)
    val solarStatus = MutableStateFlow("SmartSolar non configurato")
    val chargerConfig = cc.pastore.camperok.ble.SolarConfigStore(context,"charger","Blue Smart IP22")
    val chargerReading = MutableStateFlow<cc.pastore.camperok.ble.LiveCharger?>(null)
    val chargerStatus = MutableStateFlow("Blue Smart IP22 non configurato")
    val orionConfig = cc.pastore.camperok.ble.SolarConfigStore(context, "orion", "Orion XS")
    val orionReading = MutableStateFlow<cc.pastore.camperok.ble.LiveOrion?>(null)
    val orionStatus = MutableStateFlow("Orion XS non configurato")
    val bmsConfig = cc.pastore.camperok.ble.BmsConfigStore(context)
    val bmsReading = MutableStateFlow<cc.pastore.camperok.ble.LiveBms?>(null)
    val bmsStatus = MutableStateFlow("BMS non configurato")
    val gpsWatch = dao.observeGpsWatch().stateIn(scope, SharingStarted.Eagerly, null)
    val phonePower = dao.observePhonePower().stateIn(scope, SharingStarted.Eagerly, null)
    val phonePowerSample = MutableStateFlow<PhonePowerSample?>(null)
    val panel = PanelPreferences(context)
    private val gate = PinGate(SystemClock::elapsedRealtime)
    @Volatile private var configSession: ConfigSession? = null
    @Volatile private var enrollmentPermit: EnrollmentPermit? = null
    private val bootCount = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
    val state = dao.observeState().stateIn(scope, SharingStarted.Eagerly, null)
    val position = dao.observePosition().stateIn(scope, SharingStarted.Eagerly, null)
    val queueCount = dao.observeQueueCount().stateIn(scope, SharingStarted.Eagerly, 0)
    val credentialCount = dao.observeCredentialCount().stateIn(scope, SharingStarted.Eagerly, 0)
    val movementProtection = dao.observeMovement().stateIn(scope, SharingStarted.Eagerly, null)
    val batteryAlarmSettings = dao.observeBatteryAlarm().stateIn(scope, SharingStarted.Eagerly, null)
    val accessPolicy = dao.observeAccessPolicy().stateIn(scope, SharingStarted.Eagerly, null)
    val accessGrants = dao.observeAccessGrants().stateIn(scope, SharingStarted.Eagerly, emptyList())
    val accessStatus = MutableStateFlow("Accessi cloud non configurati")
    val accessGeneration = MutableStateFlow(0L)
    private var lastBatteryReadingMs = -1L
    val trackingStatus = MutableStateFlow("Acquisizione non avviata")
    val trackingActive = MutableStateFlow(false)
    val gpsDiagnostics = MutableStateFlow(GpsDiagnostics())
    val storageError = MutableStateFlow<String?>(null)
    val cloudStatus = MutableStateFlow("Cloud non configurato")
    val trackingAppliedVersion = MutableStateFlow<Long?>(null)
    val quarantineCount = dao.observeQuarantineCount().stateIn(scope, SharingStarted.Eagerly, 0)

    /** Salva indirizzo e chiave Instant Readout del regolatore solare dopo la verifica della sessione PIN. */
    suspend fun saveSolar(session: ConfigSession, address: String, secret: String) = withContext(Dispatchers.IO) {
        mutex.withLock { checkSession(session); solarConfig.save(address,secret) }
    }

    /** Accoda una misura SmartSolar con identità della sorgente e ora di osservazione. */
    suspend fun recordSolar(sourceId: String, sample: cc.pastore.camperok.ble.LiveSolar) = mutex.withLock {
        db.withTransaction {
            ensureQueueCapacity()
            val current = checkNotNull(dao.state())
            val r = sample.reading
            val payload = JSONObject().put("source_id",sourceId).put("model_id",r.modelId).put("counter",r.counter)
                .put("elapsed_realtime_ns",sample.receivedNs).put("rssi",sample.rssi)
            mapOf("voltage" to r.voltage,"charge_current" to r.chargeCurrent,"yield_kwh" to r.yieldKwh,
                "pv_power" to r.pvPower,"load_current" to r.loadCurrent,"state" to r.state,"error" to r.error)
                .forEach { (key,value) -> payload.put(key,value ?: JSONObject.NULL) }
            enqueue("solar_reading",current.deviceId,payload,sample.observedAtMs)
        }
    }

    /** Salva le credenziali BLE del caricabatterie IP22 dopo la verifica della sessione PIN. */
    suspend fun saveCharger(session: ConfigSession, address: String, secret: String) = withContext(Dispatchers.IO) {
        mutex.withLock { checkSession(session); chargerConfig.save(address,secret) }
    }

    /** Salva le credenziali Bluetooth del caricatore DC-DC Orion XS dopo il controllo della sessione. */
    suspend fun saveOrion(session: ConfigSession, address: String, secret: String) = withContext(Dispatchers.IO) {
        mutex.withLock { checkSession(session); orionConfig.save(address, secret) }
    }

    /** Accoda una lettura IP22 valida con identificativo della sorgente e dati delle uscite. */
    suspend fun recordCharger(sourceId: String, sample: cc.pastore.camperok.ble.LiveCharger) = mutex.withLock {
        db.withTransaction {
            ensureQueueCapacity()
            val current = checkNotNull(dao.state())
            val r = sample.reading
            val payload = JSONObject().put("source_id",sourceId).put("model_id",r.modelId).put("counter",r.counter)
                .put("elapsed_realtime_ns",sample.receivedNs).put("rssi",sample.rssi)
            mapOf("voltage_1" to r.outputs[0].voltage,"current_1" to r.outputs[0].current,
                "voltage_2" to r.outputs[1].voltage,"current_2" to r.outputs[1].current,
                "voltage_3" to r.outputs[2].voltage,"current_3" to r.outputs[2].current,
                "temperature" to r.temperature,"ac_current" to r.acCurrent,"state" to r.state,"error" to r.error)
                .forEach { (key,value) -> payload.put(key,value ?: JSONObject.NULL) }
            enqueue("charger_reading",current.deviceId,payload,sample.observedAtMs)
        }
    }

    /** Salva il profilo BMS selezionato e il suo identificativo Bluetooth usando la sessione PIN corrente. */
    suspend fun saveBms(session: ConfigSession,address:String,enabled:Boolean,protocol:BmsProtocol = BmsProtocol.JBD) = withContext(Dispatchers.IO) {
        mutex.withLock {checkSession(session);bmsConfig.save(address,enabled,protocol)}
    }
    /** Sospende o abilita l’acquisizione del BMS senza perdere il profilo configurato. */
    suspend fun enableBms(session: ConfigSession,enabled:Boolean) = withContext(Dispatchers.IO) {
        mutex.withLock {checkSession(session);bmsConfig.setEnabled(enabled)}
    }
    /** Accoda una lettura della batteria servizi normalizzata dal decoder del profilo attivo. */
    suspend fun recordBms(sourceId:String,sample:cc.pastore.camperok.ble.LiveBms) = mutex.withLock {
        db.withTransaction {
            ensureQueueCapacity()
            val current=checkNotNull(dao.state());val r=sample.reading
            val payload=JSONObject().put("source_id",sourceId).put("protocol",sample.protocol.key)
                .put("elapsed_realtime_ns",sample.receivedNs).put("rssi",JSONObject.NULL)
                .put("voltage",r.voltage).put("current",r.current).put("charge_percent",r.chargePercent)
                .put("remaining_ah",r.remainingAh).put("capacity_ah",r.capacityAh).put("cycles",r.cycles)
                .put("temperatures",JSONArray(r.temperatures)).put("temperature",r.temperatures.firstOrNull() ?: JSONObject.NULL)
                .put("cell_count",r.cellCount).put("software_version",r.softwareVersion ?: JSONObject.NULL)
                .put("protection_bits",r.protectionBits).put("fet_bits",r.fetBits ?: JSONObject.NULL).put("balance_bits",r.balanceBits)
            enqueue("bms_reading",current.deviceId,payload,sample.observedAtMs)
        }
    }

    /** Calcola l’età del fix tenendo conto dei riferimenti temporali disponibili e del riavvio del telefono. */
    fun positionAgeSeconds(position: Position): Long? {
        if (position.bootId != "${state.value?.deviceId}:$bootCount") return null
        return ((SystemClock.elapsedRealtimeNanos() - position.elapsedNanos) / 1_000_000_000).coerceAtLeast(0)
    }

    /** Crea lo stato iniziale mancante e ripristina le informazioni persistenti necessarie a UI e sincronizzazione. */
    suspend fun initialize() = mutex.withLock {
        db.withTransaction {
            if (dao.state() == null) dao.save(DeviceState(deviceId = UUID.randomUUID().toString()))
            val current = checkNotNull(dao.state())
            val protection = dao.movement() ?: MovementProtection()
            val movement = protection.state()
            val bootId = "${current.deviceId}:$bootCount"
            val restored = when {
                !current.armed -> MovementState()
                movement.stateVersion != current.version || movement.phase == MovementPhase.OFF ->
                    MovementAlarm.start(current.version, UUID.randomUUID().toString(), bootId, SystemClock.elapsedRealtime())
                movement.bootId != bootId -> MovementAlarm.reboot(movement, bootId, SystemClock.elapsedRealtime())
                else -> movement
            }
            dao.saveMovement(protection.withState(restored))
            if (dao.gpsWatch() == null) dao.saveGpsWatch(GpsWatchProtection())
            updateGpsWatch(current, SystemClock.elapsedRealtime(), false)
            if (dao.phonePower() == null) dao.savePhonePower(PhonePowerProtection())
            if (dao.batteryAlarm() == null) dao.saveBatteryAlarm(BatteryAlarmSettings())
            if (dao.accessPolicy() == null) dao.saveAccessPolicy(AccessPolicy())
            val attempts = dao.attempts() ?: PinAttempts(bootCount = bootCount)
            // Restarting Android never clears accumulated failures or shortens an active lockout.
            if (attempts.bootCount != bootCount) {
                dao.saveAttempts(attempts.copy(bootCount = bootCount,
                    blockedUntilMs = SystemClock.elapsedRealtime() + cooldownMs(attempts.failures)))
            } else dao.saveAttempts(attempts)
        }
    }

    /** Crea la richiesta PIN con azione, revisione di stato e scadenza associate. */
    fun openPin(action: Action): PinRequest {
        val current = checkNotNull(state.value)
        return PinRequest(UUID.randomUUID().toString(), action, current.version,
            SystemClock.elapsedRealtime() + 20_000).also(gate::open)
    }

    /** Invalida richieste PIN, configurazione aperta e permessi di associazione già concessi. */
    fun cancelAccess() { gate.cancel(); configSession = null; enrollmentPermit = null }

    /** Verifica il PIN, applica il blocco dei tentativi e concede la sessione oppure esegue il cambio di armamento. */
    suspend fun authorize(request: PinRequest, pin: CharArray): PinResult = withContext(Dispatchers.IO) {
        try {
            mutex.withLock {
                val current = checkNotNull(dao.state())
                if (!gate.valid(request, current.version)) return@withLock PinResult("Richiesta annullata o scaduta")
                val attempts = dao.attempts() ?: PinAttempts(bootCount = bootCount)
                if (SystemClock.elapsedRealtime() < attempts.blockedUntilMs)
                    return@withLock PinResult("Troppi tentativi. Attendi e riprova.")
                val user = dao.credentials().firstOrNull { crypto.matches(pin, it) }
                if (!gate.valid(request, checkNotNull(dao.state()).version))
                    return@withLock PinResult("Richiesta annullata o scaduta")
                if (user == null) {
                    val failures = (attempts.failures + 1).coerceAtMost(20)
                    dao.saveAttempts(PinAttempts(failures = failures, bootCount = bootCount,
                        blockedUntilMs = SystemClock.elapsedRealtime() + cooldownMs(failures)))
                    return@withLock PinResult("PIN non valido")
                }
                if (!gate.consume(request, current.version)) return@withLock PinResult("Richiesta annullata o scaduta")
                var changedArmed: Boolean? = null
                db.withTransaction {
                    dao.saveAttempts(PinAttempts(bootCount = bootCount))
                    if (request.action != Action.SETTINGS) {
                        ensureQueueCapacity()
                        val next = transition(ArmedState(current.armed, current.version), request.action == Action.ARM, request.expectedVersion)
                        dao.save(current.copy(armed = next.armed, version = next.version))
                        if (next.version != current.version) {
                            changedArmed = next.armed
                            changeMovement(current.copy(armed = next.armed, version = next.version))
                        }
                        if (next.version != current.version) enqueue("arming_changed", current.deviceId, JSONObject()
                            .put("armed", next.armed).put("state_version", next.version)
                            .put("actor_user_id", user.userId).put("pin_credential_id", user.id).put("origin", "local_pin")
                            .also { addAccessRevision(it, user.id) })
                    }
                }
                changedArmed?.let { emitSound(if (it) FeedbackSound.ARMED else FeedbackSound.DISARMED) }
                if (request.action == Action.SETTINGS) {
                    val session = ConfigSession(UUID.randomUUID().toString(), user.userId, user.id, SystemClock.elapsedRealtime() + 120_000)
                    configSession = session
                    PinResult(session = session)
                } else PinResult()
            }
        } finally { pin.fill('\u0000') }
    }

    /** Controlla che l’operazione appartenga alla sessione PIN corrente e che l’abilitazione sia ancora valida. */
    private suspend fun checkSession(session: ConfigSession) {
        check(configSession == session && SystemClock.elapsedRealtime() < session.deadlineMs) { "Sessione scaduta" }
        check(dao.credentials().any { it.id == session.credentialId }) { "Accesso non più valido" }
    }

    /** Consente l’associazione cloud solo nelle condizioni di stato e di accesso previste. */
    suspend fun authorizeCloudEnrollment(session: ConfigSession?) = mutex.withLock {
        check(dao.state()?.armed == false) { "Lascia il sistema NON ATTIVO." }
        if (dao.credentials().isNotEmpty()) checkSession(checkNotNull(session) { "Inserisci il PIN per configurare il cloud." })
    }

    /** Verifica l’autorizzazione locale prima di aprire impostazioni Android collegate al pannello. */
    suspend fun validatePanelAccess(session: ConfigSession) = mutex.withLock { checkSession(session) }

    /** Salva le preferenze del pannello senza modificare stato e profilo GPS. */
    suspend fun savePanelSettings(session: ConfigSession, settings: PanelSettings) = mutex.withLock {
        checkSession(session)
        withContext(Dispatchers.IO) { panel.save(settings) }
    }

    /** Registra un PIN locale di prova dopo aver verificato lunghezza, duplicati e modalità di accesso.
     * Only debug builds can provision local identities until enrollment with the cloud exists. */
    suspend fun enroll(pin: CharArray, session: ConfigSession?, stillActive: () -> Boolean) = withContext(Dispatchers.IO) {
        try {
            mutex.withLock {
                check(BuildConfig.DEBUG) { "Provisioning cloud non ancora disponibile" }
                check(dao.accessPolicy()?.managed != true) { "Usa l’associazione PIN dal cloud" }
                require(pin.size == 6 && pin.all { it in '0'..'9' }) { "Servono 6 cifre" }
                val existing = dao.credentials()
                if (existing.isNotEmpty()) checkSession(checkNotNull(session))
                check(existing.none { crypto.matches(pin, it) }) { "Questo PIN è già assegnato" }
                val salt = crypto.salt()
                val verifier = crypto.seal(pin, salt)
                check(stillActive()) { "Inserimento annullato o scaduto" }
                if (existing.isNotEmpty()) checkSession(checkNotNull(session))
                dao.addCredential(PinCredential(UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                    "Gestore locale ${existing.size + 1}", salt, verifier))
            }
        } finally { pin.fill('\u0000') }
    }

    /** Salva gli intervalli GPS, aggiorna la revisione e accoda l’evento di configurazione. */
    suspend fun saveConfig(session: ConfigSession, config: TrackingConfig) = mutex.withLock {
        db.withTransaction {
            checkSession(session)
            ensureQueueCapacity()
            val current = checkNotNull(dao.state())
            val version = current.configVersion + 1
            dao.save(current.copy(armedIntervalMs = config.armedIntervalMs,
                disarmedIntervalMs = config.disarmedIntervalMs, configVersion = version))
            enqueue("configuration_changed", current.deviceId, JSONObject()
                .put("config_version", version).put("actor_user_id", session.userId)
                .also { addAccessRevision(it, session.credentialId) })
        }
    }

    /** Salva lo zoom iniziale senza far ripartire l’ascolto GPS. */
    suspend fun saveInitialMapZoom(session: ConfigSession, zoom: Double) = mutex.withLock {
        MapZoom.validate(zoom)
        db.withTransaction {
            checkSession(session)
            val current = checkNotNull(dao.state())
            // Local appearance only: do not change sampling, configVersion or the GPS outbox.
            dao.save(current.copy(initialMapZoom = zoom))
        }
    }

    /** Verifica PIN e condizioni locali prima di proseguire con un aggiornamento manuale. */
    suspend fun authorizeUpdate(session: ConfigSession) = mutex.withLock {
        checkSession(session)
        check(dao.state()?.armed == false) { "Disattiva il sistema prima di aggiornare" }
        check(phonePowerSample.value?.connected == true) { "Collega l’alimentazione prima di aggiornare" }
    }

    /** Controlla le condizioni di alimentazione e protezione usate dall’aggiornamento automatico.
     * The automatic-update preference replaces per-attempt PIN, never the state/power guard. */
    suspend fun authorizeAutomaticUpdate() = mutex.withLock {
        check(dao.state()?.armed == false) { "Disattiva il sistema prima di aggiornare" }
        check(phonePowerSample.value?.connected == true) { "Collega l’alimentazione prima di aggiornare" }
    }

    /** Salva la soglia per l’allarme della batteria del telefono dopo il controllo della sessione. */
    suspend fun savePhonePowerThreshold(session: ConfigSession, percent: Int) = mutex.withLock {
        require(percent in 1..95) { "Soglia consentita: 1–95%" }
        checkSession(session)
        dao.savePhonePower(checkNotNull(dao.phonePower()).copy(thresholdPercent = percent))
    }

    /** Applica la transizione dell’alimentazione e accoda, nella stessa operazione, gli eventi del relativo episodio.
     * Persistent latches and outbox events commit together, including when offline. */
    suspend fun recordPhonePower(sample: PhonePowerSample, nowMs: Long = SystemClock.elapsedRealtime(),
        currentBoot: Int = bootCount): PhonePowerProtection = mutex.withLock {
        db.withTransaction {
            val current = checkNotNull(dao.state())
            val before = checkNotNull(dao.phonePower())
            val transition = PhonePowerAlarm.step(before.state(), sample, current.armed, current.version,
                before.thresholdPercent, currentBoot, nowMs) { UUID.randomUUID().toString() }
            check(dao.queueCount() + transition.events.size <= 100_000) { "Coda piena: allarme alimentazione in attesa" }
            for (event in transition.events) enqueue("phone_power_alarm", current.deviceId, JSONObject()
                .put("episode_id", checkNotNull(transition.episodeId))
                .put("phase", event.name.lowercase(java.util.Locale.ROOT))
                .put("armed", current.armed).put("state_version", current.version)
                .put("armed_state_version", checkNotNull(transition.armedVersion))
                .put("external_power", sample.connected)
                .put("battery_percent", sample.percent ?: JSONObject.NULL)
                .put("threshold_percent", before.thresholdPercent).put("delay_seconds", 30))
            val after = before.withState(transition.state)
            if (after != before) dao.savePhonePower(after)
            after
        }
    }

    /** Salva criterio e soglie locali dell’allarme della batteria servizi. */
    suspend fun saveBatteryAlarm(session: ConfigSession, config: BatteryAlarmConfig) = mutex.withLock {
        db.withTransaction {
            checkSession(session)
            val before = checkNotNull(dao.batteryAlarm())
            if (before.config() != config) dao.saveBatteryAlarm(BatteryAlarmSettings(
                mode = config.mode.name, voltageMv = config.voltageMv, chargePercent = config.chargePercent))
        }
    }

    /** Valuta le letture BMS rispetto alle soglie, salva lo stato e pubblica il segnale locale soltanto dopo la scrittura.
     * Entry point for validated, fresh BMS readings; never uses the phone's battery or cached readings. */
    suspend fun recordServiceBattery(reading: ServiceBatteryReading) = mutex.withLock {
        val now = SystemClock.elapsedRealtime()
        if (reading.elapsedMs <= lastBatteryReadingMs || reading.elapsedMs < 0 || reading.elapsedMs > now ||
            now - reading.elapsedMs > BatteryAlarm.MAX_AGE_MS) return@withLock
        var started = false
        db.withTransaction {
            val settings = checkNotNull(dao.batteryAlarm())
            when (BatteryAlarm.evaluate(settings.config(), settings.latched, reading, now)) {
                BatteryAlarmChange.STARTED -> {
                    // Persist the alert and its latch together; delivery can wait for connectivity.
                    ensureQueueCapacity()
                    val current = checkNotNull(dao.state())
                    enqueue("service_battery_low", current.deviceId, JSONObject()
                        .put("source", "bms").put("mode", settings.mode.lowercase(java.util.Locale.ROOT))
                        .put("voltage_v", reading.voltageV?.takeIf { it.isFinite() && it > 0 && it <= 100 } ?: JSONObject.NULL)
                        .put("charge_percent", reading.chargePercent?.takeIf { it.isFinite() && it in 0.0..100.0 } ?: JSONObject.NULL)
                        .put("threshold_voltage_mv", settings.voltageMv).put("threshold_charge_percent", settings.chargePercent)
                        .put("elapsed_realtime_ms", reading.elapsedMs)
                        .put("armed", current.armed).put("state_version", current.version),
                        System.currentTimeMillis() - (now - reading.elapsedMs))
                    dao.saveBatteryAlarm(settings.copy(latched = true)); started = true
                }
                BatteryAlarmChange.CLEARED -> dao.saveBatteryAlarm(settings.copy(latched = false))
                BatteryAlarmChange.UNCHANGED -> Unit
            }
        }
        lastBatteryReadingMs = reading.elapsedMs
        if (started) emitSound(FeedbackSound.LOW_BATTERY)
    }

    /** Riproduce il suono di feedback in modo indipendente dalla persistenza dell’evento. */
    // Audio failure must never roll back or misreport an already committed state change.
    private fun emitSound(sound: FeedbackSound) { runCatching { feedback(sound) } }

    /** Salva il fix accettato, aggiorna la vista locale, accoda la posizione e valuta gli allarmi che dipendono da essa. */
    suspend fun recordPosition(location: Location, requested: DeviceState) = mutex.withLock {
        db.withTransaction {
            val current = checkNotNull(dao.state())
            if (current.version != requested.version || current.configVersion != requested.configVersion) return@withTransaction false
            ensureQueueCapacity()
            require(location.latitude.isFinite() && location.longitude.isFinite() && location.accuracy.isFinite())
            val id = UUID.randomUUID().toString()
            val bootId = "${current.deviceId}:$bootCount"
            val payload = JSONObject().put("latitude", location.latitude).put("longitude", location.longitude)
                .put("accuracy_m", location.accuracy.toDouble()).put("elapsed_realtime_ns", location.elapsedRealtimeNanos)
                .put("armed", current.armed).put("state_version", current.version).put("config_version", current.configVersion)
            dao.enqueue(OutboxEvent(id, "position", location.time, envelope(id, current.deviceId, bootId, location.time, "position", payload).toString()))
            dao.insertPosition(Position(id, location.latitude, location.longitude, location.accuracy, location.time,
                location.elapsedRealtimeNanos, bootId, current.armed, current.version, current.configVersion))
            dao.trimRecentPositions()
            val protection = checkNotNull(dao.movement())
            val before = protection.state()
            if (current.armed && before.stateVersion == current.version) {
                val next = MovementAlarm.accept(before, protection.config(),
                    MovementFix(location.latitude, location.longitude, location.accuracy.toDouble(),
                        location.elapsedRealtimeNanos / 1_000_000), SystemClock.elapsedRealtime())
                if (next != before) dao.saveMovement(protection.withState(next))
                if (next.phase == MovementPhase.ALARM && before.phase != MovementPhase.ALARM)
                    enqueueMovement(current, protection.radiusM, next, "started")
            }
            updateGpsWatch(current, SystemClock.elapsedRealtime(), true, GpsWatchFix(location.elapsedRealtimeNanos / 1_000_000, location.accuracy.toDouble()))
            true
        }
    }

    /** Salva il raggio consentito per il rilevamento spostamento dopo la verifica della sessione. */
    suspend fun saveMovementRadius(session: ConfigSession, radiusM: Int) = mutex.withLock {
        MovementConfig(radiusM)
        db.withTransaction {
            checkSession(session)
            check(dao.state()?.armed == false) { "Disattiva il sistema prima di cambiare il raggio" }
            dao.saveMovement(checkNotNull(dao.movement()).copy(radiusM = radiusM))
        }
    }

    /** Aggiorna lo stato di acquisizione del riferimento anche quando non arrivano nuovi fix.
     * Called periodically even with no fixes: stale GPS must not look like active protection. */
    suspend fun refreshMovementHealth() = mutex.withLock {
        db.withTransaction {
            val protection = dao.movement() ?: return@withTransaction
            val before = protection.state()
            val next = MovementAlarm.tick(before, SystemClock.elapsedRealtime(),
                trackingActive.value && trackingStatus.value == "GPS attivo")
            if (next != before) dao.saveMovement(protection.withState(next))
            updateGpsWatch(checkNotNull(dao.state()), SystemClock.elapsedRealtime(), trackingActive.value && trackingStatus.value == "GPS attivo")
        }
    }

    /** Applica al rilevatore di spostamento una transizione persistente coerente con l’armamento. */
    private suspend fun changeMovement(current: DeviceState) {
        val protection = checkNotNull(dao.movement())
        val before = protection.state()
        if (!current.armed && before.phase == MovementPhase.ALARM)
            enqueueMovement(current, protection.radiusM, before, "ended")
        val next = if (current.armed) MovementAlarm.start(current.version, UUID.randomUUID().toString(),
            "${current.deviceId}:$bootCount", SystemClock.elapsedRealtime()) else MovementState()
        dao.saveMovement(protection.withState(next))
        updateGpsWatch(current, SystemClock.elapsedRealtime(), trackingActive.value && trackingStatus.value == "GPS attivo")
    }

    /** Aggiorna le soglie della sorveglianza GPS rispettando le condizioni richieste dallo stato locale. */
    suspend fun saveGpsWatchConfig(session: ConfigSession, config: GpsWatchConfig) = mutex.withLock {
        checkSession(session)
        check(dao.state()?.armed == false) { "Disattiva il sistema prima di cambiare i tempi GPS" }
        val before = checkNotNull(dao.gpsWatch())
        dao.saveGpsWatch(before.copy(absentSeconds=config.absentSeconds, degradedSeconds=config.degradedSeconds,
            acquisitionSeconds=config.acquisitionSeconds, recoverySeconds=config.recoverySeconds,
            moderateAccuracyM=config.moderateAccuracyM, severeAccuracyM=config.severeAccuracyM,
            severeSeconds=config.severeSeconds, moderateCooldownSeconds=config.moderateCooldownSeconds,
            notifyRecovery=config.notifyRecovery))
    }

    /** Salva l’esito di una valutazione GPS e gli eventi di episodio generati nella stessa transazione.
     * Caller holds the repository lock and Room transaction; events and state are atomic. */
    private suspend fun updateGpsWatch(current: DeviceState, nowMs: Long, available: Boolean, fix: GpsWatchFix? = null) {
        val before = dao.gpsWatch() ?: return
        val movement = checkNotNull(dao.movement())
        val old = before.state()
        val transition = GpsWatch.step(old,before.config(),current.armed,current.version,bootCount,nowMs,
            available,movement.state().reference != null,fix) { UUID.randomUUID().toString() }
        check(dao.queueCount() + transition.events.size <= 100_000) { "Coda piena: avviso GPS in attesa" }
        for (event in transition.events) {
            val diagnostic = if(event.phase == "closed") old else transition.state
            enqueue("gps_watch_alarm",current.deviceId,JSONObject().put("episode_id",event.episodeId)
                .put("phase",event.phase).put("reason",event.reason).put("armed",current.armed)
                .put("state_version",current.version).put("armed_state_version",event.armedVersion)
                .put("last_fix_age_seconds",if(diagnostic.boot == bootCount && diagnostic.lastFixMs >= 0) (nowMs-diagnostic.lastFixMs).coerceAtLeast(0)/1000 else JSONObject.NULL)
                .put("accuracy_m",diagnostic.accuracyM ?: JSONObject.NULL).put("max_accuracy_m",before.moderateAccuracyM)
                .put("severe_accuracy_m",before.severeAccuracyM).put("severe_seconds",before.severeSeconds)
                .put("movement_max_accuracy_m",movement.config().maxAccuracyM).put("severity",event.severity)
                .put("moderate_cooldown_seconds",before.moderateCooldownSeconds).put("notify_recovery",before.notifyRecovery)
                .put("absent_seconds",before.absentSeconds).put("degraded_seconds",before.degradedSeconds)
                .put("acquisition_seconds",before.acquisitionSeconds).put("recovery_seconds",before.recoverySeconds))
        }
        val after = before.withState(transition.state)
        if (after != before) dao.saveGpsWatch(after)
    }

    /** Inserisce in coda l’apertura o la chiusura dell’allarme con riferimento all’episodio. */
    private suspend fun enqueueMovement(current: DeviceState, radius: Int, s: MovementState, phase: String) {
        enqueue("movement_alarm", current.deviceId, JSONObject().put("episode_id", s.episodeId)
            .put("phase", phase).put("reason", if (phase == "started") "displacement" else "disarmed")
            .put("armed_state_version", s.stateVersion).put("state_version", current.version)
            .put("radius_m", radius).put("distance_m", s.distanceM)
            .put("reference_accuracy_m", checkNotNull(s.reference).accuracyM).put("accuracy_m", s.accuracyM))
    }

    /** Crea o recupera un batch stabile per la corsia richiesta, conservando identità e contenuto per i retry. */
    suspend fun delivery(lane: String): Delivery? = db.withTransaction {
        require(lane in listOf("events", "telemetry"))
        dao.pendingDelivery(lane)?.let { return@withTransaction it }
        val events = dao.unbatched(lane == "telemetry")
        if (events.isEmpty()) return@withTransaction null
        val id = UUID.randomUUID().toString()
        val envelope = JSONObject().put("schema_version", 1).put("batch_id", id)
            .put("device_id", checkNotNull(dao.state()).deviceId).put("lane", lane)
            .put("events", JSONArray().also { array -> events.forEach { array.put(JSONObject(it.payload)) } })
        Delivery(id, lane, envelope.toString()).also {
            dao.addDelivery(it)
            dao.addDeliveryItems(events.map { event -> DeliveryItem(event.eventId, id) })
        }
    }

    /** Applica la ricevuta del server al batch corrispondente e conserva o isola gli eventi in caso di esito negativo. */
    suspend fun receipt(reference: String, status: String, reason: String) = db.withTransaction {
        if (status == "command_result_recorded") {
            dao.acknowledgeResult(reference)
            return@withTransaction
        }
        val batch = dao.delivery(reference) ?: return@withTransaction
        if (batch.status != "pending") return@withTransaction
        if (status == "rejected") dao.quarantine(reference, reason.take(80))
        else if (status == (if (batch.lane == "telemetry") "stored" else "event_recorded")) {
            dao.acknowledgeEvents(reference)
            dao.deleteDeliveryItems(reference)
            dao.deleteDelivery(reference)
        }
    }

    /** Valida ed esegue il comando remoto una sola volta e conserva l’esito per i successivi replay. */
    suspend fun applyRemote(command: RemoteCommand, serverNowMs: Long?) = mutex.withLock {
        var changedArmed: Boolean? = null
        db.withTransaction {
            val current = checkNotNull(dao.state())
            require(command.deviceId == current.deviceId) { "Destinatario non valido" }
            dao.remoteResult(command.id)?.let {
                require(it.fingerprint == command.fingerprint()) { "Identificativo comando riutilizzato" }
                dao.replayResult(command.id)
                return@withTransaction
            }
            var reason = command.rejection(ArmedState(current.armed, current.version), current.lastRemoteRevision, serverNowMs)
            if (reason == null && command.armed != current.armed && dao.queueCount() >= 100_000) reason = "queue_full"
            val applied = reason == null
            val next = if (applied) transition(ArmedState(current.armed, current.version), command.armed, command.expectedVersion)
                       else ArmedState(current.armed, current.version)
            val changed = next.version != current.version
            if (changed) {
                changedArmed = next.armed
                changeMovement(current.copy(armed = next.armed, version = next.version))
            }
            if (changed) enqueue("arming_changed", current.deviceId, JSONObject()
                .put("armed", next.armed).put("state_version", next.version).put("actor_user_id", command.actorId)
                .put("command_id", command.id).put("origin", "remote"))
            dao.save(current.copy(armed = next.armed, version = next.version,
                lastRemoteRevision = maxOf(current.lastRemoteRevision, command.revision)))
            val result = JSONObject().put("schema_version", 1).put("device_id", current.deviceId)
                .put("command_id", command.id).put("revision", command.revision)
                .put("outcome", if (applied) "applied" else "rejected")
                .put("reason", reason ?: if (changed) "changed" else "unchanged")
                .put("armed", next.armed).put("state_version", next.version)
            dao.addRemoteResult(RemoteResult(command.id, command.fingerprint(), result.toString(), next.version, applied))
        }
        changedArmed?.let { emitSound(if (it) FeedbackSound.ARMED else FeedbackSound.DISARMED) }
    }

    /** Restituisce gli esiti di comando che attendono ancora una conferma applicativa. */
    suspend fun pendingRemoteResults() = dao.pendingResults().filter {
        !it.applied || (trackingAppliedVersion.value?.let { version -> version >= it.stateVersion } == true)
    }

    /** Serializza stato, revisioni e diagnostica nel formato MQTT e collega la risposta al messaggio inviato. */
    suspend fun cloudSnapshot(sessionId: String, sessionStartedAt: String, sequence: Long, messageId: String): String = mutex.withLock {
        val current = checkNotNull(dao.state())
        val protection = checkNotNull(dao.movement())
        val movement = MovementAlarm.tick(protection.state(), SystemClock.elapsedRealtime(),
            trackingActive.value && trackingStatus.value == "GPS attivo")
        JSONObject().put("schema_version", 1).put("device_id", current.deviceId).put("message_id", messageId)
            .put("session_id", sessionId).put("session_started_at", sessionStartedAt).put("sequence", sequence)
            .put("observed_at", Instant.now().toString()).put("armed", current.armed).put("state_version", current.version)
            .put("config_version", current.configVersion).put("tracking_active", trackingActive.value)
            .put("tracking_state_version", trackingAppliedVersion.value ?: JSONObject.NULL)
            .put("queue_count", dao.queueCount())
            .put("phone_power_status", JSONObject().put("external_power", phonePowerSample.value?.connected ?: JSONObject.NULL)
                .put("battery_percent", phonePowerSample.value?.percent ?: JSONObject.NULL)
                .put("threshold_percent", dao.phonePower()?.thresholdPercent ?: PhonePowerAlarm.DEFAULT_THRESHOLD)
                .put("loss_alarm", dao.phonePower()?.lossReported ?: false)
                .put("low_alarm", dao.phonePower()?.lowReported ?: false))
            .put("movement_status", JSONObject().put("phase", movement.phase.name.lowercase(java.util.Locale.ROOT))
                .put("radius_m", protection.radiusM)
                .put("armed_state_version", if (current.armed) movement.stateVersion else JSONObject.NULL)).toString()
    }

    /** Aggiunge al payload le informazioni sulla revisione di accesso applicata localmente. */
    private suspend fun addAccessRevision(payload: JSONObject, credentialId: String) {
        if (dao.accessPolicy()?.managed == true) payload.put("access_revision", dao.accessPolicy()!!.revision)
            .put("pin_credential_id", credentialId)
    }

    /** Sostituisce le concessioni locali con una revisione valida e revoca i PIN disabilitati dal server. */
    suspend fun applyAccessPolicy(deviceId: String, revision: Long, grants: List<AccessGrant>, fingerprint: String) = mutex.withLock {
        db.withTransaction {
            require(deviceId == dao.state()!!.deviceId && revision >= 0 && grants.size <= 20)
            require(grants.map { it.id }.distinct().size == grants.size && grants.map { it.userId }.distinct().size == grants.size)
            val before = dao.accessPolicy() ?: AccessPolicy()
            require(revision >= before.revision) { "Policy precedente rifiutata" }
            require(before.fingerprint.isEmpty() || revision != before.revision || fingerprint == before.fingerprint) { "Policy incoerente" }
            val previous = dao.accessGrants()
            // Grant identities cannot be reassigned to another cloud user.
            grants.forEach { next -> require(previous.none { it.id == next.id && it.userId != next.userId }) }
            previous.filter { old -> grants.none { it.id == old.id } }.forEach { dao.deleteCredential(it.id) }
            dao.clearAccessGrants()
            dao.insertAccessGrants(grants)
            grants.forEach { dao.updateCredentialLabel(it.id, it.label) }
            dao.saveAccessPolicy(before.copy(revision = revision, syncedAtMs = System.currentTimeMillis(), fingerprint = fingerprint))
            if (before.revision != revision || (before.fingerprint.isNotEmpty() && before.fingerprint != fingerprint)) {
                gate.cancel(); configSession = null
                if (grants.none { it.id == enrollmentPermit?.grantId }) enrollmentPermit = null
                accessGeneration.value++
            }
        }
    }

    /** Restituisce la revisione e le concessioni installate da confermare al servizio cloud. */
    suspend fun installedAccess(): Pair<Long, List<String>> = db.withTransaction {
        val grants = dao.accessGrants().map { it.id }.toSet()
        (dao.accessPolicy()?.revision ?: 0) to dao.credentials().filter { it.id in grants }.map { it.id }
    }

    /** Crea il permesso temporaneo necessario per associare un PIN alla concessione ricevuta dal server. */
    suspend fun allowEnrollment(grantId: String, userId: String): EnrollmentPermit = mutex.withLock {
        val grant = dao.accessGrants().single { it.id == grantId && it.userId == userId }
        EnrollmentPermit(UUID.randomUUID().toString(), grant.id, grant.label, SystemClock.elapsedRealtime() + 60_000)
            .also { enrollmentPermit = it }
    }

    /** Verifica identità e scadenza del permesso corrente di associazione PIN. */
    private suspend fun checkPermit(permit: EnrollmentPermit): AccessGrant {
        check(enrollmentPermit == permit && SystemClock.elapsedRealtime() < permit.deadlineMs) { "Associazione scaduta" }
        return checkNotNull(dao.accessGrants().find { it.id == permit.grantId }) { "Abilitazione revocata" }
    }

    /** Associa un PIN locale già esistente alla concessione cloud quando consentito dal flusso di migrazione. */
    suspend fun bindCurrentPin(permit: EnrollmentPermit, session: ConfigSession) = mutex.withLock {
        db.withTransaction {
            checkSession(session)
            val grant = checkPermit(permit)
            check(dao.accessPolicy()?.managed != true) { "Il PIN è già gestito dal cloud" }
            val current = dao.credentials().single { it.id == session.credentialId }
            dao.deleteCredential(current.id)
            dao.addCredential(current.copy(id = grant.id, userId = grant.userId, label = grant.label))
            dao.saveAccessPolicy(dao.accessPolicy()!!.copy(managed = true))
        }
        cancelAccess(); accessGeneration.value++
    }

    /** Registra un nuovo verificatore PIN associato a una concessione cloud valida. */
    suspend fun enrollCloud(pin: CharArray, permit: EnrollmentPermit, stillActive: () -> Boolean) = withContext(Dispatchers.IO) {
        try {
            mutex.withLock {
                require(pin.size == 6 && pin.all { it in '0'..'9' }) { "Servono 6 cifre" }
                val grant = checkPermit(permit)
                check(dao.credentials().none { it.id == grant.id }) { "PIN già installato: revocalo dal cloud per sostituirlo" }
                check(dao.credentials().none { crypto.matches(pin, it) }) { "Questo PIN è già assegnato" }
                val salt = crypto.salt()
                val sealed = crypto.seal(pin, salt)
                check(stillActive()) { "Inserimento annullato o scaduto" }
                checkPermit(permit)
                db.withTransaction {
                    dao.addCredential(PinCredential(grant.id, grant.userId, grant.label, salt, sealed))
                    dao.saveAccessPolicy(dao.accessPolicy()!!.copy(managed = true))
                }
                cancelAccess(); accessGeneration.value++
            }
        } finally { pin.fill('\u0000') }
    }

    /** Blocca nuove scritture quando la coda raggiunge il limite, proteggendo gli eventi già salvati. */
    private suspend fun ensureQueueCapacity() {
        check(dao.queueCount() < 100_000) { "Coda piena: acquisizione sospesa, dati conservati" }
    }
    /** Costruisce l’evento versionato e lo scrive nella corsia locale appropriata. */
    private suspend fun enqueue(kind: String, deviceId: String, payload: JSONObject, time: Long = System.currentTimeMillis()) {
        val id = UUID.randomUUID().toString()
        dao.enqueue(OutboxEvent(id, kind, time, envelope(id, deviceId, "$deviceId:$bootCount", time, kind, payload).toString()))
    }
    /** Compone i metadati comuni del messaggio, inclusi identità, ora, tipo e versione di schema. */
    private fun envelope(id: String, deviceId: String, bootId: String, time: Long, kind: String, payload: JSONObject) =
        JSONObject().put("schema_version", 1).put("event_id", id).put("device_id", deviceId)
            .put("boot_id", bootId).put("observed_at", Instant.ofEpochMilli(time).toString()).put("type", kind).put("payload", payload)
}
