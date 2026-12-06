package uk.local.treadmill;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.net.Uri;
import android.os.Bundle;
import android.util.Base64;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebView;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Shows the bundled test page and gives it a Bluetooth serial connection. */
public class MainActivity extends Activity {
    private static final UUID SPP = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    private WebView web;
    private volatile BluetoothSocket socket;
    private static final int SAVE_LOG = 2;
    private static final int PICK_ROUTE = 4;
    private ValueCallback<Uri[]> routeChosen;
    private static final int HEART_PERMISSION = 3;
    private HeartRate heart;
    private static final int FOOT_PERMISSION = 5;
    private FootPod footPod;
    private String logToSave;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        heart = new HeartRate(this, new HeartRate.Listener() {
            @Override
            public void status(String state, String text) {
                page("hrStatus(" + JSONObject.quote(state) + ", " + JSONObject.quote(text) + ")");
            }

            @Override
            public void value(int bpm) {
                page("hrValue(" + bpm + ")");
            }
        });
        footPod = new FootPod(this, (footState, text) ->
                page("footStatus(" + JSONObject.quote(footState) + ", " + JSONObject.quote(text) + ")"));
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.addJavascriptInterface(new Bridge(), "Android");
        // Lets the page's "Load a GPX file" button open the Android file picker.
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> chosen, FileChooserParams params) {
                if (routeChosen != null) routeChosen.onReceiveValue(null);
                routeChosen = chosen;
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("*/*");
                try {
                    startActivityForResult(intent, PICK_ROUTE);
                } catch (RuntimeException e) {
                    routeChosen = null;
                    return false;
                }
                return true;
            }
        });
        web.loadUrl("file:///android_asset/index.html");
        setContentView(web);
    }

    /** The phone's Back button returns to the first screen before it leaves the app. */
    @Override
    public void onBackPressed() {
        web.evaluateJavascript("goBack()", handled -> {
            if (!"true".equals(handled)) MainActivity.super.onBackPressed();
        });
    }

    @Override
    protected void onPause() {
        web.evaluateJavascript("cancelStart('app left the screen')", null);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        closeSocket();
        heart.stop();
        footPod.stop();
        web.destroy();
        super.onDestroy();
    }

    private void page(String call) {
        runOnUiThread(() -> web.evaluateJavascript(call, null));
    }

    /** Asks for what a monitor search needs, and starts it once granted. */
    private void findHeartMonitor() {
        String[] needed = Build.VERSION.SDK_INT >= 31
                ? new String[] { Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT }
                : new String[] { Manifest.permission.ACCESS_FINE_LOCATION };
        for (String permission : needed) {
            if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(needed, HEART_PERMISSION);
                return;
            }
        }
        heart.start();
    }

    /** Asks for what acting as a foot pod needs, and starts it once granted. */
    private void startFootPod() {
        if (Build.VERSION.SDK_INT >= 31) {
            String[] needed = { Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT };
            for (String permission : needed) {
                if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(needed, FOOT_PERMISSION);
                    return;
                }
            }
        }
        footPod.start();
    }

    private void js(String call) {
        runOnUiThread(() -> web.evaluateJavascript("bridge." + call, null));
    }

    private synchronized void closeSocket() {
        BluetoothSocket s = socket;
        socket = null;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
    }

    private boolean hasPermission() {
        return Build.VERSION.SDK_INT < 31
                || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    private void chooseDevice() {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            js("picked(null, 'Turn Bluetooth on, then press Connect again')");
            return;
        }
        final List<BluetoothDevice> devices = new ArrayList<>(adapter.getBondedDevices());
        if (devices.isEmpty()) {
            js("picked(null, 'No paired devices found')");
            return;
        }
        String[] names = new String[devices.size()];
        for (int i = 0; i < names.length; i++) {
            names[i] = devices.get(i).getName() + "\n" + devices.get(i).getAddress();
        }
        new AlertDialog.Builder(this)
                .setTitle("Choose your treadmill")
                .setItems(names, (d, i) -> js("picked(" + JSONObject.quote(devices.get(i).getAddress()) + ")"))
                .setOnCancelListener(d -> js("picked(null, 'No device chosen')"))
                .show();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        if (code == HEART_PERMISSION) {
            boolean granted = results.length > 0;
            for (int result : results) granted &= result == PackageManager.PERMISSION_GRANTED;
            if (granted) heart.start();
            else page("hrStatus('off', 'Permission refused. Allow it for this app in Android settings.')");
            return;
        }
        if (code == FOOT_PERMISSION) {
            boolean granted = results.length > 0;
            for (int result : results) granted &= result == PackageManager.PERMISSION_GRANTED;
            if (granted) footPod.start();
            else page("footStatus('off', 'Permission refused. Allow it for this app in Android settings.')");
            return;
        }
        if (hasPermission()) chooseDevice();
        else js("picked(null, 'Allow Nearby devices for this app in Android settings')");
    }

    /** Called after the person has chosen where to save the log. */
    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        if (code == PICK_ROUTE) {
            ValueCallback<Uri[]> waiting = routeChosen;
            routeChosen = null;
            if (waiting != null) {
                waiting.onReceiveValue(result == RESULT_OK && data != null && data.getData() != null
                        ? new Uri[] { data.getData() } : null);
            }
            return;
        }
        if (code != SAVE_LOG) return;
        String text = logToSave;
        logToSave = null;
        if (result != RESULT_OK || data == null || data.getData() == null || text == null) {
            js("saved('Log not saved')");
            return;
        }
        Uri uri = data.getData();
        try (OutputStream out = getContentResolver().openOutputStream(uri)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            js("saved(" + JSONObject.quote("Could not save: " + e.getMessage()) + ")");
            return;
        }
        js("saved('Log saved')");
    }

    private void connectAndRead(String address, int id) {
        BluetoothSocket s = null;
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            BluetoothDevice device = adapter.getRemoteDevice(address);
            // Same kind of socket the original app uses; try the secure kind if that fails.
            try {
                s = device.createInsecureRfcommSocketToServiceRecord(SPP);
                socket = s;
                s.connect();
            } catch (IOException first) {
                closeSocket();
                s = device.createRfcommSocketToServiceRecord(SPP);
                socket = s;
                s.connect();
            }
            InputStream in = s.getInputStream();
            js("opened(" + id + ", null)");
            byte[] buffer = new byte[1024];
            int n;
            while ((n = in.read(buffer)) >= 0) {
                js("data(" + id + ", '" + Base64.encodeToString(buffer, 0, n, Base64.NO_WRAP) + "')");
            }
            js("closed(" + id + ")");
        } catch (IOException | SecurityException | IllegalArgumentException e) {
            String message = JSONObject.quote(String.valueOf(e.getMessage()));
            js("opened(" + id + ", " + message + ")");
            js("closed(" + id + ")");
        } finally {
            if (s != null) {
                try { s.close(); } catch (IOException ignored) { }
            }
        }
    }

    private class Bridge {
        @JavascriptInterface
        public void pick() {
            runOnUiThread(() -> {
                if (hasPermission()) chooseDevice();
                else requestPermissions(new String[] { Manifest.permission.BLUETOOTH_CONNECT }, 1);
            });
        }

        @JavascriptInterface
        public void open(String address, int id) {
            closeSocket();
            new Thread(() -> connectAndRead(address, id)).start();
        }

        /** Returns an empty string on success, otherwise the reason. */
        @JavascriptInterface
        public String write(String hex) {
            byte[] frame = ReadOnly.parse(hex);
            if (frame == null) return "Blocked: message not allowed";
            BluetoothSocket s = socket;
            if (s == null) return "Not connected";
            try {
                s.getOutputStream().write(frame);
                return "";
            } catch (IOException e) {
                return String.valueOf(e.getMessage());
            }
        }

        @JavascriptInterface
        public void hrConnect() {
            runOnUiThread(MainActivity.this::findHeartMonitor);
        }

        @JavascriptInterface
        public void hrDisconnect() {
            runOnUiThread(() -> {
                heart.stop();
                page("hrStatus('off', 'Heart rate monitor removed')");
            });
        }

        @JavascriptInterface
        public void footStart() {
            runOnUiThread(MainActivity.this::startFootPod);
        }

        @JavascriptInterface
        public void footStop() {
            runOnUiThread(() -> {
                footPod.stop();
                page("footStatus('off', 'Stopped sending to the watch')");
            });
        }

        @JavascriptInterface
        public void footSpeed(double mph) {
            footPod.speed(mph);
        }

        @JavascriptInterface
        public void close() {
            closeSocket();
        }

        @JavascriptInterface
        public void save(String text) {
            runOnUiThread(() -> {
                logToSave = text;
                String stamp = new SimpleDateFormat("yyyy-MM-dd-HHmmss", Locale.US).format(new Date());
                Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("text/plain")
                        .putExtra(Intent.EXTRA_TITLE, "treadmill-log-" + stamp + ".txt");
                try {
                    startActivityForResult(intent, SAVE_LOG);
                } catch (RuntimeException e) {
                    js("saved('No app available to save files. Use Copy log.')");
                }
            });
        }

        @JavascriptInterface
        public void copy(String text) {
            runOnUiThread(() -> ((ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE))
                    .setPrimaryClip(ClipData.newPlainText("Treadmill log", text)));
        }
    }
}
