package cc.pastore.camperok.core

/** Rappresenta misure e contatori della batteria in unità condivise dai profili BMS. */
data class BmsReading(val voltage: Double, val current: Double, val chargePercent: Int,
    val remainingAh: Double, val capacityAh: Double, val cycles: Int, val temperatures: List<Double>,
    val cellCount: Int, val softwareVersion: Int?, val protectionBits: Int, val fetBits: Int?, val balanceBits: Long)

/** Seleziona decoder, configurazione e nome del profilo da mostrare nella dashboard. */
enum class BmsProtocol(val key: String, val label: String) {
    /** Seleziona lettura e decodifica per i BMS compatibili JBD. */
    JBD("jbd", "Olalitio / JBD"),
    /** Seleziona lettura e decodifica per il profilo LiTime. */
    LITIME("litime", "LiTime");

    /** Funzioni e valori condivisi dalle istanze di questo tipo. */
    companion object {
        /** Seleziona il valore a partire dalla chiave usata nella rappresentazione persistente. */
        fun fromKey(key: String) = entries.first { it.key == key }
    }
}

/** Valida e decodifica il frame di stato del BMS JBD, mantenendo il segno delle misure.
 * Only the documented read-basic-info command is supported. */
object JbdBms {
    /** Fornisce i byte del comando fisso di sola lettura dello stato di base del BMS JBD. */
    val readBasic: ByteArray get() = byteArrayOf(0xDD.toByte(),0xA5.toByte(),3,0,0xFF.toByte(),0xFD.toByte(),0x77)
    /** Convalida integrità, lunghezza e campi del frame informativo prima di convertire le misure. */
    fun decode(frame: ByteArray): BmsReading {
        /** Legge un byte del payload come valore numerico utile alla decodifica. */
        fun b(i: Int) = frame[i].toInt() and 255
        require(frame.size >= 7 && b(0)==0xDD && b(1)==3 && b(frame.lastIndex)==0x77) { "Frame BMS non valido" }
        require(frame.size == b(3)+7) { "Lunghezza BMS non valida" }
        require(((2 until frame.size-3).sumOf { b(it) } + (b(frame.size-3) shl 8) + b(frame.size-2)) and 65535 == 0) { "Checksum BMS non valido" }
        require(b(2)==0) { "Richiesta BMS rifiutata" }
        val p=frame.copyOfRange(4,frame.size-3)
        /** Compone il valore senza segno previsto dal campo nel frame JBD. */
        fun u(i:Int)=p[i].toInt() and 255
        /** Compone i byte del campo in una parola a 16 bit seguendo l’ordine del protocollo. */
        fun word(i:Int)=(u(i) shl 8)+u(i+1)
        require(p.size>=23 && u(22)<=16 && p.size>=23+2*u(22)) { "Risposta BMS incompleta" }
        val voltage=word(0)/100.0
        val signed=word(2).let { if(it>=32768) it-65536 else it }
        val temperatures=(0 until u(22)).map { (word(23+2*it)-2731)/10.0 }
        require(voltage>0 && voltage<=200 && u(19)<=100 && u(21) in 1..32 && word(6)>0 &&
            temperatures.all { it in -100.0..200.0 }) { "Misure BMS non plausibili" }
        return BmsReading(voltage,signed/100.0,u(19),word(4)/100.0,word(6)/100.0,word(8),temperatures,
            u(21),u(18),word(16),u(20),(word(12).toLong() or (word(14).toLong() shl 16)))
    }
}

/** Accumula frammenti di notifica BLE fino a riconoscere un frame JBD completo.
 * One request at a time. Fragments must form exactly one bounded, valid response. */
class JbdFrameBuffer {
    private var bytes=byteArrayOf()
    /** Accetta e ricompone una sequenza di frammenti fino a ottenere un frame JBD valido. */
    fun accept(part:ByteArray): BmsReading? {
        require(part.isNotEmpty() && bytes.size+part.size<=262) { "Risposta BMS troppo estesa" }
        bytes+=part
        require((bytes[0].toInt() and 255)==0xDD) { "Header BMS inatteso" }
        if(bytes.size<4)return null
        val expected=(bytes[3].toInt() and 255)+7
        require(bytes.size<=expected) { "Risposte BMS sovrapposte" }
        return if(bytes.size==expected) JbdBms.decode(bytes) else null
    }
}
