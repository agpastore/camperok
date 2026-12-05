package cc.pastore.camperok.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

/** Suite di regressione dedicata a decodifica LiTime. */
class LiTimeBmsTest {
    /** Verifica la conservazione dei dati e dello stato già registrati. */
    @Test fun reassemblesStatusAndKeepsTheSignedCurrent() {
        val frame = statusFrame(-2480)
        val buffer = LiTimeFrameBuffer()
        assertNull(buffer.accept(frame.copyOfRange(0, 20)))
        val reading = checkNotNull(buffer.accept(frame.copyOfRange(20, frame.size)))
        assertEquals(13.431, reading.voltage, 0.001)
        assertEquals(-2.480, reading.current, 0.001)
        assertEquals(100, reading.chargePercent)
        assertEquals(336.0, reading.capacityAh, 0.001)
        assertEquals(4, reading.cellCount)
        assertNull(reading.softwareVersion)
        assertNull(reading.fetBits)
        assertEquals(1.700, LiTimeBms.decode(statusFrame(1700)).current, 0.001)
    }

    /** Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse. */
    @Test fun rejectsCorruptionAndOtherResponseTypes() {
        val damaged = statusFrame(0).apply { this[90] = 99 }
        assertThrows(IllegalArgumentException::class.java) { LiTimeBms.decode(damaged) }
        val otherResponse = statusFrame(0).apply { this[4] = 0x94.toByte(); updateChecksum(this) }
        assertThrows(IllegalArgumentException::class.java) { LiTimeBms.decode(otherResponse) }
    }

    /** Ricava il valore da usare nel passaggio successivo del flusso per decodifica LiTime. */
    private fun statusFrame(milliamps: Int): ByteArray {
        val frame = ByteArray(LiTimeBms.FRAME_SIZE)
        val data = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN)
        data.put(2, 0x65).put(3, 1).put(4, 0x93.toByte())
        data.putInt(12, 13431)
        listOf(3358, 3358, 3358, 3357).forEachIndexed { i, mv -> data.putShort(16 + i * 2, mv.toShort()) }
        data.putInt(48, milliamps).putShort(52, 18).putShort(54, 19)
        data.putShort(62, 33600.toShort()).putShort(64, 33600.toShort()).putShort(90, 100)
        updateChecksum(frame)
        return frame
    }

    /** Ricava il valore da usare nel passaggio successivo del flusso per decodifica LiTime. */
    private fun updateChecksum(frame: ByteArray) {
        frame[frame.lastIndex] = (0 until frame.lastIndex).sumOf { frame[it].toUByte().toInt() }.toByte()
    }
}
