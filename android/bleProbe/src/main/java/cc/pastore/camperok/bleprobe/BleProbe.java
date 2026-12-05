package cc.pastore.camperok.bleprobe;

import android.Manifest;
import android.app.Instrumentation;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.pm.PackageManager;
import android.os.Bundle;
import org.json.*;
import java.io.File;
import java.io.ByteArrayOutputStream;
import java.util.UUID;
import android.os.Build;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Debug-only diagnosis. Scan/discover do not write. Status modes enable BLE notifications
 * and send only fixed telemetry requests. No BMS configuration/control commands,
 * bonding, network permission or access to CamperOk storage. */
/** Strumento di diagnosi Android per scansione, discovery e lettura dello stato dei profili BLE supportati. */
@SuppressWarnings("MissingPermission")
public class BleProbe extends Instrumentation {
    private Bundle arguments;
    /** Conserva i parametri dell’instrumentation e avvia la sessione diagnostica. */
    @Override public void onCreate(Bundle args) { super.onCreate(args); arguments=args; start(); }
    /** Rappresenta i byte come caratteri esadecimali. */
    private static String hex(byte[] data) {
        if(data==null)return "";
        StringBuilder s=new StringBuilder();for(byte b:data)s.append(String.format("%02X",b&255));return s.toString();
    }
    /** Verifica parametri e permessi, cerca il dispositivo indicato e salva un report nella memoria privata dello strumento. */
    @Override public void onStart() {
        JSONObject report=new JSONObject(); Bundle result=new Bundle();
        try {
            String name=arguments.getString("name","");String mode=arguments.getString("mode","scan");
            if(name.length()<4 || name.length()>64 || !(mode.equals("scan")||mode.equals("discover")||mode.equals("jbd_status")||mode.equals("litime_status")))
                throw new IllegalArgumentException("Explicit exact device name and diagnostic mode required");
            for(String permission:new String[]{Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT})
                if(getTargetContext().checkSelfPermission(permission)!=PackageManager.PERMISSION_GRANTED)
                    throw new IllegalStateException("Bluetooth permission missing");
            BluetoothAdapter adapter=getTargetContext().getSystemService(BluetoothManager.class).getAdapter();
            if(adapter==null || !adapter.isEnabled())throw new IllegalStateException("Bluetooth unavailable");
            report.put("started_at_ms",System.currentTimeMillis());report.put("mode",mode);
            AtomicReference<ScanResult> found=new AtomicReference<>(); AtomicReference<Integer> failure=new AtomicReference<>();
            CountDownLatch scanDone=new CountDownLatch(1);
            ScanCallback scan=new ScanCallback(){
                /** Conclude la ricerca quando il nome nell’annuncio coincide con il dispositivo scelto. */
                @Override public void onScanResult(int type,ScanResult item){
                    if(item.getScanRecord()!=null && name.equals(item.getScanRecord().getDeviceName())) {
                        found.compareAndSet(null,item);scanDone.countDown();
                    }
                }
                /** Conserva l’errore dello scanner e sblocca il thread che attende un risultato. */
                @Override public void onScanFailed(int error){failure.set(error);scanDone.countDown();}
            };
            BluetoothLeScanner scanner=adapter.getBluetoothLeScanner();
            try {
                scanner.startScan(Collections.singletonList(new ScanFilter.Builder().setDeviceName(name).build()),
                    new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),scan);
                scanDone.await(20,TimeUnit.SECONDS);
            } finally {scanner.stopScan(scan);}
            if(failure.get()!=null)throw new IllegalStateException("Scan failed: "+failure.get());
            ScanResult item=found.get();report.put("found",item!=null);
            if(item!=null){
                ScanRecord record=item.getScanRecord();
                report.put("name",record.getDeviceName());report.put("address",item.getDevice().getAddress());
                report.put("rssi",item.getRssi());report.put("connectable",item.isConnectable());
                report.put("advertisement_hex",hex(record.getBytes()));
                JSONArray uuids=new JSONArray();if(record.getServiceUuids()!=null)for(var uuid:record.getServiceUuids())uuids.put(uuid.toString());
                report.put("advertised_services",uuids);
                if(!mode.equals("scan"))discover(item.getDevice(),report,mode);
            }
            report.put("finished_at_ms",System.currentTimeMillis());
            Files.write(new File(getTargetContext().getFilesDir(),"report.json").toPath(),report.toString(2).getBytes(StandardCharsets.UTF_8));
            result.putString("stream","BLE identification complete; private report saved. Found="+report.optBoolean("found")+"\n");finish(0,result);
        } catch(Exception e){
            result.putString("stream","BLE identification failed: "+e.getClass().getSimpleName()+": "+e.getMessage()+"\n");finish(1,result);
        }
    }
    /** Espande l’identificativo BLE breve nel corrispondente UUID standard. */
    private static UUID uuid(String shortId) {
        return UUID.fromString("0000"+shortId+"-0000-1000-8000-00805f9b34fb");
    }
    /** Enumera servizi e caratteristiche GATT e, nelle modalità di lettura, acquisisce la risposta al comando di stato previsto dal profilo. */
    private void discover(BluetoothDevice device,JSONObject report,String mode) throws Exception {
        boolean litime=mode.equals("litime_status");
        UUID notifyUuid=uuid(litime?"ffe1":"ff01");
        CountDownLatch done=new CountDownLatch(1);AtomicReference<String> error=new AtomicReference<>();AtomicReference<JSONArray> services=new AtomicReference<>();
        CountDownLatch subscribed=new CountDownLatch(1),received=new CountDownLatch(1);
        CountDownLatch mtuChanged=new CountDownLatch(1);
        AtomicReference<Integer> mtu=new AtomicReference<>(23);
        AtomicReference<Integer> subscribeStatus=new AtomicReference<>(),writeStatus=new AtomicReference<>();
        ByteArrayOutputStream payload=new ByteArrayOutputStream();
        BluetoothGattCallback callback=new BluetoothGattCallback(){
            /** Registra l’esito di scrittura del comando di lettura GATT. */
            @Override public void onCharacteristicWrite(BluetoothGatt g,BluetoothGattCharacteristic c,int status){writeStatus.set(status);}
            /** Registra la MTU negoziata e sblocca l’attesa del risultato di Android. */
            @Override public void onMtuChanged(BluetoothGatt g,int value,int status){
                if(status==BluetoothGatt.GATT_SUCCESS)mtu.set(value);
                mtuChanged.countDown();
            }
            /** Registra se l’attivazione delle notifiche è riuscita e conclude l’attesa. */
            @Override public void onDescriptorWrite(BluetoothGatt g,BluetoothGattDescriptor d,int status){subscribeStatus.set(status);subscribed.countDown();}
            /** Ricompone la risposta di stato dai frammenti della caratteristica prevista, nel limite di dimensione del report. */
            private synchronized void accept(BluetoothGattCharacteristic c,byte[] bytes){
                if(!c.getUuid().equals(notifyUuid) || bytes==null || received.getCount()==0)return;
                if(payload.size()+bytes.length>512){error.set("response too large");received.countDown();return;}
                payload.write(bytes,0,bytes.length);
                byte[] frame=payload.toByteArray();
                if(litime && frame.length>=3 && frame[0]==0 && frame[1]==0 && frame.length>=4+(frame[2]&255))received.countDown();
                if(!litime && frame.length>=4 && (frame[0]&255)==0xDD && frame.length>=7+(frame[3]&255))received.countDown();
            }
            /** Passa al riassemblatore i byte ricevuti dalla caratteristica di notifica, secondo la versione dell’API Android. */
            @Override public void onCharacteristicChanged(BluetoothGatt g,BluetoothGattCharacteristic c,byte[] bytes){accept(c,bytes);}
            /** Passa al riassemblatore i byte ricevuti dalla caratteristica di notifica, secondo la versione dell’API Android. */
            @Override public void onCharacteristicChanged(BluetoothGatt g,BluetoothGattCharacteristic c){accept(c,c.getValue());}
            /** Avvia la discovery quando il GATT si collega e rende osservabili errori o disconnessioni. */
            @Override public void onConnectionStateChange(BluetoothGatt g,int status,int state){
                if(status!=BluetoothGatt.GATT_SUCCESS){error.set("connection status "+status);done.countDown();}
                else if(state==BluetoothProfile.STATE_CONNECTED){if(!g.discoverServices()){error.set("discovery not started");done.countDown();}}
                else if(state==BluetoothProfile.STATE_DISCONNECTED){if(services.get()==null)error.set("disconnected");done.countDown();}
            }
            /** Raccoglie UUID, proprietà e descrittori e segnala che l’inventario GATT è pronto. */
            @Override public void onServicesDiscovered(BluetoothGatt g,int status){
                try {
                    if(status!=BluetoothGatt.GATT_SUCCESS)throw new IllegalStateException("discovery status "+status);
                    JSONArray list=new JSONArray();
                    for(BluetoothGattService s:g.getServices()){
                        JSONObject service=new JSONObject();service.put("uuid",s.getUuid().toString());JSONArray chars=new JSONArray();
                        for(BluetoothGattCharacteristic c:s.getCharacteristics()){
                            JSONObject characteristic=new JSONObject();characteristic.put("uuid",c.getUuid().toString());
                            characteristic.put("properties",c.getProperties());JSONArray descriptors=new JSONArray();
                            for(BluetoothGattDescriptor d:c.getDescriptors())descriptors.put(d.getUuid().toString());
                            characteristic.put("descriptors",descriptors);chars.put(characteristic);
                        }
                        service.put("characteristics",chars);list.put(service);
                    }
                    services.set(list);
                }catch(Exception e){error.set(e.getMessage());}finally{done.countDown();}
            }
        };
        BluetoothGatt gatt=device.connectGatt(getTargetContext(),false,callback,BluetoothDevice.TRANSPORT_LE);
        try {
            boolean finished=done.await(18,TimeUnit.SECONDS);
            report.put("gatt_status",!finished?"timeout":error.get()!=null?error.get():"discovered");
            if(services.get()!=null)report.put("services",services.get());
            if(!mode.equals("discover") && finished && error.get()==null && services.get()!=null){
                BluetoothGattService service=gatt.getService(uuid(litime?"ffe0":"ff00"));
                if(service==null)throw new IllegalStateException("Expected service absent");
                BluetoothGattCharacteristic rx=service.getCharacteristic(notifyUuid);
                BluetoothGattCharacteristic tx=service.getCharacteristic(uuid(litime?"ffe2":"ff02"));
                if(rx==null||tx==null||(rx.getProperties()&BluetoothGattCharacteristic.PROPERTY_NOTIFY)==0)throw new IllegalStateException("Unexpected characteristic properties");
                int writeType;
                if((tx.getProperties()&BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)!=0)writeType=BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
                else if(litime && (tx.getProperties()&BluetoothGattCharacteristic.PROPERTY_WRITE)!=0)writeType=BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
                else throw new IllegalStateException("No compatible write characteristic");
                if(litime && gatt.requestMtu(128))mtuChanged.await(5,TimeUnit.SECONDS);
                if(litime)report.put("mtu",mtu.get());
                BluetoothGattDescriptor cccd=rx.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"));
                if(cccd==null||!gatt.setCharacteristicNotification(rx,true))throw new IllegalStateException("Notifications unavailable");
                boolean accepted;
                if(Build.VERSION.SDK_INT>=33)accepted=gatt.writeDescriptor(cccd,BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)==BluetoothStatusCodes.SUCCESS;
                else {cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);accepted=gatt.writeDescriptor(cccd);}
                if(!accepted||!subscribed.await(5,TimeUnit.SECONDS)||subscribeStatus.get()!=BluetoothGatt.GATT_SUCCESS)
                    throw new IllegalStateException("Notification subscription failed");
                // Allow the BLE bridge to settle after enabling notifications.
                Thread.sleep(1000);
                byte[] request=litime?new byte[]{0,0,4,1,0x13,0x55,(byte)0xAA,0x17}
                    :new byte[]{(byte)0xDD,(byte)0xA5,0x03,0x00,(byte)0xFF,(byte)0xFD,0x77};
                if(Build.VERSION.SDK_INT>=33)accepted=gatt.writeCharacteristic(tx,request,writeType)==BluetoothStatusCodes.SUCCESS;
                else {tx.setWriteType(writeType);tx.setValue(request);accepted=gatt.writeCharacteristic(tx);}
                if(!accepted)throw new IllegalStateException("Read request not queued");
                boolean complete=received.await(10,TimeUnit.SECONDS);
                report.put("gatt_write_status",writeStatus.get()==null?JSONObject.NULL:writeStatus.get());
                report.put("read_request_hex",hex(request));report.put("response_hex",hex(payload.toByteArray()));
                report.put("read_status",!complete?"timeout":error.get()!=null?error.get():"received_unvalidated");
            }
        } finally {if(gatt!=null){gatt.disconnect();gatt.close();}}
    }
}
