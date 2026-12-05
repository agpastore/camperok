package cc.pastore.camperok.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** Verifica e decodifica il frame di lettura dello stato dei BMS LiTime supportati.
 * LiTime/Redodo status frame (0x93), documented by litime-bms-logger and aiobmsble. */
object LiTimeBms {
    /** Fornisce il comando fisso di lettura dello stato per il profilo BLE LiTime. */
    val readStatus: ByteArray get() = byteArrayOf(0, 0, 4, 1, 0x13, 0x55, 0xAA.toByte(), 0x17)
    /** Limite di validazione del componente, condiviso dai controlli che lo applicano. */
    const val FRAME_SIZE = 105
    /** Valore di configurazione condiviso dal componente. */
    // Keep protection flags documented for this frame. The next word is firmware dependent.
    private const val PROTECTION_MASK = 0x4FE4L

    /** Verifica il frame di stato LiTime e converte valori, errori e protezioni rappresentabili nella vista. */
    fun decode(frame: ByteArray): BmsReading {
        require(frame.size == FRAME_SIZE && frame[0] == 0.toByte() && frame[1] == 0.toByte() &&
            frame[2] == 0x65.toByte() && frame[4] == 0x93.toByte()) { "Frame LiTime non valido" }
        val checksum = (0 until frame.lastIndex).sumOf { frame[it].toUByte().toInt() } and 0xff
        require(checksum == frame.last().toUByte().toInt()) { "Checksum LiTime non valido" }

        val data = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN)
        /** Legge come intero senza segno il campo a 16 bit del payload. */
        fun u16(offset: Int) = data.getShort(offset).toUShort().toInt()
        /** Legge come intero senza segno il campo a 32 bit del payload. */
        fun u32(offset: Int) = data.getInt(offset).toUInt().toLong()
        val millivolts = u32(12)
        val cells = (0 until 16).map { u16(16 + 2 * it) }.filter { it != 0 }
        val current = data.getInt(48) / 1000.0
        val charge = u16(90)
        val capacity = u16(64)
        val cycles = u32(96)
        val temperatures = listOf(data.getShort(52).toDouble(), data.getShort(54).toDouble())
        require(cells.isNotEmpty() && cells.all { it in 1000..4500 } && abs(millivolts - cells.sum()) <= 50 &&
            current in -327.68..327.67 && charge <= 100 && capacity > 0 && cycles <= 65535 &&
            temperatures.all { it in -100.0..200.0 }) { "Misure LiTime non plausibili" }

        return BmsReading(millivolts / 1000.0, current, charge, u16(62) / 100.0, capacity / 100.0,
            cycles.toInt(), temperatures, cells.size, softwareVersion = null,
            protectionBits = (u32(76) and PROTECTION_MASK).toInt(), fetBits = null, balanceBits = u32(84))
    }
}

/** Riassembla i frammenti LiTime e scarta i prefissi che non possono avviare un frame. */
class LiTimeFrameBuffer {
    private var bytes = byteArrayOf()

    /** Accumula i byte ricevuti finché è disponibile un frame LiTime da passare al decoder. */
    fun accept(part: ByteArray): BmsReading? {
        require(part.isNotEmpty() && bytes.size + part.size <= LiTimeBms.FRAME_SIZE) { "Risposta LiTime troppo estesa" }
        bytes += part
        if (bytes.size < LiTimeBms.FRAME_SIZE) return null
        return LiTimeBms.decode(bytes)
    }
}
