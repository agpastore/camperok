package cc.pastore.camperok.core

import org.junit.Assert.*
import org.junit.Test

/** Suite di regressione dedicata a letture BMS. */
class JbdBmsTest {
    /** Rappresenta i byte come caratteri esadecimali. */
    private fun hex(s:String)=s.chunked(2).map{it.toInt(16).toByte()}.toByteArray()
    // Published Heltec V4 basic-information response, independent of the decoder.
    private val reference=hex("DD03001B1700000002D003E8000020780000000000001048030F020B760B82FBFF77")
    /** Verifica il corretto rispetto dei limiti configurati. */
    @Test fun documentedReferenceAndAllFragmentBoundaries(){
        val expected=JbdBms.decode(reference)
        assertEquals(58.88,expected.voltage,0.001);assertEquals(72,expected.chargePercent)
        assertEquals(7.2,expected.remainingAh,0.001);assertEquals(listOf(20.3,21.5),expected.temperatures)
        for(cut in 1 until reference.size){val f=JbdFrameBuffer();assertNull(f.accept(reference.copyOfRange(0,cut)));assertEquals(expected,f.accept(reference.copyOfRange(cut,reference.size)))}
        val bytewise=JbdFrameBuffer();var result:BmsReading?=null
        reference.forEach {result=bytewise.accept(byteArrayOf(it))};assertEquals(expected,result)
    }
    /** Controlla l’esito osservato usando le aspettative definite dalla fixture per letture BMS. */
    private fun checksum(frame:ByteArray):ByteArray {
        val sum=(2 until frame.size-3).sumOf{frame[it].toInt() and 255}
        val crc=(-sum) and 65535;frame[frame.size-3]=(crc shr 8).toByte();frame[frame.size-2]=crc.toByte();return frame
    }
    /** Confronta il risultato osservato con quello atteso per i dati di questo scenario. */
    @Test fun signedCurrentAndUnknownExtensions(){
        val negative=reference.clone();negative[6]=0xFF.toByte();negative[7]=0x85.toByte()
        assertEquals(-1.23,JbdBms.decode(checksum(negative)).current,0.001)
        val extended=reference.copyOfRange(0,reference.size-3)+byteArrayOf(1,2,3)+reference.takeLast(3).toByteArray()
        extended[3]=(extended[3]+3).toByte()
        assertEquals(JbdBms.decode(reference),JbdBms.decode(checksum(extended)))
    }
    /** Verifica il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse. */
    @Test fun rejectsCorruptionTruncationErrorsAndImpossibleCounts(){
        for(frame in listOf(reference.dropLast(1).toByteArray(),reference+byteArrayOf(0),reference.clone().apply{this[4]=0},
            checksum(reference.clone().apply{this[2]=0x80.toByte()}),checksum(reference.clone().apply{this[26]=17}),
            checksum(reference.clone().apply{this[23]=101}),checksum(reference.clone().apply{this[25]=0}))) {
            assertThrows(IllegalArgumentException::class.java){JbdBms.decode(frame)}
        }
        assertThrows(IllegalArgumentException::class.java){JbdFrameBuffer().accept(ByteArray(263))}
    }
    /** Confronta il risultato osservato con quello atteso per i dati di questo scenario. */
    @Test fun onlyReadBasicCommandIsExposed(){
        assertArrayEquals(hex("DDA50300FFFD77"),JbdBms.readBasic)
        val changed=JbdBms.readBasic;changed[1]=0
        assertEquals(0xA5,JbdBms.readBasic[1].toInt() and 255)
    }
}
