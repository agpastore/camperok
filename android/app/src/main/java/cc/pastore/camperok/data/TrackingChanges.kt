package cc.pastore.camperok.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged

/** Emette soltanto i cambiamenti di stato che richiedono di aggiornare l’acquisizione GPS. */
// Appearance changes must not reset the GPS subscription or its sampling timer.
// Versions remain relevant even if the requested interval itself is unchanged:
// the repository checks them before accepting each delivered position.
internal fun Flow<DeviceState>.trackingChanges(): Flow<DeviceState> = distinctUntilChanged { before, after ->
    before.deviceId == after.deviceId && before.armed == after.armed &&
        before.version == after.version && before.configVersion == after.configVersion &&
        before.armedIntervalMs == after.armedIntervalMs && before.disarmedIntervalMs == after.disarmedIntervalMs
}
