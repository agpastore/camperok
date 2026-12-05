package cc.pastore.camperok

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.pastore.camperok.data.CamperDatabase
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Suite di regressione dedicata a migrazione Room. */
@RunWith(AndroidJUnit4::class)
class DatabaseMigrationTest {
    /** Verifica la conservazione dei dati e dello stato già registrati e il controllo dei permessi e dell’identità associata all’operazione. */
    @Test fun addingZoomPreservesArmingPinAndQueuedEvents() = verifyMigration(1)
    /** Verifica la conservazione dei dati e dello stato già registrati. */
    @Test fun addingBatterySettingsPreservesTheCurrentV3Archive() = verifyMigration(3)
    /** Verifica la conservazione dei dati e dello stato già registrati. */
    @Test fun addingCloudAccessPreservesTheCurrentV4Archive() = verifyMigration(4)

    /** Verifica la conservazione dei dati e dello stato già registrati. */
    @Test fun addingMovementPreservesTheCurrentV5Archive() = verifyMigration(5)

    /** Ricava il valore da usare nel passaggio successivo del flusso per migrazione Room. */
    private fun verifyMigration(fromVersion: Int) = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "zoom-migration-${UUID.randomUUID()}.db"
        val file = context.getDatabasePath(name)
        file.parentFile!!.mkdirs()
        // Recreate the exported v1 archive, then open it with the production Room builder.
        val schema = instrumentation.context.assets.open("${CamperDatabase::class.java.name}/$fromVersion.json").use {
            JSONObject(it.bufferedReader().readText()).getJSONObject("database")
        }
        try {
            SQLiteDatabase.openOrCreateDatabase(file, null).use { old ->
                val entities = schema.getJSONArray("entities")
                for (i in 0 until entities.length()) {
                    val entity = entities.getJSONObject(i)
                    val table = entity.getString("tableName")
                    old.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                    val indices = entity.optJSONArray("indices") ?: JSONArray()
                    for (j in 0 until indices.length())
                        old.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                }
                val setup = schema.getJSONArray("setupQueries")
                for (i in 0 until setup.length()) old.execSQL(setup.getString(i))
                old.execSQL("INSERT INTO device_state (id, armed, version, armedIntervalMs, disarmedIntervalMs, configVersion, deviceId) VALUES (1, 1, 12, 2000, 15000, 7, 'test-device')")
                if (fromVersion >= 3) {
                    old.execSQL("UPDATE device_state SET initialMapZoom=12.0, lastRemoteRevision=4")
                    old.execSQL("INSERT INTO deliveries VALUES ('batch', 'telemetry', '{}', 'pending', '')")
                    old.execSQL("INSERT INTO delivery_items VALUES ('event-test', 'batch')")
                    old.execSQL("INSERT INTO remote_results VALUES ('cmd', 'fingerprint', '{}', 12, 1, 0)")
                }
                if (fromVersion >= 4) old.execSQL("INSERT INTO battery_alarm_settings VALUES (1, 'VOLTAGE', 12100, 25, 1)")
                old.execSQL("INSERT INTO outbox VALUES ('event-test', 'position', 1000, '{}')")
                old.execSQL("INSERT INTO pin_credentials VALUES ('pin-test', 'user-test', 'Test', X'0102', X'0304')")
                old.execSQL("INSERT INTO pin_attempts VALUES (1, 5, 9000, 3)")
                old.version = fromVersion
            }
            val migrated = Room.databaseBuilder(context, CamperDatabase::class.java, name).build()
            try {
                val state = checkNotNull(migrated.camperDao().state())
                assertTrue(state.armed)
                assertEquals(12L, state.version)
                assertEquals(2000L, state.armedIntervalMs)
                assertEquals(15000L, state.disarmedIntervalMs)
                assertEquals(7L, state.configVersion)
                assertEquals("test-device", state.deviceId)
                assertEquals(if (fromVersion >= 3) 12.0 else 5.5, state.initialMapZoom, 0.0)
                if (fromVersion >= 4) {
                    assertEquals(12100, migrated.camperDao().batteryAlarm()!!.voltageMv)
                    assertTrue(migrated.camperDao().batteryAlarm()!!.latched)
                } else assertNull(migrated.camperDao().batteryAlarm())
                if (fromVersion >= 3) {
                    assertEquals(4L, state.lastRemoteRevision)
                    assertEquals("batch", migrated.camperDao().pendingDelivery("telemetry")!!.batchId)
                    assertEquals("fingerprint", migrated.camperDao().remoteResult("cmd")!!.fingerprint)
                }
                assertEquals(1, migrated.camperDao().queueCount())
                assertArrayEquals(byteArrayOf(3, 4), migrated.camperDao().credentials().single().encryptedVerifier)
                assertEquals(5, migrated.camperDao().attempts()!!.failures)
            } finally { migrated.close() }
        } finally { context.deleteDatabase(name) }
    }
}
