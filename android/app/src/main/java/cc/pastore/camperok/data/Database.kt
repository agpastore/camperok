package cc.pastore.camperok.data

import androidx.room.*
import cc.pastore.camperok.core.MapZoom
import cc.pastore.camperok.core.BatteryAlarmConfig
import cc.pastore.camperok.core.BatteryAlarmMode
import kotlinx.coroutines.flow.Flow

/** Stato persistente del telefono, con identità cloud, configurazione GPS e revisione dell’armamento. */
@Entity(tableName = "device_state")
data class DeviceState(
    @PrimaryKey val id: Int = 1,
    val armed: Boolean = false,
    val version: Long = 0,
    val armedIntervalMs: Long = 5_000,
    val disarmedIntervalMs: Long = 30_000,
    val configVersion: Long = 1,
    val deviceId: String,
    @ColumnInfo(defaultValue = "5.5") val initialMapZoom: Double = MapZoom.DEFAULT,
    @ColumnInfo(defaultValue = "0") val lastRemoteRevision: Long = 0,
)

/** Batch persistente che conserva identificativo, corsia e contenuto durante i ritentativi. */
@Entity(tableName = "deliveries")
data class Delivery(@PrimaryKey val batchId: String, val lane: String, val payload: String,
                    val status: String = "pending", val reason: String = "")

/** Rappresenta configurazione persistente e stato dell’ultimo episodio della batteria servizi. */
@Entity(tableName = "battery_alarm_settings")
data class BatteryAlarmSettings(
    @PrimaryKey val id: Int = 1,
    val mode: String = BatteryAlarmMode.OFF.name,
    val voltageMv: Int = 12_000,
    val chargePercent: Int = 20,
    val latched: Boolean = false,
) {
    /** Ricostruisce criterio e soglie dell’allarme servizi dalla riga persistente di Room. */
    fun config() = BatteryAlarmConfig(BatteryAlarmMode.valueOf(mode), voltageMv, chargePercent)
}

/** Collega gli eventi della coda al batch che li sta consegnando. */
@Entity(tableName = "delivery_items", indices = [Index("batchId")])
data class DeliveryItem(@PrimaryKey val eventId: String, val batchId: String)

/** Esito persistente di un comando remoto da riconsegnare allo stesso identificativo. */
@Entity(tableName = "remote_results")
data class RemoteResult(@PrimaryKey val commandId: String, val fingerprint: String, val payload: String,
                        val stateVersion: Long, val applied: Boolean, val acknowledged: Boolean = false)

/** Evento locale in attesa di ricevuta applicativa, con corsia e payload. */
@Entity(tableName = "outbox", indices = [Index("observedAtMs")])
data class OutboxEvent(
    @PrimaryKey val eventId: String,
    val kind: String,
    val observedAtMs: Long,
    val payload: String,
)

/** Posizione acquisita dal telefono con coordinate, accuratezza, riferimenti temporali e revisioni attive al fix. */
@Entity(tableName = "positions")
data class Position(
    @PrimaryKey val eventId: String,
    val latitude: Double,
    val longitude: Double,
    val accuracyM: Float,
    val observedAtMs: Long,
    val elapsedNanos: Long,
    val bootId: String,
    val armed: Boolean,
    val stateVersion: Long,
    val configVersion: Long,
)

/** Verificatore PIN cifrato, sale e riferimenti all’eventuale concessione cloud. */
@Entity(tableName = "pin_credentials")
data class PinCredential(
    @PrimaryKey val id: String,
    val userId: String,
    val label: String,
    val salt: ByteArray,
    val encryptedVerifier: ByteArray,
)

/** Contatore persistente dei tentativi PIN e dello stato di blocco temporaneo. */
@Entity(tableName = "pin_attempts")
data class PinAttempts(
    @PrimaryKey val id: Int = 1,
    val failures: Int = 0,
    val blockedUntilMs: Long = 0,
    val bootCount: Int = 0,
)

/** Revisione locale della gestione PIN ricevuta dal server. */
@Entity(tableName = "access_policy")
data class AccessPolicy(@PrimaryKey val id: Int = 1, val revision: Long = 0, val managed: Boolean = false,
    val syncedAtMs: Long = 0, val fingerprint: String = "")

/** Concessione cloud a cui il telefono può associare un verificatore PIN. */
@Entity(tableName = "access_grants")
data class AccessGrant(@PrimaryKey val id: String, val userId: String, val label: String)

/** Definisce le letture e le scritture Room per stato, posizioni, PIN, consegne ed esiti remoti. */
@Dao
interface CamperDao {
    /** Osserva lo stato della sorveglianza GPS e pubblica ogni aggiornamento nel flusso. */
    @Query("SELECT * FROM gps_watch_protection WHERE id = 1") fun observeGpsWatch(): Flow<GpsWatchProtection?>
    /** Legge lo stato della sorveglianza GPS secondo i filtri di questa query. */
    @Query("SELECT * FROM gps_watch_protection WHERE id = 1") suspend fun gpsWatch(): GpsWatchProtection?
    /** Scrive in Room il record passato dal repository durante la transazione chiamante. */
    @Upsert suspend fun saveGpsWatch(settings: GpsWatchProtection)
    /** Osserva lo stato dell’alimentazione e pubblica ogni aggiornamento nel flusso. */
    @Query("SELECT * FROM phone_power_protection WHERE id = 1") fun observePhonePower(): Flow<PhonePowerProtection?>
    /** Legge lo stato dell’alimentazione secondo i filtri di questa query. */
    @Query("SELECT * FROM phone_power_protection WHERE id = 1") suspend fun phonePower(): PhonePowerProtection?
    /** Scrive in Room il record passato dal repository durante la transazione chiamante. */
    @Upsert suspend fun savePhonePower(settings: PhonePowerProtection)
    /** Osserva lo stato della protezione spostamento e pubblica ogni aggiornamento nel flusso. */
    @Query("SELECT * FROM movement_protection WHERE id = 1") fun observeMovement(): Flow<MovementProtection?>
    /** Legge lo stato della protezione spostamento secondo i filtri di questa query. */
    @Query("SELECT * FROM movement_protection WHERE id = 1") suspend fun movement(): MovementProtection?
    /** Scrive in Room il record passato dal repository durante la transazione chiamante. */
    @Upsert suspend fun saveMovement(settings: MovementProtection)
    /** Osserva la configurazione della batteria servizi e pubblica ogni aggiornamento nel flusso. */
    @Query("SELECT * FROM battery_alarm_settings WHERE id = 1") fun observeBatteryAlarm(): Flow<BatteryAlarmSettings?>
    /** Legge la configurazione della batteria servizi secondo i filtri di questa query. */
    @Query("SELECT * FROM battery_alarm_settings WHERE id = 1") suspend fun batteryAlarm(): BatteryAlarmSettings?
    /** Scrive in Room il record passato dal repository durante la transazione chiamante. */
    @Upsert suspend fun saveBatteryAlarm(settings: BatteryAlarmSettings)
    /** Osserva lo stato del telefono e pubblica ogni aggiornamento nel flusso. */
    @Query("SELECT * FROM device_state WHERE id = 1") fun observeState(): Flow<DeviceState?>
    /** Legge lo stato del telefono secondo i filtri di questa query. */
    @Query("SELECT * FROM device_state WHERE id = 1") suspend fun state(): DeviceState?
    /** Scrive in Room il record passato dal repository durante la transazione chiamante. */
    @Upsert suspend fun save(state: DeviceState)
    /** Scrive in Room il record passato dal repository durante la transazione chiamante. */
    @Insert suspend fun enqueue(event: OutboxEvent)
    /** Osserva la coda Room degli eventi e pubblica ogni aggiornamento nel flusso. */
    @Query("SELECT COUNT(*) FROM outbox") fun observeQueueCount(): Flow<Int>
    /** Legge la coda Room degli eventi secondo i filtri di questa query. */
    @Query("SELECT COUNT(*) FROM outbox") suspend fun queueCount(): Int
    /** Scrive in Room il record passato dal repository durante la transazione chiamante. */
    @Insert suspend fun insertPosition(position: Position)
    /** Osserva la registrazione delle posizioni GPS e pubblica ogni aggiornamento nel flusso. */
    @Query("SELECT * FROM positions ORDER BY observedAtMs DESC LIMIT 1") fun observePosition(): Flow<Position?>
    /** Aggiorna la registrazione delle posizioni GPS rimuovendo i record selezionati. */
    @Query("DELETE FROM positions WHERE eventId NOT IN (SELECT eventId FROM positions ORDER BY observedAtMs DESC LIMIT 2000)") suspend fun trimRecentPositions()
    /** Legge la tabella `pin_credentials` secondo i filtri di questa query. */
    @Query("SELECT * FROM pin_credentials WHERE COALESCE((SELECT managed FROM access_policy WHERE id=1), 0)=0 OR id IN (SELECT id FROM access_grants) ORDER BY label") suspend fun credentials(): List<PinCredential>
    /** Osserva la tabella `pin_credentials` e pubblica ogni aggiornamento nel flusso. */
    @Query("SELECT COUNT(*) FROM pin_credentials WHERE COALESCE((SELECT managed FROM access_policy WHERE id=1), 0)=0 OR id IN (SELECT id FROM access_grants)") fun observeCredentialCount(): Flow<Int>
    /** Scrive in Room il record passato dal repository durante la transazione chiamante. */
    @Insert suspend fun addCredential(credential: PinCredential)
    /** Aggiorna la tabella `pin_credentials` rimuovendo i record selezionati. */
    @Query("DELETE FROM pin_credentials WHERE id=:id") suspend fun deleteCredential(id: String)
    /** Scrive in Room la tabella `pin_credentials` durante la transazione chiamante. */
    @Query("UPDATE pin_credentials SET label=:label WHERE id=:id") suspend fun updateCredentialLabel(id: String, label: String)
    /** Legge la revisione di accesso applicata secondo i filtri di questa query. */
    @Query("SELECT * FROM access_policy WHERE id=1") suspend fun accessPolicy(): AccessPolicy?
    /** Osserva la revisione di accesso applicata e pubblica ogni aggiornamento nel flusso. */
    @Query("SELECT * FROM access_policy WHERE id=1") fun observeAccessPolicy(): Flow<AccessPolicy?>
    /** Scrive in Room il record passato dal repository durante la transazione chiamante. */
    @Upsert suspend fun saveAccessPolicy(policy: AccessPolicy)
    /** Legge le concessioni PIN sincronizzate secondo i filtri di questa query. */
    @Query("SELECT * FROM access_grants ORDER BY label") suspend fun accessGrants(): List<AccessGrant>
    /** Osserva le concessioni PIN sincronizzate e pubblica ogni aggiornamento nel flusso. */
    @Query("SELECT * FROM access_grants ORDER BY label") fun observeAccessGrants(): Flow<List<AccessGrant>>
    /** Aggiorna le concessioni PIN sincronizzate rimuovendo i record selezionati. */
    @Query("DELETE FROM access_grants") suspend fun clearAccessGrants()
    /** Scrive in Room il record passato dal repository durante la transazione chiamante. */
    @Insert suspend fun insertAccessGrants(grants: List<AccessGrant>)
    /** Legge il contatore dei tentativi PIN secondo i filtri di questa query. */
    @Query("SELECT * FROM pin_attempts WHERE id = 1") suspend fun attempts(): PinAttempts?
    /** Scrive in Room il record passato dal repository durante la transazione chiamante. */
    @Upsert suspend fun saveAttempts(attempts: PinAttempts)
    /** Legge i batch in consegna secondo i filtri di questa query. */
    @Query("SELECT * FROM deliveries WHERE lane = :lane AND status = 'pending' LIMIT 1") suspend fun pendingDelivery(lane: String): Delivery?
    /** Legge i batch in consegna secondo i filtri di questa query. */
    @Query("SELECT * FROM deliveries WHERE batchId = :id") suspend fun delivery(id: String): Delivery?
    /** Legge la coda Room degli eventi secondo i filtri di questa query. */
    @Query("SELECT * FROM outbox WHERE ((kind IN ('position', 'solar_reading', 'charger_reading', 'bms_reading')) = :positions) AND eventId NOT IN (SELECT eventId FROM delivery_items) ORDER BY observedAtMs, eventId LIMIT 32")
    suspend fun unbatched(positions: Boolean): List<OutboxEvent>
    /** Scrive in Room il record passato dal repository durante la transazione chiamante. */
    @Insert suspend fun addDelivery(delivery: Delivery)
    /** Scrive in Room il record passato dal repository durante la transazione chiamante. */
    @Insert suspend fun addDeliveryItems(items: List<DeliveryItem>)
    /** Aggiorna la coda Room degli eventi dopo l’esito previsto dal protocollo. */
    @Query("DELETE FROM outbox WHERE eventId IN (SELECT eventId FROM delivery_items WHERE batchId = :id)") suspend fun acknowledgeEvents(id: String)
    /** Aggiorna i riferimenti agli eventi dei batch rimuovendo i record selezionati. */
    @Query("DELETE FROM delivery_items WHERE batchId = :id") suspend fun deleteDeliveryItems(id: String)
    /** Aggiorna i batch in consegna rimuovendo i record selezionati. */
    @Query("DELETE FROM deliveries WHERE batchId = :id") suspend fun deleteDelivery(id: String)
    /** Aggiorna i batch in consegna dopo l’esito previsto dal protocollo. */
    @Query("UPDATE deliveries SET status = 'quarantined', reason = :reason WHERE batchId = :id") suspend fun quarantine(id: String, reason: String)
    /** Osserva i batch in consegna e pubblica ogni aggiornamento nel flusso. */
    @Query("SELECT COUNT(*) FROM deliveries WHERE status = 'quarantined'") fun observeQuarantineCount(): Flow<Int>
    /** Legge gli esiti dei comandi remoti secondo i filtri di questa query. */
    @Query("SELECT * FROM remote_results WHERE commandId = :id") suspend fun remoteResult(id: String): RemoteResult?
    /** Scrive in Room il record passato dal repository durante la transazione chiamante. */
    @Insert suspend fun addRemoteResult(result: RemoteResult)
    /** Legge gli esiti dei comandi remoti secondo i filtri di questa query. */
    @Query("SELECT * FROM remote_results WHERE acknowledged = 0 LIMIT 32") suspend fun pendingResults(): List<RemoteResult>
    /** Aggiorna gli esiti dei comandi remoti dopo l’esito previsto dal protocollo. */
    @Query("UPDATE remote_results SET acknowledged = 1 WHERE commandId = :id") suspend fun acknowledgeResult(id: String)
    /** Aggiorna gli esiti dei comandi remoti dopo l’esito previsto dal protocollo. */
    @Query("UPDATE remote_results SET acknowledged = 0 WHERE commandId = :id") suspend fun replayResult(id: String)
}

/** Riunisce le entità Room e le migrazioni che preservano le installazioni esistenti. */
@Database(entities = [GpsWatchProtection::class, PhonePowerProtection::class, MovementProtection::class, DeviceState::class, OutboxEvent::class, Position::class, PinCredential::class, PinAttempts::class,
    Delivery::class, DeliveryItem::class, RemoteResult::class, BatteryAlarmSettings::class, AccessPolicy::class, AccessGrant::class],
    version = 9, exportSchema = true, autoMigrations = [AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3), AutoMigration(from = 3, to = 4), AutoMigration(from = 4, to = 5), AutoMigration(from = 5, to = 6), AutoMigration(from = 6, to = 7), AutoMigration(from = 7, to = 8), AutoMigration(from = 8, to = 9)])
abstract class CamperDatabase : RoomDatabase() { /* Espone il DAO per accedere alle tabelle di CamperOk. */ abstract fun camperDao(): CamperDao }
