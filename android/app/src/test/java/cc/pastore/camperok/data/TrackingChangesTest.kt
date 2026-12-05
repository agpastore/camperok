package cc.pastore.camperok.data

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** Suite di regressione dedicata a variazioni del profilo GPS. */
class TrackingChangesTest {
    /** Verifica che lo zoom non riapra il provider GPS, mentre i cambi di armamento o revisione cambiano il profilo osservato. */
    @Test fun zoomDoesNotResubscribeButArmingAndVersionChangesDo() = runBlocking {
        val initial = DeviceState(deviceId = "synthetic-device")
        val zoomed = initial.copy(initialMapZoom = 6.0)
        val armed = zoomed.copy(armed = true, version = 1)
        val zoomedAgain = armed.copy(initialMapZoom = 6.5)
        val newConfigVersion = zoomedAgain.copy(configVersion = 2)
        val newStateVersion = newConfigVersion.copy(version = 2)
        val faster = newStateVersion.copy(armedIntervalMs = 2_000, configVersion = 3)
        val disarmed = faster.copy(armed = false, version = 3)

        val observed = flowOf(initial, zoomed, armed, zoomedAgain, newConfigVersion,
            newStateVersion, faster, disarmed).trackingChanges().toList()

        assertEquals(listOf(initial, armed, newConfigVersion, newStateVersion, faster, disarmed), observed)
    }
}
