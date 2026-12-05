package cc.pastore.camperok

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import cc.pastore.camperok.core.Action
import cc.pastore.camperok.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Suite di regressione dedicata a PIN e sincronizzazione delle revoche. */
@RunWith(AndroidJUnit4::class)
class AccessRepositoryTest {
    /** Ricava il valore da usare nel passaggio successivo del flusso per PIN e sincronizzazione delle revoche. */
    private fun grant(label: String) = AccessGrant(UUID.randomUUID().toString(), UUID.randomUUID().toString(), label)
    /** Verifica la conservazione dei dati e dello stato già registrati e la revoca delle autorizzazioni e dei riferimenti collegati. */
    @Test fun bindingPreservesPinAndStateThenRevocationCancelsSessionAndOfflineAccess() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, CamperDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo = CamperRepository(context, db, scope)
            repo.initialize()
            val initial = withTimeout(5000) { repo.state.filterNotNull().first() }
            repo.enroll("012345".toCharArray(), null) { true }
            val before = db.camperDao().credentials().single()
            val g = grant("Gestore cloud")
            repo.applyAccessPolicy(initial.deviceId, 1, listOf(g), "one")
            val session = repo.authorize(repo.openPin(Action.SETTINGS), "012345".toCharArray()).session!!
            repo.bindCurrentPin(repo.allowEnrollment(g.id, g.userId), session)
            assertEquals(initial, db.camperDao().state())
            val bound = db.camperDao().credentials().single()
            assertEquals(g.userId, bound.userId)
            assertArrayEquals(before.encryptedVerifier, bound.encryptedVerifier)
            assertEquals(1L to listOf(g.id), repo.installedAccess())
            val restored = CamperRepository(context, db, scope)
            restored.initialize()
            withTimeout(5000) { restored.state.filterNotNull().first() }
            val offlineSession = restored.authorize(restored.openPin(Action.SETTINGS), "012345".toCharArray()).session!!
            restored.applyAccessPolicy(initial.deviceId, 2, emptyList(), "empty")
            assertEquals(2L to emptyList<String>(), restored.installedAccess())
            assertNotNull(restored.authorize(restored.openPin(Action.SETTINGS), "012345".toCharArray()).message)
            try { restored.saveInitialMapZoom(offlineSession, 9.0); fail("Revoked session accepted") } catch (_: IllegalStateException) { }
            try { restored.enroll("456789".toCharArray(), null) { true }; fail("Legacy fallback accepted after revocation") } catch (_: IllegalStateException) { }
            try { restored.applyAccessPolicy(initial.deviceId, 1, listOf(g), "one"); fail("Old policy restored revoked PIN") } catch (_: IllegalArgumentException) { }
            assertEquals(initial, db.camperDao().state())
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin(); db.close() }
    }

    /** Verifica la revoca delle autorizzazioni e dei riferimenti collegati e il controllo dei permessi e dell’identità associata all’operazione. */
    @Test fun independentPinsRejectCollisionsAndRevokedPermitButAllowRecoveryWithNewGrant() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, CamperDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo = CamperRepository(context, db, scope)
            repo.initialize()
            val state = withTimeout(5000) { repo.state.filterNotNull().first() }
            val a = grant("A"); val b = grant("B")
            repo.applyAccessPolicy(state.deviceId, 1, listOf(a, b), "ab")
            repo.enrollCloud("012345".toCharArray(), repo.allowEnrollment(a.id, a.userId)) { true }
            val permit = repo.allowEnrollment(b.id, b.userId)
            try { repo.enrollCloud("012345".toCharArray(), permit) { true }; fail("Duplicate PIN accepted") } catch (_: IllegalStateException) { }
            repo.enrollCloud("654321".toCharArray(), permit) { true }
            assertEquals(2, repo.installedAccess().second.size)
            val session = repo.authorize(repo.openPin(Action.SETTINGS), "654321".toCharArray()).session!!
            assertEquals(b.userId, session.userId)
            repo.saveConfig(session, cc.pastore.camperok.core.TrackingConfig(2000,15000))
            val payload = JSONObject(repo.delivery("events")!!.payload).getJSONArray("events").getJSONObject(0).getJSONObject("payload")
            assertEquals(b.id, payload.getString("pin_credential_id"))
            assertEquals(1L, payload.getLong("access_revision"))
            repo.applyAccessPolicy(state.deviceId, 2, emptyList(), "none")
            try { repo.enrollCloud("123456".toCharArray(), permit) { true }; fail("Revoked permit accepted") } catch (_: IllegalStateException) { }
            val c = grant("Recovery")
            repo.applyAccessPolicy(state.deviceId, 3, listOf(c), "c")
            repo.enrollCloud("123456".toCharArray(), repo.allowEnrollment(c.id, c.userId)) { true }
            assertEquals(c.userId, repo.authorize(repo.openPin(Action.SETTINGS), "123456".toCharArray()).session!!.userId)
            try { repo.applyAccessPolicy(state.deviceId, 3, listOf(a), "a"); fail("Same-version policy changed") } catch (_: IllegalArgumentException) { }
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin(); db.close() }
    }
}
