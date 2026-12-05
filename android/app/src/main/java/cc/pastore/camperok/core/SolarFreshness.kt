package cc.pastore.camperok.core

/** Controlla età e coerenza di una misura BLE usando il tempo monotono del telefono.
 * Both timestamps use Android elapsedRealtimeNanos, sampled at receipt and at rendering. */
fun isSolarSampleFresh(receivedNs: Long, nowNs: Long): Boolean =
    receivedNs >= 0 && nowNs >= receivedNs && nowNs - receivedNs <= 30_000_000_000L
