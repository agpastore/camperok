package cc.pastore.camperok.core

import org.junit.Assert.*
import org.junit.Test

/** Suite di regressione dedicata a allarme batteria servizi. */
class BatteryAlarmTest {
    private val voltage = BatteryAlarmConfig(BatteryAlarmMode.VOLTAGE, 12_000, 20)
    /** Costruisce il dato di prova usato per riprodurre le condizioni iniziali per allarme batteria servizi. */
    private fun reading(value: Double?) = ServiceBatteryReading(1_000, voltageV = value)

    /** Verifica i limiti di misura e le transizioni ai valori di soglia e la compatibilità con versioni, schemi o dati precedenti. */
    @Test fun voltageEpisodeStartsAtThresholdAndNeedsRecoveryMargin() {
        assertEquals(BatteryAlarmChange.STARTED, BatteryAlarm.evaluate(voltage, false, reading(12.0), 2_000))
        assertEquals(BatteryAlarmChange.UNCHANGED, BatteryAlarm.evaluate(voltage, true, reading(11.9), 2_000))
        assertEquals(BatteryAlarmChange.UNCHANGED, BatteryAlarm.evaluate(voltage, true, reading(12.2), 2_000))
        assertEquals(BatteryAlarmChange.CLEARED, BatteryAlarm.evaluate(voltage, true, reading(12.3), 2_000))
    }

    /** Verifica la gestione di scadenze, durata e freschezza dei dati e la distinzione fra zero, valore mancante e dato non disponibile. */
    @Test fun zeroChargeIsRealButMissingInvalidAndStaleReadingsAreNotLow() {
        val charge = voltage.copy(mode = BatteryAlarmMode.CHARGE)
        assertEquals(BatteryAlarmChange.STARTED, BatteryAlarm.evaluate(charge, false, ServiceBatteryReading(1_000, chargePercent = 0.0), 2_000))
        for (value in listOf(null, Double.NaN, Double.POSITIVE_INFINITY, 0.0, -1.0, 101.0)) {
            assertEquals(BatteryAlarmChange.UNCHANGED, BatteryAlarm.evaluate(voltage, false, reading(value), 2_000))
            assertEquals(BatteryAlarmChange.UNCHANGED, BatteryAlarm.evaluate(voltage, true, reading(value), 2_000))
        }
        assertEquals(BatteryAlarmChange.UNCHANGED, BatteryAlarm.evaluate(voltage, false, reading(11.0), 122_000))
        assertEquals(BatteryAlarmChange.UNCHANGED, BatteryAlarm.evaluate(voltage, false, reading(11.0), 999))
    }

    /** Verifica i limiti di misura e le transizioni ai valori di soglia e la compatibilità con versioni, schemi o dati precedenti. */
    @Test fun chargeUsesItsOwnThresholdAndFivePointRecovery() {
        val config = voltage.copy(mode = BatteryAlarmMode.CHARGE)
        assertEquals(BatteryAlarmChange.STARTED, BatteryAlarm.evaluate(config, false, ServiceBatteryReading(1_000, 14.0, 20.0), 2_000))
        assertEquals(BatteryAlarmChange.UNCHANGED, BatteryAlarm.evaluate(config, true, ServiceBatteryReading(1_000, 14.0, 24.9), 2_000))
        assertEquals(BatteryAlarmChange.CLEARED, BatteryAlarm.evaluate(config, true, ServiceBatteryReading(1_000, 14.0, 25.0), 2_000))
        assertEquals(BatteryAlarmChange.UNCHANGED, BatteryAlarm.evaluate(config, false, reading(10.0), 2_000))
    }

    /** Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse e il comportamento quando l’operazione viene interrotta o disabilitata. */
    @Test fun disabledDefaultAndInvalidSettingsCannotCreateAnAlarm() {
        assertEquals(BatteryAlarmChange.UNCHANGED, BatteryAlarm.evaluate(BatteryAlarmConfig(), false, reading(10.0), 2_000))
        for (value in listOf(-1, 0, 999, 60_001)) {
            try { BatteryAlarmConfig(voltageMv = value); fail("Invalid voltage threshold") }
            catch (_: IllegalArgumentException) { }
        }
        for (value in listOf(-1, 0, 96, 101)) {
            try { BatteryAlarmConfig(chargePercent = value); fail("Invalid charge threshold") }
            catch (_: IllegalArgumentException) { }
        }
    }
}
