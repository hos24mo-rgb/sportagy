package com.azez.sportagy;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Classic Bluetooth SPP (RFCOMM) ELM327 OBD-II client.
 * Reads live vehicle telemetry on a background thread and forwards JSON snapshots
 * to the WebView UI without blocking the main thread.
 */
public class ObdManager {
    public interface Listener {
        void onStatus(String state, String message);
        void onData(String json);
    }

    private static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb");

    private final Context context;
    private final Listener listener;
    private final BluetoothAdapter adapter;

    private volatile boolean running = false;
    private volatile boolean connected = false;
    private Thread worker;
    private BluetoothSocket socket;
    private InputStream in;
    private OutputStream out;

    public ObdManager(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.adapter = BluetoothAdapter.getDefaultAdapter();
    }

    public boolean hasBluetoothPermission() {
        if (Build.VERSION.SDK_INT >= 31) {
            return context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    public boolean isConnected() {
        return connected;
    }

    public String getPairedDevicesJson() {
        JSONArray arr = new JSONArray();
        if (adapter == null) return arr.toString();
        if (!hasBluetoothPermission()) return arr.toString();
        try {
            if (!adapter.isEnabled()) return arr.toString();
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    JSONObject o = new JSONObject();
                    String name = d.getName();
                    o.put("name", (name != null && !name.trim().isEmpty()) ? name : "جهاز بلوتوث");
                    o.put("address", d.getAddress());
                    arr.put(o);
                }
            }
        } catch (Exception ignored) {
        }
        return arr.toString();
    }

    public void connect(final String address) {
        if (adapter == null) {
            emitStatus("error", "الجهاز لا يدعم البلوتوث");
            return;
        }
        if (!hasBluetoothPermission()) {
            emitStatus("permission", "يرجى منح صلاحية البلوتوث أولاً");
            return;
        }
        if (!adapter.isEnabled()) {
            emitStatus("error", "البلوتوث مغلق — يرجى تشغيله من الإعدادات");
            return;
        }
        if (address == null || address.trim().isEmpty()) {
            emitStatus("error", "اختر جهاز ELM327 من القائمة");
            return;
        }

        disconnect();
        running = true;
        emitStatus("connecting", "جاري الاتصال بقطعة OBD-II...");

        worker = new Thread(() -> {
            try {
                try { adapter.cancelDiscovery(); } catch (SecurityException ignored) {}
                BluetoothDevice device = adapter.getRemoteDevice(address.trim());
                socket = device.createRfcommSocketToServiceRecord(SPP_UUID);
                socket.connect();
                in = socket.getInputStream();
                out = socket.getOutputStream();

                // Initialize ELM327 adapter
                sendCommand("ATZ", 1200);
                sendCommand("ATE0", 400);
                sendCommand("ATL0", 300);
                sendCommand("ATS0", 300);
                sendCommand("ATH0", 300);
                sendCommand("ATSP0", 500);

                connected = true;
                emitStatus("connected", "متصل بـ OBD-II (" + safeName(device) + ")");
                pollLoop();
            } catch (Exception e) {
                if (running) {
                    emitStatus("error", "تعذر الاتصال: تأكد من تشغيل السويتش واقتران ELM327");
                }
            } finally {
                cleanupSocket();
                boolean wasRunning = running;
                running = false;
                connected = false;
                if (wasRunning) emitStatus("disconnected", "تم قطع الاتصال");
            }
        }, "ObdWorker");
        worker.start();
    }

    private String safeName(BluetoothDevice d) {
        try {
            String n = d.getName();
            return (n != null && !n.trim().isEmpty()) ? n : d.getAddress();
        } catch (SecurityException e) {
            return d.getAddress();
        }
    }

    private void pollLoop() {
        int cycle = 0;
        double lastVoltage = -1;
        int lastCoolant = -999;
        double lastFuel = -1;
        int lastIat = -999;

        while (running && connected) {
            try {
                int speed = parseSpeed(sendCommand("010D", 450));
                int rpm = parseRpm(sendCommand("010C", 450));
                double load = parsePercent(sendCommand("0104", 400), "4104");
                double throttle = parsePercent(sendCommand("0111", 400), "4111");

                // Slower PIDs polled every few cycles to keep RPM & speed snappy
                if (cycle % 4 == 0) {
                    int c = parseTemp(sendCommand("0105", 450), "4105");
                    if (c != -999) lastCoolant = c;
                    double v = parseVoltage(sendCommand("ATRV", 450));
                    if (v > 0) lastVoltage = v;
                }
                if (cycle % 8 == 0) {
                    double f = parsePercent(sendCommand("012F", 450), "412F");
                    if (f >= 0) lastFuel = f;
                    int iat = parseTemp(sendCommand("010F", 450), "410F");
                    if (iat != -999) lastIat = iat;
                }
                cycle++;

                JSONObject data = new JSONObject();
                if (speed >= 0) data.put("speed", speed);
                if (rpm >= 0) data.put("rpm", rpm);
                if (lastCoolant != -999) data.put("coolant", lastCoolant);
                if (lastFuel >= 0) data.put("fuel", Math.round(lastFuel * 10.0) / 10.0);
                if (load >= 0) data.put("load", Math.round(load * 10.0) / 10.0);
                if (throttle >= 0) data.put("throttle", Math.round(throttle * 10.0) / 10.0);
                if (lastVoltage > 0) data.put("voltage", Math.round(lastVoltage * 10.0) / 10.0);
                if (lastIat != -999) data.put("iat", lastIat);
                data.put("source", "obd");

                if (listener != null) listener.onData(data.toString());
                Thread.sleep(150);
            } catch (InterruptedException e) {
                break;
            } catch (IOException e) {
                break;
            } catch (Exception ignored) {
            }
        }
    }

    private String sendCommand(String cmd, long timeoutMs) throws IOException {
        if (out == null || in == null) throw new IOException("Closed");
        // Drain stale bytes
        while (in.available() > 0) in.read();
        out.write((cmd + "\r").getBytes("US-ASCII"));
        out.flush();

        StringBuilder sb = new StringBuilder();
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end && running) {
            if (in.available() > 0) {
                int c = in.read();
                if (c < 0) break;
                if (c == '>') break;
                sb.append((char) c);
            } else {
                try { Thread.sleep(15); } catch (InterruptedException ignored) { break; }
            }
        }
        return sb.toString().toUpperCase(Locale.US).replaceAll("\\s+", "");
    }

    static int parseSpeed(String raw) {
        int idx = raw.indexOf("410D");
        if (idx < 0 || raw.length() < idx + 6) return -1;
        try { return Integer.parseInt(raw.substring(idx + 4, idx + 6), 16); } catch (Exception e) { return -1; }
    }

    static int parseRpm(String raw) {
        int idx = raw.indexOf("410C");
        if (idx < 0 || raw.length() < idx + 8) return -1;
        try {
            int a = Integer.parseInt(raw.substring(idx + 4, idx + 6), 16);
            int b = Integer.parseInt(raw.substring(idx + 6, idx + 8), 16);
            return ((a * 256) + b) / 4;
        } catch (Exception e) { return -1; }
    }

    static int parseTemp(String raw, String prefix) {
        int idx = raw.indexOf(prefix);
        if (idx < 0 || raw.length() < idx + prefix.length() + 2) return -999;
        try {
            return Integer.parseInt(raw.substring(idx + prefix.length(), idx + prefix.length() + 2), 16) - 40;
        } catch (Exception e) { return -999; }
    }

    static double parsePercent(String raw, String prefix) {
        int idx = raw.indexOf(prefix);
        if (idx < 0 || raw.length() < idx + prefix.length() + 2) return -1;
        try {
            int a = Integer.parseInt(raw.substring(idx + prefix.length(), idx + prefix.length() + 2), 16);
            return (a * 100.0) / 255.0;
        } catch (Exception e) { return -1; }
    }

    static double parseVoltage(String raw) {
        if (raw == null) return -1;
        String clean = raw.replace("ATRV", "").replace("V", "").replaceAll("[^0-9.]", "");
        if (clean.isEmpty()) return -1;
        try { return Double.parseDouble(clean); } catch (Exception e) { return -1; }
    }

    public void disconnect() {
        running = false;
        connected = false;
        cleanupSocket();
        if (worker != null) {
            worker.interrupt();
            worker = null;
        }
    }

    private void cleanupSocket() {
        if (in != null) try { in.close(); } catch (Exception ignored) {}
        if (out != null) try { out.close(); } catch (Exception ignored) {}
        if (socket != null) try { socket.close(); } catch (Exception ignored) {}
        in = null;
        out = null;
        socket = null;
    }

    private void emitStatus(String state, String message) {
        if (listener != null) listener.onStatus(state, message);
    }
}
