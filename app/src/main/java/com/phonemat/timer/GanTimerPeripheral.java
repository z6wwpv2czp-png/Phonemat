package com.phonemat.timer;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelUuid;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Makes the phone look like a GAN Smart Timer over Bluetooth Low Energy, so csTimer
 * ("Bluetooth timer" input) can connect to it.
 *
 * Protocol (as read by csTimer's gantimer.js):
 *   service        0000fff0-...  (advertised)
 *   state char     0000fff5-...  notify: FE 08 01 [state] [min] [sec] [ms lo] [ms hi] [crc lo] [crc hi]
 *   time char      0000fff2-...  read:   4 times x (min, sec, ms lo, ms hi)
 *   crc            CRC-16/CCITT-FALSE over bytes 2..7, little endian
 *   states         1 GET_SET, 2 HANDS_OFF, 3 RUNNING, 4 STOPPED, 5 RESET, 6 HANDS_ON, 7 FINISHED
 */
@SuppressLint("MissingPermission") // permissions are checked by MainActivity before start()
public class GanTimerPeripheral {

    public interface Listener { void onStatus(String status); }

    static final UUID SERVICE   = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb");
    static final UUID STATE_CHR = UUID.fromString("0000fff5-0000-1000-8000-00805f9b34fb");
    static final UUID TIME_CHR  = UUID.fromString("0000fff2-0000-1000-8000-00805f9b34fb");
    static final UUID CCCD      = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    static final int STATE_STOPPED = 4;
    static final long NOTIFY_GAP_MS = 30;

    private final Context ctx;
    private final Listener listener;
    private final Handler bt;            // all Bluetooth calls run on this thread, in order
    private BluetoothManager manager;
    private BluetoothGattServer server;
    private BluetoothLeAdvertiser advertiser;
    private BluetoothGattCharacteristic stateChr, timeChr;
    private boolean advertising = false, running = false, triedWithoutName = false;

    private final Set<BluetoothDevice> connected = new HashSet<>();
    private final Set<BluetoothDevice> subscribers = new HashSet<>();
    private byte[] lastPacket = packet(5, 0);
    private final int[] recent = new int[4]; // display time + 3 previous
    private long nextNotifyAt = 0;

    public GanTimerPeripheral(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
        HandlerThread t = new HandlerThread("gan-ble");
        t.start();
        bt = new Handler(t.getLooper());
    }

    // ---------------------------------------------------------------- public API

    public void start() { bt.post(this::doStart); }

    public void stop() { bt.post(this::doStop); }

    /** Queue a timer event. Notifications are spaced out so none get dropped. */
    public void send(int state, int ms) {
        final byte[] pkt = packet(state, ms);
        long now = SystemClock.uptimeMillis();
        long at;
        synchronized (this) {
            at = Math.max(now, nextNotifyAt);
            nextNotifyAt = at + NOTIFY_GAP_MS;
        }
        bt.postAtTime(() -> {
            lastPacket = pkt;
            if (state == STATE_STOPPED) {
                recent[3] = recent[2]; recent[2] = recent[1]; recent[1] = recent[0]; recent[0] = ms;
            }
            notifyAll(pkt);
        }, at);
    }

    // ---------------------------------------------------------------- packets

    static byte[] packet(int state, int ms) {
        ms = Math.max(0, Math.min(ms, 59 * 60000 + 59999));
        int min = ms / 60000, sec = (ms % 60000) / 1000, milli = ms % 1000;
        byte[] p = new byte[10];
        p[0] = (byte) 0xFE;
        p[1] = 0x08;
        p[2] = 0x01;
        p[3] = (byte) state;
        p[4] = (byte) min;
        p[5] = (byte) sec;
        p[6] = (byte) (milli & 0xFF);
        p[7] = (byte) ((milli >> 8) & 0xFF);
        int crc = crc16ccitt(p, 2, 8);
        p[8] = (byte) (crc & 0xFF);
        p[9] = (byte) ((crc >> 8) & 0xFF);
        return p;
    }

    static int crc16ccitt(byte[] data, int from, int to) {
        int crc = 0xFFFF;
        for (int i = from; i < to; i++) {
            crc ^= (data[i] & 0xFF) << 8;
            for (int j = 0; j < 8; j++) {
                crc = (crc & 0x8000) != 0 ? (crc << 1) ^ 0x1021 : crc << 1;
                crc &= 0xFFFF;
            }
        }
        return crc;
    }

    private byte[] timesValue() {
        byte[] v = new byte[16];
        for (int i = 0; i < 4; i++) {
            int ms = recent[i];
            v[i * 4]     = (byte) (ms / 60000);
            v[i * 4 + 1] = (byte) ((ms % 60000) / 1000);
            v[i * 4 + 2] = (byte) ((ms % 1000) & 0xFF);
            v[i * 4 + 3] = (byte) (((ms % 1000) >> 8) & 0xFF);
        }
        return v;
    }

    // ---------------------------------------------------------------- start / stop

    private void doStart() {
        if (running) { reportState(); return; }
        manager = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null) { status("error:This phone doesn't have Bluetooth."); return; }
        if (!adapter.isEnabled()) { status("error:Turn on Bluetooth first, then try again."); return; }
        advertiser = adapter.getBluetoothLeAdvertiser();
        if (advertiser == null) {
            status("error:This phone can't act as a Bluetooth timer (no BLE advertising support).");
            return;
        }
        server = manager.openGattServer(ctx, gattCallback);
        if (server == null) { status("error:Couldn't open the Bluetooth server. Try turning Bluetooth off and on."); return; }

        BluetoothGattService svc = new BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY);
        stateChr = new BluetoothGattCharacteristic(STATE_CHR,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY | BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ);
        stateChr.addDescriptor(new BluetoothGattDescriptor(CCCD,
                BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE));
        timeChr = new BluetoothGattCharacteristic(TIME_CHR,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ);
        svc.addCharacteristic(stateChr);
        svc.addCharacteristic(timeChr);
        running = true;
        triedWithoutName = false;
        server.addService(svc); // advertising starts in onServiceAdded
    }

    private void doStop() {
        stopAdvertising();
        if (server != null) {
            for (BluetoothDevice d : new ArrayList<>(connected)) {
                try { server.cancelConnection(d); } catch (Exception ignored) {}
            }
            try { server.close(); } catch (Exception ignored) {}
        }
        server = null;
        connected.clear();
        subscribers.clear();
        running = false;
        status("off");
    }

    private void startAdvertising() {
        if (!running || advertising || advertiser == null) return;
        AdvertiseSettings settings = new AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(true)
                .setTimeout(0)
                .build();
        // csTimer finds "phone timers" by the advertised fff0 service.
        AdvertiseData data = new AdvertiseData.Builder()
                .addServiceUuid(new ParcelUuid(SERVICE))
                .setIncludeDeviceName(false)
                .setIncludeTxPowerLevel(false)
                .build();
        // The phone's name goes in the scan response, so it shows up in csTimer's list.
        AdvertiseData scanResponse = new AdvertiseData.Builder()
                .setIncludeDeviceName(!triedWithoutName)
                .build();
        try {
            advertiser.startAdvertising(settings, data, scanResponse, advertiseCallback);
        } catch (Exception e) {
            status("error:Couldn't start Bluetooth advertising: " + e.getMessage());
        }
    }

    private void stopAdvertising() {
        if (advertiser != null && advertising) {
            try { advertiser.stopAdvertising(advertiseCallback); } catch (Exception ignored) {}
        }
        advertising = false;
    }

    private final AdvertiseCallback advertiseCallback = new AdvertiseCallback() {
        @Override public void onStartSuccess(AdvertiseSettings settingsInEffect) {
            bt.post(() -> { advertising = true; reportState(); });
        }
        @Override public void onStartFailure(int errorCode) {
            bt.post(() -> {
                advertising = false;
                if (errorCode == ADVERTISE_FAILED_ALREADY_STARTED) { advertising = true; reportState(); return; }
                if (errorCode == ADVERTISE_FAILED_DATA_TOO_LARGE && !triedWithoutName) {
                    triedWithoutName = true;      // long phone name: advertise without it
                    startAdvertising();
                    return;
                }
                status("error:Bluetooth advertising failed (code " + errorCode + ").");
            });
        }
    };

    // ---------------------------------------------------------------- GATT server

    private final BluetoothGattServerCallback gattCallback = new BluetoothGattServerCallback() {
        @Override public void onServiceAdded(int status, BluetoothGattService service) {
            bt.post(() -> {
                if (status == BluetoothGatt.GATT_SUCCESS) startAdvertising();
                else status("error:Couldn't set up the timer service (code " + status + ").");
            });
        }

        @Override public void onConnectionStateChange(BluetoothDevice device, int status, int newState) {
            bt.post(() -> {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    connected.add(device);
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    connected.remove(device);
                    subscribers.remove(device);
                    // many phones stop advertising once connected; make sure we're findable again
                    if (running && connected.isEmpty()) { stopAdvertising(); startAdvertising(); }
                }
                reportState();
            });
        }

        @Override public void onCharacteristicReadRequest(BluetoothDevice device, int requestId, int offset,
                                                          BluetoothGattCharacteristic characteristic) {
            byte[] value = TIME_CHR.equals(characteristic.getUuid()) ? timesValue() : lastPacket;
            respond(device, requestId, offset, value);
        }

        @Override public void onDescriptorReadRequest(BluetoothDevice device, int requestId, int offset,
                                                      BluetoothGattDescriptor descriptor) {
            byte[] value = subscribers.contains(device)
                    ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    : BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE;
            respond(device, requestId, offset, value);
        }

        @Override public void onDescriptorWriteRequest(BluetoothDevice device, int requestId,
                                                       BluetoothGattDescriptor descriptor, boolean preparedWrite,
                                                       boolean responseNeeded, int offset, byte[] value) {
            if (CCCD.equals(descriptor.getUuid())) {
                boolean on = value != null && value.length > 0 && (value[0] & 0x01) != 0;
                bt.post(() -> {
                    if (on) subscribers.add(device); else subscribers.remove(device);
                    reportState();
                });
            }
            if (responseNeeded && server != null) {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value);
            }
        }
    };

    private void respond(BluetoothDevice device, int requestId, int offset, byte[] value) {
        if (server == null) return;
        if (offset > value.length) {
            server.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null);
            return;
        }
        server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset,
                Arrays.copyOfRange(value, offset, value.length));
    }

    @SuppressWarnings("deprecation")
    private void notifyAll(byte[] pkt) {
        if (server == null || stateChr == null) return;
        List<BluetoothDevice> targets = new ArrayList<>(subscribers);
        for (BluetoothDevice d : targets) {
            try {
                if (Build.VERSION.SDK_INT >= 33) {
                    server.notifyCharacteristicChanged(d, stateChr, false, pkt);
                } else {
                    stateChr.setValue(pkt);
                    server.notifyCharacteristicChanged(d, stateChr, false);
                }
            } catch (Exception ignored) {}
        }
    }

    // ---------------------------------------------------------------- status to the screen

    private void reportState() {
        if (!running) { status("off"); return; }
        // only count it as connected once csTimer has subscribed to timer events
        if (!subscribers.isEmpty()) {
            String name = "csTimer";
            BluetoothDevice d = subscribers.iterator().next();
            try { if (d.getName() != null) name = d.getName(); } catch (Exception ignored) {}
            status("connected:" + name);
        } else if (advertising) {
            status("advertising");
        } else {
            status("starting");
        }
    }

    private void status(String s) { if (listener != null) listener.onStatus(s); }
}
