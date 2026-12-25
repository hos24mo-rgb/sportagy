package com.azez.sportagy;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.Locale;

public class MainActivity extends Activity implements LocationListener {
    private WebView web;
    private LocationManager lm;
    private TileCacheManager tileCache;
    private ObdManager obd;
    private ValueCallback<Uri[]> fileCallback;
    private boolean gpsActive = false;
    private static final int REQ_LOC = 10;
    private static final int REQ_FILE = 11;
    private static final int REQ_BT = 12;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        hideSystemUi();

        tileCache = new TileCacheManager(this);
        obd = new ObdManager(this, new ObdManager.Listener() {
            @Override
            public void onStatus(final String state, final String message) {
                runOnUiThread(() -> {
                    if (web != null) {
                        String js = "if(window.onObdStatus)window.onObdStatus("
                                + JSONObject.quote(state) + "," + JSONObject.quote(message) + ");";
                        web.evaluateJavascript(js, null);
                    }
                });
            }

            @Override
            public void onData(final String json) {
                runOnUiThread(() -> {
                    if (web != null) {
                        web.evaluateJavascript("if(window.onObdData)window.onObdData(" + json + ");", null);
                    }
                });
            }
        });

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#0a0f18"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setDisplayZoomControls(false);

        web.addJavascriptInterface(new NativeBridge(), "SportagyNative");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (request != null && request.getUrl() != null) {
                    String url = request.getUrl().toString();
                    if (tileCache != null && tileCache.isTileUrl(url)) {
                        return tileCache.interceptTile(url);
                    }
                }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request != null ? request.getUrl() : null;
                if (uri == null) return true;
                String scheme = uri.getScheme();
                if ("file".equals(scheme) || "about".equals(scheme)) return false;
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView wv, ValueCallback<Uri[]> cb,
                                             FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.setType("audio/*");
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                try {
                    startActivityForResult(Intent.createChooser(i, "اختر ملفات الموسيقى"), REQ_FILE);
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });

        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");

        lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        if (hasLocationPermission()) {
            startGps();
        } else if (Build.VERSION.SDK_INT >= 23) {
            requestPermissions(new String[]{
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_LOC);
        }
    }

    private final class NativeBridge {
        @JavascriptInterface
        public String getTileCacheStats() {
            return tileCache != null ? tileCache.getStatsJson() : "{\"count\":0,\"bytes\":0}";
        }

        @JavascriptInterface
        public boolean clearTileCache() {
            return tileCache != null && tileCache.clearCache();
        }

        @JavascriptInterface
        public void prefetchTiles(String jsonUrls) {
            if (tileCache == null) return;
            tileCache.prefetch(jsonUrls, (done, total, failed) -> runOnUiThread(() -> {
                if (web != null) {
                    String js = String.format(Locale.US,
                            "if(window.onCacheProgress)window.onCacheProgress(%d,%d,%d);",
                            done, total, failed);
                    web.evaluateJavascript(js, null);
                }
            }));
        }

        @JavascriptInterface
        public boolean hasBluetoothPermission() {
            return obd != null && obd.hasBluetoothPermission();
        }

        @JavascriptInterface
        public void requestBluetoothPermission() {
            if (Build.VERSION.SDK_INT >= 31) {
                runOnUiThread(() -> requestPermissions(
                        new String[]{Manifest.permission.BLUETOOTH_CONNECT}, REQ_BT));
            }
        }

        @JavascriptInterface
        public String getPairedBluetoothDevices() {
            return obd != null ? obd.getPairedDevicesJson() : "[]";
        }

        @JavascriptInterface
        public void connectObd(String address) {
            if (obd != null) obd.connect(address);
        }

        @JavascriptInterface
        public void disconnectObd() {
            if (obd != null) obd.disconnect();
        }

        @JavascriptInterface
        public boolean isObdConnected() {
            return obd != null && obd.isConnected();
        }
    }

    private boolean hasLocationPermission() {
        if (Build.VERSION.SDK_INT < 23) return true;
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    @SuppressWarnings("deprecation")
    private void hideSystemUi() {
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            WindowInsetsController ctrl = getWindow().getInsetsController();
            if (ctrl != null) {
                ctrl.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                ctrl.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemUi();
    }

    private void startGps() {
        if (lm == null || gpsActive || !hasLocationPermission()) return;
        try {
            boolean anyProvider = false;
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, this);
                anyProvider = true;
            }
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 2000, 0, this);
                anyProvider = true;
            }
            gpsActive = anyProvider;
            Location last = null;
            try { last = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER); } catch (Exception ignored) {}
            if (last == null) {
                try { last = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER); } catch (Exception ignored) {}
            }
            if (last != null) onLocationChanged(last);
        } catch (SecurityException ignored) {
            gpsActive = false;
        }
    }

    private void stopGps() {
        if (lm != null && gpsActive) {
            try { lm.removeUpdates(this); } catch (Exception ignored) {}
        }
        gpsActive = false;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        boolean granted = false;
        if (results != null) {
            for (int r : results) {
                if (r == PackageManager.PERMISSION_GRANTED) {
                    granted = true;
                    break;
                }
            }
        }
        if (code == REQ_LOC) {
            if (granted) {
                startGps();
            } else {
                Toast.makeText(this, "تم رفض صلاحية الموقع — سيتم استخدام السرعة التجريبية",
                        Toast.LENGTH_LONG).show();
            }
        } else if (code == REQ_BT && web != null) {
            String msg = granted ? "تم منح صلاحية البلوتوث" : "تم رفض صلاحية البلوتوث";
            String state = granted ? "permission_granted" : "error";
            web.evaluateJavascript("if(window.onObdStatus)window.onObdStatus("
                    + JSONObject.quote(state) + "," + JSONObject.quote(msg) + ");", null);
        }
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code == REQ_FILE && fileCallback != null) {
            Uri[] uris = null;
            if (result == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int n = data.getClipData().getItemCount();
                    uris = new Uri[n];
                    for (int i = 0; i < n; i++) uris[i] = data.getClipData().getItemAt(i).getUri();
                } else if (data.getData() != null) {
                    uris = new Uri[]{data.getData()};
                }
            }
            fileCallback.onReceiveValue(uris);
            fileCallback = null;
        }
    }

    @Override
    public void onLocationChanged(Location loc) {
        if (web == null || loc == null) return;
        double kmh = loc.hasSpeed() ? loc.getSpeed() * 3.6 : -1;
        float acc = loc.hasAccuracy() ? loc.getAccuracy() : -1f;
        float brg = loc.hasBearing() ? loc.getBearing() : -1f;
        String js = String.format(Locale.US,
                "if(window.onGps)window.onGps(%.6f,%.6f,%.1f,%.0f,%.1f);",
                loc.getLatitude(), loc.getLongitude(), kmh, acc, brg);
        web.evaluateJavascript(js, null);
    }

    @Override public void onStatusChanged(String p, int st, Bundle e) {}

    @Override
    public void onProviderEnabled(String p) {
        if (hasLocationPermission()) {
            stopGps();
            startGps();
        }
    }

    @Override public void onProviderDisabled(String p) {}

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (web != null) {
            web.evaluateJavascript(
                    "(function(){var o=document.querySelector('.screen.open');if(o&&window.showScreen){window.showScreen('');return 'handled';}return 'exit';})()",
                    value -> {
                        if (!"\"handled\"".equals(value)) {
                            MainActivity.super.onBackPressed();
                        }
                    });
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemUi();
        if (web != null) web.onResume();
        if (hasLocationPermission()) startGps();
    }

    @Override
    protected void onPause() {
        stopGps();
        if (web != null) web.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        stopGps();
        if (obd != null) obd.disconnect();
        if (tileCache != null) tileCache.shutdown();
        if (fileCallback != null) {
            fileCallback.onReceiveValue(null);
            fileCallback = null;
        }
        if (web != null) {
            ViewGroup parent = (ViewGroup) web.getParent();
            if (parent != null) parent.removeView(web);
            web.loadUrl("about:blank");
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
