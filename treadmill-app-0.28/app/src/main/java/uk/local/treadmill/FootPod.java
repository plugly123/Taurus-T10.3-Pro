package uk.local.treadmill;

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
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.SystemClock;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Makes the tablet appear to a watch as a Bluetooth LE foot pod (Running Speed and Cadence service),
 * sending the belt speed and the distance covered. Cadence is not known and is sent as 0.
 * It has nothing to do with the treadmill connection. All methods are called on the main thread,
 * except speed(), which may be called from any thread.
 */
final class FootPod {
    interface Listener {
        /** state is "off", "busy" or "on". May be called from any thread. */
        void status(String state, String text);
    }

    private static UUID id(int n) {
        return UUID.fromString(String.format(java.util.Locale.US, "0000%04x-0000-1000-8000-00805f9b34fb", n));
    }
    private static final UUID SERVICE = id(0x1814);
    private static final UUID MEASUREMENT = id(0x2A53);
    private static final UUID FEATURE = id(0x2A54);
    private static final UUID CONTROL = id(0x2A55);
    private static final UUID CLIENT_SETTING = id(0x2902);
    private static final double MPS_PER_MPH = 0.44704;
    private static final long SEND_MS = 1000;
    /** A speed older than this is not trusted, and 0 is sent instead. */
    private static final long FRESH_MS = 3000;

    private final Context context;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Set<BluetoothDevice> measuring = new HashSet<>();
    private final Set<BluetoothDevice> controlling = new HashSet<>();
    private BluetoothGattServer server;
    private BluetoothLeAdvertiser advertiser;
    private AdvertiseCallback advertising;
    private BluetoothGattCharacteristic measurement, control;
    private volatile double mph;
    private volatile long mphAt;
    private double metres;
    private long sentAt;

    FootPod(Context context, Listener listener) {
        this.context = context;
        this.listener = listener;
    }

    /** Running Speed and Cadence measurement: flags, speed (1/256 m/s), cadence, total distance (0.1 m). */
    static byte[] measurement(double metresPerSecond, double totalMetres) {
        int speed = (int) Math.min(0xFFFF, Math.max(0, Math.round(metresPerSecond * 256)));
        long distance = Math.max(0, (long) (totalMetres * 10)) & 0xFFFFFFFFL;
        int flags = 0x02 | (metresPerSecond >= 2.2 ? 0x04 : 0);   // distance present; running above about 5 mph
        return new byte[] { (byte) flags, (byte) speed, (byte) (speed >> 8), 0,
                (byte) distance, (byte) (distance >> 8), (byte) (distance >> 16), (byte) (distance >> 24) };
    }

    /** The belt speed now, in mph. 0 when stopped or unknown. */
    void speed(double value) {
        mph = value > 0 && value <= 15 ? value : 0;
        mphAt = SystemClock.elapsedRealtime();
    }

    /** Permissions must already be granted. */
    void start() {
        stop();
        try {
            BluetoothManager manager = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
            if (adapter == null || !adapter.isEnabled()) {
                listener.status("off", "Turn Bluetooth on, then try again");
                return;
            }
            advertiser = adapter.getBluetoothLeAdvertiser();
            if (advertiser == null) {
                listener.status("off", "This device cannot act as a Bluetooth foot pod (no LE advertising)");
                return;
            }
            server = manager.openGattServer(context, callback);
            if (server == null) {
                listener.status("off", "Could not start the foot pod");
                return;
            }
            listener.status("busy", "Starting the foot pod…");
            metres = 0;
            sentAt = SystemClock.elapsedRealtime();
            if (!server.addService(service())) fail("Could not set up the foot pod");
        } catch (RuntimeException e) {
            fail("Could not start the foot pod: " + e.getMessage());
        }
    }

    private BluetoothGattService service() {
        BluetoothGattService s = new BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY);
        measurement = new BluetoothGattCharacteristic(MEASUREMENT,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0);
        measurement.addDescriptor(setting());
        s.addCharacteristic(measurement);
        s.addCharacteristic(new BluetoothGattCharacteristic(FEATURE,
                BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ));
        // Required by the service when total distance is sent.
        control = new BluetoothGattCharacteristic(CONTROL,
                BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_INDICATE,
                BluetoothGattCharacteristic.PERMISSION_WRITE);
        control.addDescriptor(setting());
        s.addCharacteristic(control);
        return s;
    }

    private static BluetoothGattDescriptor setting() {
        return new BluetoothGattDescriptor(CLIENT_SETTING,
                BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE);
    }

    private void advertise() {
        if (server == null || advertiser == null) return;
        advertising = new AdvertiseCallback() {
            @Override
            public void onStartSuccess(AdvertiseSettings settings) {
                if (this == advertising) listener.status("busy", "Foot pod ready. On the watch, add a new foot pod sensor.");
            }

            @Override
            public void onStartFailure(int code) {
                main.post(() -> {
                    if (this == advertising) fail("Could not advertise the foot pod (error " + code + ")");
                });
            }
        };
        try {
            advertiser.startAdvertising(
                    new AdvertiseSettings.Builder().setConnectable(true).setTimeout(0)
                            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED).build(),
                    new AdvertiseData.Builder().addServiceUuid(new ParcelUuid(SERVICE)).build(),
                    // The tablet's name goes in the scan response, so a long name cannot crowd out the service.
                    new AdvertiseData.Builder().setIncludeDeviceName(true).build(),
                    advertising);
        } catch (RuntimeException e) {
            fail("Could not advertise: " + e.getMessage());
        }
        main.postDelayed(send, SEND_MS);
    }

    private final Runnable send = new Runnable() {
        @Override
        public void run() {
            if (server == null) return;
            long now = SystemClock.elapsedRealtime();
            double mps = now - mphAt <= FRESH_MS ? mph * MPS_PER_MPH : 0;
            metres += mps * Math.min(now - sentAt, 2000) / 1000.0;
            sentAt = now;
            measurement.setValue(measurement(mps, metres));
            for (BluetoothDevice device : measuring) {
                try { server.notifyCharacteristicChanged(device, measurement, false); }
                catch (RuntimeException ignored) { }
            }
            main.postDelayed(this, SEND_MS);
        }
    };

    /** Ends advertising and any connection to a watch. Says nothing to the listener. */
    void stop() {
        main.removeCallbacksAndMessages(null);
        if (advertiser != null && advertising != null) {
            try { advertiser.stopAdvertising(advertising); } catch (RuntimeException ignored) { }
        }
        advertising = null;
        BluetoothGattServer s = server;
        server = null;
        if (s != null) {
            try { s.close(); } catch (RuntimeException ignored) { }
        }
        measuring.clear();
        controlling.clear();
    }

    private void fail(String text) {
        stop();
        listener.status("off", text);
    }

    /** Callbacks arrive on Bluetooth threads; everything is handled on the main thread. */
    private final BluetoothGattServerCallback callback = new BluetoothGattServerCallback() {
        @Override
        public void onServiceAdded(int status, BluetoothGattService s) {
            main.post(() -> {
                if (status == BluetoothGatt.GATT_SUCCESS) advertise();
                else fail("Could not set up the foot pod");
            });
        }

        // This also reports other LE connections, such as the heart rate monitor, so only
        // devices that asked for readings are counted.
        @Override
        public void onConnectionStateChange(BluetoothDevice device, int status, int state) {
            if (state != BluetoothProfile.STATE_DISCONNECTED) return;
            main.post(() -> {
                controlling.remove(device);
                if (measuring.remove(device) && measuring.isEmpty() && server != null)
                    listener.status("busy", "Watch disconnected. The foot pod is still on.");
            });
        }

        @Override
        public void onCharacteristicReadRequest(BluetoothDevice device, int request, int offset,
                BluetoothGattCharacteristic c) {
            // Features: total distance, walking or running status
            byte[] value = FEATURE.equals(c.getUuid()) ? new byte[] { 0x06, 0 } : null;
            main.post(() -> respond(device, request, offset, value));
        }

        @Override
        public void onDescriptorReadRequest(BluetoothDevice device, int request, int offset,
                BluetoothGattDescriptor d) {
            main.post(() -> {
                boolean isControl = CONTROL.equals(d.getCharacteristic().getUuid());
                boolean on = (isControl ? controlling : measuring).contains(device);
                respond(device, request, offset, new byte[] { (byte) (on ? (isControl ? 2 : 1) : 0), 0 });
            });
        }

        @Override
        public void onDescriptorWriteRequest(BluetoothDevice device, int request, BluetoothGattDescriptor d,
                boolean prepared, boolean needsResponse, int offset, byte[] value) {
            main.post(() -> {
                boolean isControl = CONTROL.equals(d.getCharacteristic().getUuid());
                boolean on = value != null && value.length > 0 && value[0] != 0;
                Set<BluetoothDevice> set = isControl ? controlling : measuring;
                boolean changed = on ? set.add(device) : set.remove(device);
                if (needsResponse) respond(device, request, 0, new byte[0]);
                if (!isControl && changed && server != null)
                    listener.status(measuring.isEmpty() ? "busy" : "on",
                            measuring.isEmpty() ? "Watch stopped listening" : "Sending speed and distance to the watch");
            });
        }

        @Override
        public void onCharacteristicWriteRequest(BluetoothDevice device, int request, BluetoothGattCharacteristic c,
                boolean prepared, boolean needsResponse, int offset, byte[] value) {
            main.post(() -> {
                if (server == null) return;
                if (!CONTROL.equals(c.getUuid()) || value == null || value.length == 0) {
                    if (needsResponse) respond(device, request, 0, null);
                    return;
                }
                if (needsResponse) respond(device, request, 0, new byte[0]);
                boolean set = value[0] == 1 && value.length == 5;   // set the total distance
                if (set) {
                    long v = 0;
                    for (int i = 4; i >= 1; i--) v = (v << 8) | (value[i] & 0xFF);
                    metres = v / 10.0;
                }
                control.setValue(Arrays.copyOf(new byte[] { 0x10, value[0], (byte) (set ? 1 : 2) }, 3));
                try { server.notifyCharacteristicChanged(device, control, true); }
                catch (RuntimeException ignored) { }
            });
        }

        private void respond(BluetoothDevice device, int request, int offset, byte[] value) {
            if (server == null) return;
            boolean ok = value != null && offset <= value.length;
            try {
                server.sendResponse(device, request, ok ? BluetoothGatt.GATT_SUCCESS : BluetoothGatt.GATT_FAILURE,
                        offset, ok ? Arrays.copyOfRange(value, offset, value.length) : null);
            } catch (RuntimeException ignored) { }
        }
    };
}
