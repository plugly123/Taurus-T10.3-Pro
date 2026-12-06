package uk.local.treadmill;

import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A Bluetooth Low Energy heart rate monitor, using the standard Heart Rate Service.
 * It only reads. It has nothing to do with the treadmill connection.
 * start() and stop() are called on the main thread.
 */
final class HeartRate {
    interface Listener {
        /** state is "off", "busy" or "on". May be called from any thread. */
        void status(String state, String text);
        void value(int bpm);
    }

    private static final UUID SERVICE = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb");
    private static final UUID MEASUREMENT = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb");
    private static final UUID NOTIFY_SETTING = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final long SEARCH_MS = 6000;

    private final Activity activity;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, BluetoothDevice> found = Collections.synchronizedMap(new LinkedHashMap<>());
    private BluetoothLeScanner scanner;
    private ScanCallback scan;
    private volatile BluetoothGatt gatt;

    HeartRate(Activity activity, Listener listener) {
        this.activity = activity;
        this.listener = listener;
    }

    /** Beats per minute from a Heart Rate Measurement value, or -1 if it is too short. */
    static int parse(byte[] v) {
        if (v == null || v.length < 2) return -1;
        if ((v[0] & 1) == 0) return v[1] & 0xFF;
        return v.length < 3 ? -1 : (v[1] & 0xFF) | ((v[2] & 0xFF) << 8);
    }

    /** Searches for monitors, then asks which one to use. Permissions must already be granted. */
    void start() {
        stop();
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            scanner = adapter == null || !adapter.isEnabled() ? null : adapter.getBluetoothLeScanner();
            if (scanner == null) {
                listener.status("off", "Turn Bluetooth on, then try again");
                return;
            }
            found.clear();
            scan = new ScanCallback() {
                @Override
                public void onScanResult(int type, ScanResult result) {
                    found.put(result.getDevice().getAddress(), result.getDevice());
                }
            };
            ScanFilter filter = new ScanFilter.Builder().setServiceUuid(new ParcelUuid(SERVICE)).build();
            ScanSettings settings = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
            scanner.startScan(Collections.singletonList(filter), settings, scan);
            listener.status("busy", "Searching for heart rate monitors…");
            main.postDelayed(this::choose, SEARCH_MS);
        } catch (RuntimeException e) {
            stop();
            listener.status("off", "Could not search: " + e.getMessage());
        }
    }

    private void stopSearch() {
        main.removeCallbacksAndMessages(null);
        if (scanner != null && scan != null) {
            try { scanner.stopScan(scan); } catch (RuntimeException ignored) { }
        }
        scan = null;
    }

    private void choose() {
        stopSearch();
        final List<BluetoothDevice> devices;
        synchronized (found) { devices = new ArrayList<>(found.values()); }
        if (devices.isEmpty()) {
            listener.status("off", "No heart rate monitor found. Wear it, close other apps using it, "
                    + "and on older phones turn Location on.");
            return;
        }
        String[] names = new String[devices.size()];
        for (int i = 0; i < names.length; i++) {
            String name = null;
            try { name = devices.get(i).getName(); } catch (SecurityException ignored) { }
            names[i] = (name == null ? "Heart rate monitor" : name) + "\n" + devices.get(i).getAddress();
        }
        new AlertDialog.Builder(activity)
                .setTitle("Choose your heart rate monitor")
                .setItems(names, (d, i) -> connect(devices.get(i)))
                .setOnCancelListener(d -> listener.status("off", "No monitor chosen"))
                .show();
    }

    private void connect(BluetoothDevice device) {
        try {
            listener.status("busy", "Connecting to the monitor…");
            gatt = device.connectGatt(activity, false, callback, BluetoothDevice.TRANSPORT_LE);
            if (gatt == null) listener.status("off", "Could not connect to the monitor");
        } catch (RuntimeException e) {
            listener.status("off", "Could not connect: " + e.getMessage());
        }
    }

    /** Ends a search or a connection. Says nothing to the listener. */
    void stop() {
        stopSearch();
        BluetoothGatt g = gatt;
        gatt = null;
        if (g != null) {
            try { g.disconnect(); g.close(); } catch (RuntimeException ignored) { }
        }
    }

    private void fail(BluetoothGatt g, String text) {
        main.post(() -> {
            if (g != gatt) return;
            stop();
            listener.status("off", text);
        });
    }

    private final BluetoothGattCallback callback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int state) {
            try {
                if (state == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    if (!g.discoverServices()) fail(g, "Could not read the monitor");
                } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    fail(g, "Heart rate monitor disconnected");
                }
            } catch (SecurityException e) {
                fail(g, "Bluetooth permission refused");
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            try {
                BluetoothGattService service = g.getService(SERVICE);
                BluetoothGattCharacteristic c = service == null ? null : service.getCharacteristic(MEASUREMENT);
                BluetoothGattDescriptor d = c == null ? null : c.getDescriptor(NOTIFY_SETTING);
                if (d == null || !g.setCharacteristicNotification(c, true)) {
                    fail(g, "That device does not report heart rate");
                    return;
                }
                d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                if (!g.writeDescriptor(d)) {
                    fail(g, "Could not start heart rate readings");
                    return;
                }
                if (g == gatt) listener.status("on", "Heart rate monitor connected");
            } catch (SecurityException e) {
                fail(g, "Bluetooth permission refused");
            }
        }

        // This form is still called on new Android versions, and is the only one on old ones.
        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            int bpm = parse(c.getValue());
            if (g == gatt && bpm >= 0) listener.value(bpm);
        }
    };
}
