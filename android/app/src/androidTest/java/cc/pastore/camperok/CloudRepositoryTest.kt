package cc.pastore.camperok

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.pastore.camperok.core.RemoteCommand
import cc.pastore.camperok.data.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Suite di regressione dedicata a consistenza del repository Room. */
@RunWith(AndroidJUnit4::class)
class CloudRepositoryTest {
    /** Verifica che la coda accetti solo la ricevuta applicativa attesa e conservi i dati isolati da un rifiuto. */
    @Test fun deliveryNeedsCorrectApplicationReceiptAndQuarantinePreservesData() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, CamperDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo = CamperRepository(context, db, scope)
            repo.initialize()
            val dao = db.camperDao()
            dao.enqueue(OutboxEvent("p", "position", 1, "{}"))
            val batch = repo.delivery("telemetry")!!
            assertEquals(batch, repo.delivery("telemetry"))
            repo.receipt(batch.batchId, "event_recorded", "")
            repo.receipt("unrelated", "stored", "")
            assertEquals(1, dao.queueCount())
            repo.receipt(batch.batchId, "retryable_error", "storage_unavailable")
            assertEquals(batch, repo.delivery("telemetry"))
            repo.receipt(batch.batchId, "stored", "")
            assertEquals(0, dao.queueCount())
            repo.receipt(batch.batchId, "stored", "")
            dao.enqueue(OutboxEvent("q", "position", 2, "{}"))
            val rejected = repo.delivery("telemetry")!!
            repo.receipt(rejected.batchId, "rejected", "invalid_schema")
            assertNull(repo.delivery("telemetry"))
            assertEquals(1, dao.queueCount())
            assertEquals("quarantined", dao.delivery(rejected.batchId)!!.status)
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin(); db.close() }
    }

    /** Verifica la conservazione dei dati e dello stato già registrati e l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata. */
    @Test fun remoteReplaySurvivesRepositoryRestartAndDoesNotUndoLocalChanges() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, CamperDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo = CamperRepository(context, db, scope)
            repo.initialize()
            val dao = db.camperDao()
            val command = RemoteCommand("command", dao.state()!!.deviceId, "actor", 1, 0, 1_000, 61_000, true)
            repo.applyRemote(command, 2_000)
            assertTrue(dao.state()!!.armed)
            assertEquals(1L, dao.state()!!.version)
            assertEquals(1, dao.queueCount())
            assertTrue(repo.pendingRemoteResults().isEmpty()) // Wait for GPS profile application.
            repo.trackingAppliedVersion.value = 1
            assertEquals(1, repo.pendingRemoteResults().size)
            repo.receipt("command", "command_result_recorded", "")
            assertTrue(repo.pendingRemoteResults().isEmpty())
            dao.save(dao.state()!!.copy(armed = false, version = 2))
            val restarted = CamperRepository(context, db, scope)
            restarted.initialize()
            restarted.applyRemote(command, 99_000) // Duplicate after expiry: replay original result only.
            assertFalse(dao.state()!!.armed)
            assertEquals(2L, dao.state()!!.version)
            assertEquals(1, dao.queueCount())
            assertFalse(dao.remoteResult(command.id)!!.acknowledged)
            val conflict = command.copy(id = "conflict", revision = 2, expectedVersion = 1, issuedMs = 100_000, expiresMs = 160_000)
            restarted.applyRemote(conflict, 101_000)
            assertEquals("state_conflict", JSONObject(dao.remoteResult("conflict")!!.payload).getString("reason"))
            assertFalse(dao.state()!!.armed)
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin(); db.close() }
    }
}
