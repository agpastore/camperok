package cc.pastore.camperok

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import cc.pastore.camperok.ble.SolarConfigStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Suite di regressione dedicata a preferenze di configurazione. */
@RunWith(AndroidJUnit4::class)
class SolarConfigStoreTest {
    /** Verifica il controllo dei permessi e dell’identità associata all’operazione. */
    @Test fun chargerAndSolarKeepIndependentEncryptedCredentials() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dir = File(context.cacheDir,"dual-victron-${UUID.randomUUID()}").apply { mkdirs() }
        val isolated = object : ContextWrapper(context) { /* Restituisce il dato richiesto dal componente chiamante per misure IP22. */ override fun getFilesDir() = dir }
        try {
            val solar = SolarConfigStore(isolated)
            solar.save("AABBCCDDEE01","00112233445566778899aabbccddeeff")
            val before = solar.load()!!
            val charger = SolarConfigStore(isolated,"charger","Blue Smart IP22")
            charger.save("AABBCCDDEE02","112233445566778899aabbccddeeff00")
            assertNotEquals(before.sourceId,charger.load()!!.sourceId)
            assertEquals(before.sourceId,solar.load()!!.sourceId)
            assertArrayEquals(before.key,solar.load()!!.key)
            assertTrue(File(dir,"charger-config.enc").exists())
            File(dir,"charger-import.json").writeText("""{"mac_address":"AABBCCDDEE02","advertisement_key":"112233445566778899aabbccddeeff00"}""")
            assertEquals(charger.load()!!.sourceId,SolarConfigStore(isolated,"charger","Blue Smart IP22").load()!!.sourceId)
            assertFalse(File(dir,"charger-import.json").exists())
            assertEquals(before.sourceId,SolarConfigStore(isolated).load()!!.sourceId)
        } finally { dir.deleteRecursively() }
    }

    /** Verifica la conservazione dei dati e dello stato già registrati. */
    @Test fun configIsEncryptedAndSourceSurvivesKeyRotationAndReimport() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dir = File(context.cacheDir,"solar-test-${UUID.randomUUID()}").apply { mkdirs() }
        val isolated = object : ContextWrapper(context) { /* Restituisce il dato richiesto dal componente chiamante per preferenze di configurazione. */ override fun getFilesDir() = dir }
        try {
            val store = SolarConfigStore(isolated)
            val key = "00112233445566778899aabbccddeeff"
            store.save("aabbccddeeff",key)
            val first = store.load()!!
            assertEquals("AA:BB:CC:DD:EE:FF",first.address)
            assertFalse(File(dir,"solar-config.enc").readText().contains(key))
            store.save("AA:BB:CC:DD:EE:FF","11112233445566778899aabbccddeeff")
            assertEquals(first.sourceId,store.load()!!.sourceId)
            File(dir,"solar-import.json").writeText("""{"mac_address":"AABBCCDDEEFF","advertisement_key":"$key"}""")
            assertEquals(first.sourceId,SolarConfigStore(isolated).load()!!.sourceId)
            assertFalse(File(dir,"solar-import.json").exists())
            assertThrows(IllegalArgumentException::class.java) { store.save("bad",key) }
            assertEquals(first.sourceId,store.load()!!.sourceId)
            store.save("AABBCCDDEE00",key)
            assertNotEquals(first.sourceId,store.load()!!.sourceId)
        } finally { dir.deleteRecursively() }
    }
}
