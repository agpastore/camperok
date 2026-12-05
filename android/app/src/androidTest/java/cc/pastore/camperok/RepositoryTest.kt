package cc.pastore.camperok

import android.content.Context
import android.location.Location
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import cc.pastore.camperok.core.Action
import cc.pastore.camperok.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Suite di regressione dedicata a consistenza del repository Room. */
@RunWith(AndroidJUnit4::class)
class RepositoryTest {
    /** Confronta il risultato osservato con quello atteso per i dati di questo scenario. */
    @Test fun chargerQueuesAlongsideSolarWithoutChangingArming() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, CamperDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo = CamperRepository(context,database,scope)
            repo.initialize()
            val dao = database.camperDao()
            val before = dao.state()
            val sample = cc.pastore.camperok.ble.LiveCharger(
                cc.pastore.camperok.core.ChargerReading(1234,43,3,0,listOf(
                    cc.pastore.camperok.core.ChargerOutput(14.2,12.3),
                    cc.pastore.camperok.core.ChargerOutput(null,null),
                    cc.pastore.camperok.core.ChargerOutput(null,null)),25.0,1.0),123000000000,1792317600000,-60)
            repo.recordCharger("bcbcbcbc-bcbc-4cbc-8cbc-bcbcbcbcbcbc",sample)
            repo.recordSolar("abcdefab-cdef-4abc-8def-abcdefabcdef",cc.pastore.camperok.ble.LiveSolar(
                cc.pastore.camperok.core.SolarReading(41858,42,3,0,13.42,8.5,1.23,120,null),123000000000,1792317600000,-65))
            assertEquals(before,dao.state())
            assertTrue(dao.unbatched(false).isEmpty())
            assertEquals(2,dao.unbatched(true).size)
            val queued = dao.unbatched(true).single { it.kind == "charger_reading" }
            val payload = org.json.JSONObject(queued.payload).getJSONObject("payload")
            assertTrue(payload.isNull("voltage_2")); assertTrue(payload.isNull("current_3"))
            assertEquals(12.3,payload.getDouble("current_1"),0.001)
            assertFalse(payload.has("advertisement_key")); assertFalse(payload.has("mac_address"))
            withTimeout(5_000) { repo.state.filterNotNull().first() }
            repo.enroll("012345".toCharArray(),null) { true }
            val session = checkNotNull(repo.authorize(repo.openPin(Action.SETTINGS),"012345".toCharArray()).session)
            repo.cancelAccess()
            try { repo.saveCharger(session,"AABBCCDDEE03","00112233445566778899aabbccddeeff"); fail("Expired session accepted") }
            catch (_: IllegalStateException) { }
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin(); database.close() }
    }

    /** Confronta il risultato osservato con quello atteso per i dati di questo scenario. */
    @Test fun solarQueuesInTelemetryWithoutChangingGpsOrArming() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, CamperDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo = CamperRepository(context,database,scope)
            repo.initialize()
            val dao = database.camperDao()
            val before = dao.state()
            val sample = cc.pastore.camperok.ble.LiveSolar(
                cc.pastore.camperok.core.SolarReading(41858,42,3,0,13.42,8.5,1.23,120,null),
                123000000000,1792317600000,-65)
            repo.recordSolar("abcdefab-cdef-4abc-8def-abcdefabcdef",sample)
            assertEquals(before,dao.state())
            assertTrue(dao.unbatched(false).isEmpty())
            val queued = dao.unbatched(true).single()
            assertEquals("solar_reading",queued.kind)
            val event = org.json.JSONObject(queued.payload)
            assertEquals(sample.observedAtMs,queued.observedAtMs)
            assertTrue(event.getJSONObject("payload").isNull("load_current"))
            assertFalse(event.getJSONObject("payload").has("advertisement_key"))
            assertEquals(8.5,event.getJSONObject("payload").getDouble("charge_current"),0.001)
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin(); database.close() }
    }

    /** Confronta il risultato osservato con quello atteso per i dati di questo scenario. */
    @Test fun fixCommitReportsSuccessOnlyForTheCurrentTrackingProfile() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, CamperDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo = CamperRepository(context, database, scope)
            repo.initialize()
            val dao = database.camperDao()
            val initial = checkNotNull(dao.state())
            val fix = Location("gps").apply {
                latitude = 45.0; longitude = 9.0; accuracy = 8f
                time = 1_000; elapsedRealtimeNanos = 1_000_000_000
            }
            assertTrue(repo.recordPosition(fix, initial))
            assertEquals(1, dao.queueCount())
            val armed = initial.copy(armed = true, version = initial.version + 1)
            dao.save(armed)
            assertFalse(repo.recordPosition(fix, initial))
            assertEquals(1, dao.queueCount())
            val reconfigured = armed.copy(configVersion = armed.configVersion + 1)
            dao.save(reconfigured)
            assertFalse(repo.recordPosition(fix, armed))
            assertEquals(1, dao.queueCount())
            assertTrue(repo.recordPosition(fix, reconfigured))
            assertEquals(2, dao.queueCount())
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin(); database.close() }
    }

    /** Verifica lo stato iniziale e i valori prodotti durante la preparazione. */
    @Test fun initialZoomPersistsWithoutChangingTrackingAndRequiresAnActiveSession() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "map-zoom-${java.util.UUID.randomUUID()}.db"
        val database = Room.databaseBuilder(context, CamperDatabase::class.java, name).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo = CamperRepository(context, database, scope)
            repo.initialize()
            withTimeout(5_000) { repo.state.filterNotNull().first() }
            repo.enroll("012345".toCharArray(), null) { true }
            val session = checkNotNull(repo.authorize(repo.openPin(Action.SETTINGS), "012345".toCharArray()).session)
            val before = checkNotNull(database.camperDao().state())
            repo.saveInitialMapZoom(session, 14.5)
            for (invalid in listOf(Double.NaN, Double.POSITIVE_INFINITY, 0.0, 20.5)) {
                try { repo.saveInitialMapZoom(session, invalid); fail("Invalid zoom accepted") }
                catch (_: IllegalArgumentException) { }
            }
            repo.cancelAccess()
            try { repo.saveInitialMapZoom(session, 8.0); fail("Cancelled session accepted") }
            catch (_: IllegalStateException) { }
            assertEquals(before.copy(initialMapZoom = 14.5), database.camperDao().state())
            assertEquals(0, database.camperDao().queueCount())
            scope.coroutineContext[Job]!!.cancelAndJoin()
            database.close()
            val reopened = Room.databaseBuilder(context, CamperDatabase::class.java, name).build()
            try { assertEquals(before.copy(initialMapZoom = 14.5), reopened.camperDao().state()) }
            finally { reopened.close() }
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin(); database.close(); context.deleteDatabase(name) }
    }

    /** Verifica il controllo dei permessi e dell’identità associata all’operazione e la distinzione fra zero, valore mancante e dato non disponibile. */
    @Test fun pinWithLeadingZeroArmsAndPersistsAuditTogether() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, CamperDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo = CamperRepository(context, database, scope)
            repo.initialize()
            withTimeout(5_000) { repo.state.filterNotNull().first() }
            repo.enroll("012345".toCharArray(), null) { true }
            val result = repo.authorize(repo.openPin(Action.ARM), "012345".toCharArray())
            assertNull(result.message)
            assertTrue(database.camperDao().state()!!.armed)
            assertEquals(1L, database.camperDao().state()!!.version)
            assertEquals(1, database.camperDao().queueCount())
            // Repository recreation reads the stored state and does not default to disarmed.
            val restored = CamperRepository(context, database, scope)
            restored.initialize()
            assertTrue(withTimeout(5_000) { restored.state.filterNotNull().first() }.armed)
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin(); database.close() }
    }

    /** Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse e il comportamento quando l’operazione viene interrotta o disabilitata. */
    @Test fun cancellingAndReopeningDoesNotClearFailedAttempts() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, CamperDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo = CamperRepository(context, database, scope)
            repo.initialize()
            withTimeout(5_000) { repo.state.filterNotNull().first() }
            repo.enroll("012345".toCharArray(), null) { true }
            repeat(5) {
                assertNotNull(repo.authorize(repo.openPin(Action.ARM), "654321".toCharArray()).message)
                repo.cancelAccess()
            }
            assertEquals(5, database.camperDao().attempts()!!.failures)
            assertNotNull(repo.authorize(repo.openPin(Action.ARM), "012345".toCharArray()).message)
            assertFalse(database.camperDao().state()!!.armed)
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin(); database.close() }
    }
}
