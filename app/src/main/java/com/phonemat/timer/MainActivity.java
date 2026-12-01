package com.phonemat.timer;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

/**
 * Shows the PhoneMat timer screen (assets/index.html) and connects its
 * "Bluetooth" option to GanTimerPeripheral.
 */
public class MainActivity extends Activity {

    private static final int REQ_PERMS = 1;
    private static final int REQ_ENABLE_BT = 2;

    private WebView web;
    private GanTimerPeripheral ble;
    private boolean startWhenReady = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        ble = new GanTimerPeripheral(this, status -> runOnUiThread(() -> {
            if (web != null) {
                web.evaluateJavascript(
                        "window.onBleStatus && window.onBleStatus(" + JSONObject.quote(status) + ")", null);
            }
        }));

        web = new WebView(this);
        web.setBackgroundColor(0xFF121316);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.setHapticFeedbackEnabled(false);
        web.setLongClickable(false);
        web.setOnLongClickListener(v -> true);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);          // saves your times and settings
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setSupportZoom(false);
        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new Bridge(), "PhoneMatBLE");
        web.loadUrl("file:///android_asset/index.html");
        setContentView(web);
    }

    /** Called from the page's JavaScript as window.PhoneMatBLE.* */
    private class Bridge {
        @JavascriptInterface public void start() { runOnUiThread(MainActivity.this::startBluetooth); }
        @JavascriptInterface public void stop() { startWhenReady = false; ble.stop(); }
        @JavascriptInterface public void send(int state, int ms) { ble.send(state, ms); }
    }

    private void startBluetooth() {
        startWhenReady = true;
        if (Build.VERSION.SDK_INT >= 31) {
            boolean adv = checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED;
            boolean con = checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
            if (!adv || !con) {
                requestPermissions(new String[]{
                        Manifest.permission.BLUETOOTH_ADVERTISE,
                        Manifest.permission.BLUETOOTH_CONNECT}, REQ_PERMS);
                return;
            }
        }
        BluetoothManager mgr = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = mgr == null ? null : mgr.getAdapter();
        if (adapter != null && !adapter.isEnabled()) {
            try {
                startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE_BT);
                return;
            } catch (SecurityException ignored) {
                // fall through; the peripheral will report that Bluetooth is off
            }
        }
        startWhenReady = false;
        ble.start();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERMS) return;
        boolean ok = grantResults.length > 0;
        for (int r : grantResults) ok &= r == PackageManager.PERMISSION_GRANTED;
        if (ok && startWhenReady) startBluetooth();
        else if (!ok) {
            startWhenReady = false;
            reportError("PhoneMat needs the Nearby devices permission for Bluetooth. Allow it in Settings → Apps → PhoneMat → Permissions.");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_ENABLE_BT) return;
        if (resultCode == RESULT_OK && startWhenReady) startBluetooth();
        else {
            startWhenReady = false;
            reportError("Bluetooth is off. Turn it on to connect to csTimer.");
        }
    }

    private void reportError(String msg) {
        web.evaluateJavascript(
                "window.onBleStatus && window.onBleStatus(" + JSONObject.quote("error:" + msg) + ")", null);
    }

    @Override
    protected void onDestroy() {
        ble.stop();
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
