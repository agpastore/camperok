package cc.pastore.camperok.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.*
import androidx.core.content.ContextCompat
import cc.pastore.camperok.core.*
import cc.pastore.camperok.data.CamperRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Abbina una lettura BMS valida ad ora di acquisizione, orologio monotono e protocollo. */
data class LiveBms(val reading:BmsReading,val receivedNs:Long,val observedAtMs:Long,val protocol:BmsProtocol = BmsProtocol.JBD)

/** Gestisce il ciclo di connessione GATT dei BMS, la ricezione dei frammenti e la pubblicazione delle misure.
 * Short GATT sessions; one fixed read request, then disconnect. No pairing or BMS settings. */
@SuppressLint("MissingPermission")
class BmsReader(private val context:Context,private val repository:CamperRepository,private val scope:CoroutineScope) {
    private var job:Job?=null
    /** Avvia il campionamento del profilo selezionato, con attese crescenti dopo i guasti temporanei. */
    fun start() {
        if(job?.isActive==true)return
        job=scope.launch {
            repository.bmsConfig.revision.collectLatest {
                repository.bmsReading.value=null
                val config=repository.bmsConfig.load()
                if(config==null){repository.bmsStatus.value=repository.bmsConfig.problem ?: "BMS non configurato";return@collectLatest}
                if(!config.enabled){repository.bmsStatus.value="Lettura BMS in pausa";return@collectLatest}
                var lastStoredNs=-1L
                var failures=0
                var peer:BluetoothDevice?=null
                while(isActive) {
                    val started=SystemClock.elapsedRealtime()
                    var pause=10_000L
                    try {
                        val allowed=Build.VERSION.SDK_INT<31 || ContextCompat.checkSelfPermission(context,Manifest.permission.BLUETOOTH_CONNECT)==PackageManager.PERMISSION_GRANTED
                        if(!allowed){repository.bmsReading.value=null;throw Unavailable("Autorizza dispositivi vicini")}
                        val adapter=context.getSystemService(BluetoothManager::class.java)?.adapter
                        if(adapter?.isEnabled!=true){repository.bmsReading.value=null;throw Unavailable("Bluetooth disattivato o assente")}
                        repository.bmsStatus.value="Collegamento BMS…"
                        val device=peer ?: (config.bluetoothName?.let { findByName(adapter,it) }
                            ?: adapter.getRemoteDevice(config.identifier)).also {peer=it}
                        val reading=read(device,config.protocol)
                        ensureActive()
                        val sample=LiveBms(reading,SystemClock.elapsedRealtimeNanos(),System.currentTimeMillis(),config.protocol)
                        repository.bmsReading.value=sample;repository.bmsStatus.value="BMS ricevuto";failures=0
                        repository.recordServiceBattery(ServiceBatteryReading(sample.receivedNs/1_000_000,reading.voltage,reading.chargePercent.toDouble()))
                        if(lastStoredNs<0 || sample.receivedNs-lastStoredNs>=30_000_000_000L) {
                            try {repository.recordBms(config.sourceId,sample);lastStoredNs=sample.receivedNs}
                            catch(e:CancellationException){throw e}
                            catch(_:Exception){repository.storageError.value="Salvataggio BMS in attesa"}
                        }
                    } catch(e:CancellationException){throw e}
                    catch(e:Exception){
                        peer=null
                        failures++
                        repository.bmsStatus.value=if(e is Unavailable) e.message!! else "BMS non disponibile o occupato · nuovo tentativo"
                        pause=when(failures){1->15_000L;2->30_000L;else->60_000L}
                    }
                    delay((pause-(SystemClock.elapsedRealtime()-started)).coerceAtLeast(2_000L))
                }
            }
        }
    }
    /** Interrompe l’acquisizione GATT e rimuove la misura corrente dalla vista del telefono. */
    fun stop(){job?.cancel();job=null;repository.bmsReading.value=null;repository.bmsStatus.value="Lettura BMS ferma"}

    /** Trasporta un motivo leggibile per la mancata lettura del BMS. */
    private class Unavailable(message:String):IllegalStateException(message)

    /** Cerca l’annuncio BLE con il nome esatto configurato entro il tempo previsto. */
    private suspend fun findByName(adapter:BluetoothAdapter,name:String):BluetoothDevice {
        if(Build.VERSION.SDK_INT>=31 && ContextCompat.checkSelfPermission(context,Manifest.permission.BLUETOOTH_SCAN)!=PackageManager.PERMISSION_GRANTED)
            throw Unavailable("Autorizza dispositivi vicini per trovare il BMS")
        val scanner=adapter.bluetoothLeScanner ?: throw Unavailable("Scansione Bluetooth non disponibile")
        val found=CompletableDeferred<BluetoothDevice>()
        val callback=object:ScanCallback(){
            /** Controlla se l’annuncio ricevuto corrisponde al dispositivo atteso. */
            override fun onScanResult(type:Int,result:ScanResult){
                if(result.scanRecord?.deviceName==name && result.isConnectable)found.complete(result.device)
            }
            /** Segnala l’errore della scansione BLE al flusso che attende un risultato. */
            override fun onScanFailed(errorCode:Int){found.completeExceptionally(Unavailable("Scansione Bluetooth non riuscita"))}
        }
        try {
            scanner.startScan(listOf(ScanFilter.Builder().setDeviceName(name).build()),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),callback)
            return withTimeoutOrNull(12_000){found.await()} ?: throw Unavailable("BMS $name non trovato")
        } finally {runCatching {scanner.stopScan(callback)}}
    }

    /** Apre una sessione GATT, attiva le notifiche e attende un frame valido del protocollo selezionato. */
    private suspend fun read(device:BluetoothDevice,protocol:BmsProtocol):BmsReading {
        val litime=protocol==BmsProtocol.LITIME
        val serviceId=uuid(if(litime) "ffe0" else "ff00")
        val rxId=uuid(if(litime) "ffe1" else "ff01")
        val txId=uuid(if(litime) "ffe2" else "ff02")
        val connected=CompletableDeferred<Unit>();val discovered=CompletableDeferred<Unit>()
        val subscribed=CompletableDeferred<Unit>();val response=CompletableDeferred<BmsReading>()
        val negotiatedMtu = AtomicInteger(23)
        val pendingMtu = AtomicReference<CompletableDeferred<Unit>?>(null)
        val acceptFrame:(ByteArray)->BmsReading? = if(litime) LiTimeFrameBuffer()::accept else JbdFrameBuffer()::accept
        val accepting=AtomicBoolean(false)
        val closed=AtomicBoolean(false)
        /** Termina il risultato in attesa quando la sessione GATT fallisce. */
        fun fail(message:String){
            val e=IllegalStateException(message)
            connected.completeExceptionally(e);discovered.completeExceptionally(e)
            subscribed.completeExceptionally(e);response.completeExceptionally(e)
            pendingMtu.getAndSet(null)?.completeExceptionally(e)
        }
        val callback=object:BluetoothGattCallback(){
            /** Aggiorna lo stato della connessione GATT e avanza alla discovery se il collegamento riesce. */
            override fun onConnectionStateChange(g:BluetoothGatt,status:Int,newState:Int){
                if(closed.get())return
                if(status!=BluetoothGatt.GATT_SUCCESS || newState==BluetoothProfile.STATE_DISCONNECTED)fail("BMS disconnesso")
                else if(newState==BluetoothProfile.STATE_CONNECTED)connected.complete(Unit)
            }
            /** Controlla l’esito della discovery e verifica le caratteristiche GATT necessarie. */
            override fun onServicesDiscovered(g:BluetoothGatt,status:Int){if(!closed.get()){if(status==BluetoothGatt.GATT_SUCCESS)discovered.complete(Unit) else fail("Servizi BMS non disponibili")}}
            /** Trasmette al flusso di lettura l’esito della scrittura del descrittore GATT. */
            override fun onDescriptorWrite(g:BluetoothGatt,d:BluetoothGattDescriptor,status:Int){if(!closed.get()){if(status==BluetoothGatt.GATT_SUCCESS)subscribed.complete(Unit) else fail("Notifiche BMS non disponibili")}}
            /** Registra l’esito del comando di lettura inviato alla caratteristica GATT. */
            override fun onCharacteristicWrite(g:BluetoothGatt,c:BluetoothGattCharacteristic,status:Int){if(!closed.get() && status!=BluetoothGatt.GATT_SUCCESS)fail("Richiesta BMS non trasmessa")}
            /** Aggiorna o conferma la dimensione di trasferimento BLE dopo la negoziazione. */
            override fun onMtuChanged(g:BluetoothGatt,value:Int,status:Int){
                if (status == BluetoothGatt.GATT_SUCCESS) negotiatedMtu.set(value)
                pendingMtu.getAndSet(null)?.complete(Unit)
            }
            /** Filtra le notifiche della caratteristica prevista e accumula i frammenti finché è disponibile una risposta completa. */
            fun accept(c:BluetoothGattCharacteristic,value:ByteArray){
                if(closed.get() || !accepting.get() || response.isCompleted || c.uuid!=rxId)return
                try{acceptFrame(value)?.let {response.complete(it)}}catch(_:Exception){fail("Risposta BMS non valida")}
            }
            /** Inoltra i dati della caratteristica BLE al riassemblatore del profilo. */
            override fun onCharacteristicChanged(g:BluetoothGatt,c:BluetoothGattCharacteristic,value:ByteArray){accept(c,value)}
            /** Inoltra i dati della caratteristica BLE al riassemblatore del profilo. */
            @Deprecated("Android <33 callback") override fun onCharacteristicChanged(g:BluetoothGatt,c:BluetoothGattCharacteristic){accept(c,c.value ?: byteArrayOf())}
        }
        val gatt=device.connectGatt(context,false,callback,BluetoothDevice.TRANSPORT_LE,BluetoothDevice.PHY_LE_1M_MASK,Handler(Looper.getMainLooper()))
            ?: throw IllegalStateException("Collegamento BMS non disponibile")
        try {
            return withTimeout(if(litime) 30_000 else 25_000) {
                withTimeout(10_000){connected.await()}
                check(gatt.discoverServices())
                withTimeout(5_000){discovered.await()}
                val service=checkNotNull(gatt.getService(serviceId))
                val rx=checkNotNull(service.getCharacteristic(rxId));val tx=checkNotNull(service.getCharacteristic(txId))
                check(rx.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY!=0)
                val writeType=when {
                    tx.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE!=0 -> BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    litime && tx.properties and BluetoothGattCharacteristic.PROPERTY_WRITE!=0 -> BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    else -> error("Caratteristica BMS non supportata")
                }
                // Some stacks negotiate MTU at connection time. Reuse that value and
                // only wait for a callback belonging to a new request when necessary.
                if (litime && negotiatedMtu.get() < LiTimeBms.FRAME_SIZE + 3) {
                    val ready = CompletableDeferred<Unit>()
                    pendingMtu.set(ready)
                    try {
                        if (gatt.requestMtu(128)) withTimeout(5_000) { ready.await() }
                    } finally {
                        pendingMtu.compareAndSet(ready, null)
                    }
                }
                val cccd=checkNotNull(rx.getDescriptor(CCCD));check(gatt.setCharacteristicNotification(rx,true))
                val accepted=if(Build.VERSION.SDK_INT>=33)gatt.writeDescriptor(cccd,BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)==BluetoothStatusCodes.SUCCESS
                    else {cccd.value=BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;gatt.writeDescriptor(cccd)}
                check(accepted);withTimeout(5_000){subscribed.await()};delay(1000)
                accepting.set(true)
                val request=if(litime) LiTimeBms.readStatus else JbdBms.readBasic
                val queued=if(Build.VERSION.SDK_INT>=33)gatt.writeCharacteristic(tx,request,writeType)==BluetoothStatusCodes.SUCCESS
                    else {tx.writeType=writeType;tx.value=request;gatt.writeCharacteristic(tx)}
                check(queued);withTimeout(8_000){response.await()}
            }
        } catch(_:TimeoutCancellationException){throw IllegalStateException("BMS senza risposta")}
        finally {closed.set(true);runCatching{gatt.disconnect()};gatt.close()}
    }
    /** Funzioni e valori condivisi dalle istanze di questo tipo. */
    private companion object {
        /** Espande l’identificativo BLE breve nel corrispondente UUID standard. */
        fun uuid(shortId:String)=UUID.fromString("0000$shortId-0000-1000-8000-00805f9b34fb")
        val CCCD=UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
