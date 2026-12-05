package cc.pastore.camperok

import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.pastore.camperok.core.*
import cc.pastore.camperok.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Suite di regressione dedicata a consistenza del repository Room. */
@RunWith(AndroidJUnit4::class)
class PanelRepositoryTest {
    /** Verifica il controllo dei permessi e dell’identità associata all’operazione e l’applicazione della modifica e i suoi effetti sullo stato successivo. */
    @Test fun panelRequiresCurrentPinSessionPersistsAndDoesNotChangeTrackingState() = runBlocking {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val prefix = "panel-test-${java.util.UUID.randomUUID()}"
        val context = object : ContextWrapper(base) {
            /** Reindirizza le preferenze Android verso lo spazio isolato della prova. */
            override fun getSharedPreferences(name: String, mode: Int) = base.getSharedPreferences("$prefix-$name", mode)
        }
        val db = Room.inMemoryDatabaseBuilder(context, CamperDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo = CamperRepository(context, db, scope)
            repo.initialize()
            withTimeout(5_000) { repo.state.filterNotNull().first() }
            repo.enroll("012345".toCharArray(), null) { true }
            val session = checkNotNull(repo.authorize(repo.openPin(Action.SETTINGS), "012345".toCharArray()).session)
            val before = db.camperDao().state()
            val settings = PanelSettings(enabled = true, idleSeconds = 30, autoStart = true)
            repo.savePanelSettings(session, settings)
            assertEquals(settings, PanelPreferences(context).settings.value)
            assertEquals(before, db.camperDao().state())
            assertEquals(0, db.camperDao().queueCount())
            repo.cancelAccess()
            try { repo.savePanelSettings(session, settings.copy(enabled = false)); fail("Cancelled PIN session accepted") }
            catch (_: IllegalStateException) { }
            assertEquals(settings, PanelPreferences(context).settings.value)
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            db.close()
            base.deleteSharedPreferences("$prefix-panel")
        }
    }
}
