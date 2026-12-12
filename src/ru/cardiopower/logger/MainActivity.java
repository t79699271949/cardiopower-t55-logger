package ru.cardiopower.logger;

import android.app.Activity;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothSocket;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.os.Handler;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

public class MainActivity extends Activity {

    private static final int HTTP_PORT = 8099;
    private volatile boolean httpRunning = true;
    private int bleResults = 0;
    private String bleErr = null;

    private static class Entry {
        String name;
        String mac;
        int rssi;
        boolean ble;
        long last;
        String extra;
        java.util.Set<String> svc;
    }

    private final Map<String, Entry> found = new TreeMap<String, Entry>();
    private TextView header;
    private TextView list;
    private LinearLayout listBox;
    private static final String PREFS = "blescan";
    private static final String PREF_MAC = "mac";
    private static final String PREF_NAME = "mac_name";
    private static final String DEFAULT_MAC = "5C:B1:DE:C3:A9:E4";
    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;
    private Handler handler = new Handler();

    private final BroadcastReceiver classicRx = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!BluetoothDevice.ACTION_FOUND.equals(intent.getAction())) return;
            BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            if (dev == null) return;
            short rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, (short) 0);
            String name = null;
            try { name = dev.getName(); } catch (Exception ignored) {}
            put(name, dev.getAddress(), rssi, false, "classic");
        }
    };

    private final ScanCallback bleCb = new ScanCallback() {
        @Override
        public void onScanResult(int type, ScanResult r) {
            bleResults++;
            String name = null;
            if (r.getScanRecord() != null) name = r.getScanRecord().getDeviceName();
            if (name == null && r.getDevice() != null) {
                try { name = r.getDevice().getName(); } catch (Exception ignored) {}
            }
            String extra = "ble";
            if (r.getScanRecord() != null && r.getScanRecord().getServiceUuids() != null
                    && !r.getScanRecord().getServiceUuids().isEmpty()) {
                extra = "ble " + r.getScanRecord().getServiceUuids().get(0).toString().substring(4, 8);
            }
            put(name, r.getDevice().getAddress(), r.getRssi(), true, extra);
        }
    };

    private void put(String name, String mac, int rssi, boolean ble, String extra) {
        if (mac == null) return;
        Entry e = found.get(mac);
        if (e == null) {
            e = new Entry();
            e.mac = mac;
            found.put(mac, e);
        }
        if (name != null && name.trim().length() > 0) e.name = name.trim();
        e.rssi = rssi;
        e.ble = ble;
        if (extra != null && extra.startsWith("ble ")) {
            if (e.svc == null) e.svc = new java.util.LinkedHashSet<String>();
            e.svc.add(extra.substring(4).trim().toLowerCase());
            StringBuilder all = new StringBuilder("ble");
            for (String u : e.svc) all.append(" ").append(u);
            e.extra = all.toString();
        } else {
            e.extra = extra;
        }
        e.last = System.currentTimeMillis();
    }

    // ---------- встроенный HTTP-сервер (порт 8099) ----------
    private void startHttpServer() {
        Thread t = new Thread(new Runnable() {
            public void run() {
                ServerSocket ss = null;
                try {
                    ss = new ServerSocket(HTTP_PORT);
                    while (httpRunning) {
                        Socket s = ss.accept();
                        try {
                            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream()));
                            String line = in.readLine();
                            String path = "/";
                            if (line != null && line.contains(" ")) path = line.split(" ")[1];
                            String body, type;
                            if (path.startsWith("/text")) {
                                body = asText();
                                type = "text/plain; charset=utf-8";
                            } else if (path.startsWith("/bonded")) {
                                body = asBonded();
                                type = "application/json; charset=utf-8";
                            } else if (path.startsWith("/rec")) {
                                if (path.startsWith("/rec/start")) {
                                    String mac = macParam(path);
                                    boolean auto = "1".equals(stringParam(path, "auto"));
                                    body = (mac == null)
                                            ? "{\"error\":\"нужен mac: /rec/start?mac=..&auto=1\"}"
                                            : recStart(mac, auto);
                                } else if (path.startsWith("/rec/auto")) {
                                    String mac = macParam(path);
                                    boolean on = !"0".equals(stringParam(path, "on"));
                                    if (on) {
                                        body = recStart(mac, true);
                                    } else {
                                        body = recStop();
                                    }
                                } else if (path.startsWith("/rec/stop")) {
                                    body = recStop();
                                } else {
                                    body = recStateJson();
                                }
                                type = "application/json; charset=utf-8";
                            } else if (path.startsWith("/select")) {
                                String m = stringParam(path, "mac");
                                String nm = stringParam(path, "name");
                                if (m == null || m.length() < 17) {
                                    body = "{\"error\":\"нужен mac\"}";
                                } else {
                                    saveMac(m, nm == null ? "" : nm);
                                    try { recStop(); recStart(m, true); } catch (Exception ignored) {}
                                    body = "{\"selected\":\"" + esc(m) + "\",\"name\":\""
                                            + esc(nm == null ? "" : nm) + "\"}";
                                }
                                type = "application/json; charset=utf-8";
                            } else if (path.startsWith("/ui")) {
                                String p = stringParam(path, "pane");
                                final int idx = (p == null) ? 0 : Integer.parseInt(p.trim());
                                runOnUiThread(new Runnable() {
                                    public void run() { showPane(idx); }
                                });
                                body = "{\"pane\":" + idx + "}";
                                type = "application/json; charset=utf-8";
                            } else if (path.startsWith("/applog")) {
                                String nm = stringParam(path, "file");
                                body = (nm == null) ? appLogJson(200) : appLogFile(nm);
                                type = "application/json; charset=utf-8";
                            } else if (path.startsWith("/log")) {
                                String nm = stringParam(path, "name");
                                body = (nm == null) ? logList() : logRead(nm);
                                type = "application/json; charset=utf-8";
                            } else if (path.startsWith("/scenario")) {
                                String mac = macParam(path);
                                int sp = numParam(path, "speed", 20);   // 20 = 2.0 км/ч (0.1 км/ч)
                                int inc = numParam(path, "incline", 0);
                                body = (mac == null)
                                        ? "{\"error\":\"нужно: /scenario?mac=..&speed=20&incline=0&secs=10\"}"
                                        : scenarioRun(mac, sp, inc, secsParam(path, 10));
                                type = "application/json; charset=utf-8";
                            } else if (path.startsWith("/spp")) {
                                String mac = macParam(path);
                                String cmd = stringParam(path, "cmd");
                                body = (mac == null || cmd == null)
                                        ? "{\"error\":\"нужно: /spp?mac=..&cmd=0251510 3&secs=4\"}"
                                        : sppSend(mac, cmd, secsParam(path, 4), msParam(path, "ch", 0));
                                type = "application/json; charset=utf-8";
                            } else if (path.startsWith("/control")) {
                                String mac = macParam(path);
                                String acts = stringParam(path, "actions");
                                boolean confirm = "1".equals(stringParam(path, "confirm"));
                                body = (mac == null || acts == null)
                                        ? "{\"error\":\"нужно: /control?mac=..&actions=request,speed:1.3,incline:1&confirm=1\"}"
                                        : controlActions(mac, acts, confirm);
                                type = "application/json; charset=utf-8";
                            } else if (path.startsWith("/vendor")) {
                                String mac = macParam(path);
                                body = (mac == null)
                                        ? "{\"error\":\"нужен mac: /vendor?mac=AA:BB:...&secs=12\"}"
                                        : readVendorRetry(mac, secsParam(path, 10), msParam(path, "period", 900), stringParam(path, "cmds"));
                                type = "application/json; charset=utf-8";
                            } else if (path.startsWith("/ftms")) {
                                String mac = macParam(path);
                                body = (mac == null)
                                        ? "{\"error\":\"нужен mac: /ftms?mac=AA:BB:...\"}"
                                        : readFtms(mac);
                                type = "application/json; charset=utf-8";
                            } else if (path.startsWith("/gatt")) {
                                String mac = macParam(path);
                                body = (mac == null)
                                        ? "{\"error\":\"нужен mac: /gatt?mac=AA:BB:...\"}"
                                        : readGatt(mac);
                                type = "application/json; charset=utf-8";
                            } else {
                                body = asJson();
                                type = "application/json; charset=utf-8";
                            }
                            byte[] bytes = body.getBytes("UTF-8");
                            OutputStream out = s.getOutputStream();
                            String head = "HTTP/1.1 200 OK\r\nContent-Type: " + type
                                    + "\r\nContent-Length: " + bytes.length
                                    + "\r\nConnection: close\r\n\r\n";
                            out.write(head.getBytes("UTF-8"));
                            out.write(bytes);
                            out.flush();
                        } catch (Exception ignored) {
                        } finally {
                            try { s.close(); } catch (Exception ignored) {}
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    try { if (ss != null) ss.close(); } catch (Exception ignored) {}
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private synchronized List<Entry> snapshot() {
        List<Entry> rows = new ArrayList<Entry>(found.values());
        Collections.sort(rows, new Comparator<Entry>() {
            public int compare(Entry a, Entry b) {
                return b.rssi - a.rssi;
            }
        });
        return rows;
    }

    private String asJson() {
        List<Entry> rows = snapshot();
        long now = System.currentTimeMillis();
        StringBuilder sb = new StringBuilder();
        sb.append("{\"port\":").append(HTTP_PORT)
          .append(",\"count\":").append(rows.size())
          .append(",\"bluetooth_on\":").append(adapter != null && adapter.isEnabled())
          .append(",\"le_scanner\":").append(scanner != null)
          .append(",\"ble_results\":").append(bleResults)
          .append(",\"ble_err\":\"").append(esc(bleErr)).append("\"")
          .append(",\"devices\":[");
        boolean first = true;
        for (Entry e : rows) {
            if (!first) sb.append(",");
            first = false;
            sb.append("{\"rssi\":").append(e.rssi)
              .append(",\"mac\":\"").append(e.mac).append("\"")
              .append(",\"name\":\"").append(esc(e.name)).append("\"")
              .append(",\"ble\":").append(e.ble)
              .append(",\"src\":\"").append(esc(e.extra)).append("\"")
              .append(",\"age_s\":").append((now - e.last) / 1000)
              .append("}");
        }
        sb.append("]}");
        return sb.toString();
    }

    /** Метка типа устройства по рекламным данным (без подключения). */
    private static String devLabel(Entry e) {
        String src = e.extra == null ? "" : e.extra.toLowerCase();
        String nm = e.name == null ? "" : e.name.toLowerCase();
        boolean fitshow = src.contains("fff0") || src.contains("e0ff")
                || nm.startsWith("fs-") || nm.startsWith("sw-");
        boolean looksTreadmill = nm.startsWith("cp ") || nm.startsWith("fs-") || nm.startsWith("sw-");
        if (fitshow) return " [FitShow]";
        if (looksTreadmill) return " [дорожка?]";
        return "";
    }

    /** На Android 6+ запись файлов и BLE-скан требуют разрешений в рантайме. */
    private void askPermissions() {
        try {
            if (android.os.Build.VERSION.SDK_INT < 23) return;
            java.util.List<String> need = new java.util.ArrayList<String>();
            if (checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                need.add(android.Manifest.permission.WRITE_EXTERNAL_STORAGE);
            }
            if (checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                need.add(android.Manifest.permission.ACCESS_COARSE_LOCATION);
            }
            if (!need.isEmpty()) {
                log("APP", "запрашиваю разрешения: " + need);
                requestPermissions(need.toArray(new String[need.size()]), 1001);
            }
        } catch (Exception e) {
            log("APP", "ошибка запроса разрешений: " + e);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        try {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < perms.length; i++) {
                sb.append(perms[i]).append("=").append(
                        res[i] == android.content.pm.PackageManager.PERMISSION_GRANTED ? "да" : "нет")
                        .append(" ");
            }
            log("APP", "ответ на разрешения: " + sb);
        } catch (Exception ignored) {}
    }

    private String savedMac() {
        String m = null;
        try {
            m = getSharedPreferences(PREFS, MODE_PRIVATE).getString(PREF_MAC, null);
        } catch (Exception ignored) {}
        return (m == null || m.length() < 17) ? DEFAULT_MAC : m;
    }

    private String savedName() {
        try {
            return getSharedPreferences(PREFS, MODE_PRIVATE).getString(PREF_NAME, "");
        } catch (Exception ignored) {}
        return "";
    }

    private void saveMac(String mac, String name) {
        try {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putString(PREF_MAC, mac)
                    .putString(PREF_NAME, name == null ? "" : name)
                    .apply();
            log("APP", "выбрана дорожка: " + mac + " (" + name + ")");
        } catch (Exception ignored) {}
    }

    private String asText() {
        List<Entry> rows = snapshot();
        long now = System.currentTimeMillis();
        StringBuilder sb = new StringBuilder();
        sb.append("BT RSSI: ").append(rows.size()).append(" устройств\n");
        for (Entry e : rows) {
            sb.append(String.format("%4d dBm  %-22s %-18s %s%s%s%n",
                    e.rssi,
                    e.name == null ? "(без имени)" : e.name,
                    e.mac,
                    e.ble ? "BLE" : "классика",
                    devLabel(e),
                    (now - e.last) < 30000 ? "" : "  (устарело)"));
        }
        return sb.toString();
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }

    private static String stringParam(String path, String name) {
        String key = name + "=";
        int i = path.indexOf(key);
        if (i < 0) return null;
        String v = path.substring(i + key.length());
        int amp = v.indexOf('&');
        if (amp >= 0) v = v.substring(0, amp);
        return v.trim();
    }

    private static int numParam(String path, String name, int def) {
        int i = path.indexOf(name + "=");
        if (i < 0) return def;
        String v = path.substring(i + name.length() + 1);
        int amp = v.indexOf('&');
        if (amp >= 0) v = v.substring(0, amp);
        try { return Integer.parseInt(v.trim()); } catch (Exception e) { return def; }
    }

    private static int msParam(String path, String name, int def) {
        int i = path.indexOf(name + "=");
        if (i < 0) return def;
        String v = path.substring(i + name.length() + 1);
        int amp = v.indexOf('&');
        if (amp >= 0) v = v.substring(0, amp);
        try { return Math.max(100, Math.min(5000, Integer.parseInt(v.trim()))); } catch (Exception e) { return def; }
    }

    private static int secsParam(String path, int def) {
        int i = path.indexOf("secs=");
        if (i < 0) return def;
        String v = path.substring(i + 5);
        int amp = v.indexOf('&');
        if (amp >= 0) v = v.substring(0, amp);
        try { return Math.max(3, Math.min(40, Integer.parseInt(v.trim()))); } catch (Exception e) { return def; }
    }

    private static String macParam(String path) {
        int i = path.indexOf("mac=");
        if (i < 0) return null;
        String v = path.substring(i + 4);
        int amp = v.indexOf('&');
        if (amp >= 0) v = v.substring(0, amp);
        v = v.trim().toUpperCase().replace("%3A", ":");
        return v.length() >= 17 ? v : null;
    }

    // ---------- сопряжённые устройства ----------
    private String asBonded() {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"bonded\":[");
        boolean first = true;
        try {
            for (BluetoothDevice d : adapter.getBondedDevices()) {
                if (!first) sb.append(",");
                first = false;
                int major = -1, cls = -1;
                try {
                    if (d.getBluetoothClass() != null) {
                        major = d.getBluetoothClass().getMajorDeviceClass();
                        cls = d.getBluetoothClass().getDeviceClass();
                    }
                } catch (Exception ignored) {}
                sb.append("{\"name\":\"").append(esc(safeName(d))).append("\"")
                  .append(",\"mac\":\"").append(d.getAddress()).append("\"")
                  .append(",\"bond\":").append(d.getBondState())
                  .append(",\"major\":").append(major)
                  .append(",\"class\":").append(cls)
                  .append("}");
            }
        } catch (Exception e) {
            sb.append("],\"error\":\"").append(esc(e.toString())).append("\"");
            return sb.toString() + "}";
        }
        sb.append("]}");
        return sb.toString();
    }

    private static String safeName(BluetoothDevice d) {
        try { return d.getName(); } catch (Exception e) { return null; }
    }

    // ---------- чтение GATT-сервисов ----------
    private BluetoothGatt gatt;
    private final java.util.concurrent.CountDownLatch gattLatch =
            new java.util.concurrent.CountDownLatch(1);
    private volatile String gattServices = null;

    private String readGatt(String mac) {
        StringBuilder sb = new StringBuilder();
        try {
            final BluetoothDevice dev = adapter.getRemoteDevice(mac);
            gattServices = null;
            final java.util.concurrent.CountDownLatch latch =
                    new java.util.concurrent.CountDownLatch(1);
            handler.post(new Runnable() {
                public void run() {
                    try {
                        gatt = dev.connectGatt(MainActivity.this, false, new BluetoothGattCallback() {
                            @Override
                            public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
                                if (newState == 2) {   // STATE_CONNECTED
                                    try { g.discoverServices(); } catch (Exception ignored) {}
                                } else if (newState == 0) {
                                    latch.countDown();
                                }
                            }

                            @Override
                            public void onServicesDiscovered(BluetoothGatt g, int status) {
                                StringBuilder s = new StringBuilder();
                                s.append("{\"mac\":\"").append(g.getDevice().getAddress()).append("\"")
                                 .append(",\"name\":\"").append(esc(safeName(g.getDevice()))).append("\"")
                                 .append(",\"services\":[");
                                boolean first = true;
                                for (BluetoothGattService sv : g.getServices()) {
                                    if (!first) s.append(",");
                                    first = false;
                                    s.append("{\"uuid\":\"").append(sv.getUuid().toString()).append("\"")
                                     .append(",\"chars\":[");
                                    boolean f2 = true;
                                    for (BluetoothGattCharacteristic ch : sv.getCharacteristics()) {
                                        if (!f2) s.append(",");
                                        f2 = false;
                                        s.append("{\"uuid\":\"").append(ch.getUuid().toString()).append("\"")
                                         .append(",\"props\":").append(ch.getProperties()).append("}");
                                    }
                                    s.append("]}");
                                }
                                s.append("]}");
                                gattServices = s.toString();
                                latch.countDown();
                            }
                        });
                    } catch (Exception e) {
                        gattServices = "{\"error\":\"" + esc(e.toString()) + "\"}";
                        latch.countDown();
                    }
                }
            });
            latch.await(12, java.util.concurrent.TimeUnit.SECONDS);
            if (gatt != null) {
                try { gatt.disconnect(); gatt.close(); } catch (Exception ignored) {}
                gatt = null;
            }
            if (gattServices == null) {
                return "{\"mac\":\"" + mac + "\",\"error\":\"нет ответа за 12 с — устройство не отвечает как GATT (возможно, только классический BT)\"}";
            }
            return gattServices;
        } catch (Exception e) {
            return "{\"mac\":\"" + mac + "\",\"error\":\"" + esc(e.toString()) + "\"}";
        }
    }

    // ---------- чтение FTMS (скорость, наклон, дистанция) ----------
    private static java.util.UUID uuid16(String shortId) {
        return java.util.UUID.fromString("0000" + shortId + "-0000-1000-8000-00805f9b34fb");
    }

    private static java.util.UUID CCCD = java.util.UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private static String hex(byte[] v) {
        if (v == null) return "";
        StringBuilder s = new StringBuilder();
        for (byte b : v) s.append(String.format("%02x", b));
        return s.toString();
    }

    private final java.util.LinkedList<BluetoothGattCharacteristic> pending =
            new java.util.LinkedList<BluetoothGattCharacteristic>();

    private void pumpReads(BluetoothGatt g) {
        BluetoothGattCharacteristic c;
        synchronized (pending) { c = pending.poll(); }
        if (c != null) {
            try { g.readCharacteristic(c); } catch (Exception ignored) {}
        } else {
            enableTreadmillNotify(g);
        }
    }

    private void enableTreadmillNotify(BluetoothGatt g) {
        try {
            BluetoothGattService ftms = g.getService(uuid16("1826"));
            if (ftms == null) return;
            for (String u : new String[]{"2acd", "2ada", "2ad3"}) {
                BluetoothGattCharacteristic ch = ftms.getCharacteristic(uuid16(u));
                if (ch == null) continue;
                if ((ch.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0) continue;
                g.setCharacteristicNotification(ch, true);
                BluetoothGattDescriptor d = ch.getDescriptor(CCCD);
                if (d != null) {
                    d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    g.writeDescriptor(d);
                }
            }
        } catch (Exception ignored) {}
    }

    private String readFtms(String mac) {
        final BluetoothGatt[] holder = new BluetoothGatt[1];
        final StringBuilder reads = new StringBuilder();
        final StringBuilder samples = new StringBuilder();
        final StringBuilder statuses = new StringBuilder();
        final StringBuilder conns = new StringBuilder();
        final BluetoothDevice dev;
        try {
            dev = adapter.getRemoteDevice(mac);
        } catch (Exception e) {
            return "{\"error\":\"плохой mac\"}";
        }

        handler.post(new Runnable() {
            public void run() {
                try {
                    if (scanner != null) {
                        try {
                            ScanSettings s = new ScanSettings.Builder()
                                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
                            scanner.startScan(null, s, bleCb);
                        } catch (Exception ignored) {}
                    }
                } catch (Exception ignored) {}
            }
        });
        try { Thread.sleep(3500); } catch (Exception ignored) {}
        handler.post(new Runnable() {
            public void run() {
                try { if (scanner != null) scanner.stopScan(bleCb); } catch (Exception ignored) {}
            }
        });

        handler.post(new Runnable() {
            public void run() {
                try {
                    holder[0] = dev.connectGatt(MainActivity.this, false, new BluetoothGattCallback() {
                        @Override
                        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
                            synchronized (conns) {
                                if (conns.length() > 0) conns.append(",");
                                conns.append("{\"status\":").append(status)
                                     .append(",\"state\":").append(newState).append("}");
                            }
                            if (newState == 2) {
                                try { g.discoverServices(); } catch (Exception ignored) {}
                            }
                        }

                        @Override
                        public void onServicesDiscovered(BluetoothGatt g, int status) {
                            BluetoothGattService ftms = g.getService(uuid16("1826"));
                            if (ftms == null) return;
                            synchronized (pending) {
                                pending.clear();
                                for (String u : new String[]{"2acc", "2ad4", "2ad5", "2ad6", "2ad7", "2ad8", "2ad3"}) {
                                    BluetoothGattCharacteristic c = ftms.getCharacteristic(uuid16(u));
                                    if (c != null) pending.add(c);
                                }
                                BluetoothGattService di = g.getService(uuid16("180a"));
                                if (di != null) {
                                    for (String u : new String[]{"2a29", "2a24", "2a25", "2a27", "2a28", "2a2a", "2a23"}) {
                                        BluetoothGattCharacteristic c = di.getCharacteristic(uuid16(u));
                                        if (c != null) pending.add(c);
                                    }
                                }
                            }
                            pumpReads(g);
                        }

                        @Override
                        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
                            synchronized (reads) {
                                if (reads.length() > 0) reads.append(",");
                                reads.append("\"cccd\":\"").append(status).append("\"");
                            }
                        }

                        @Override
                        public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, int st) {
                            synchronized (reads) {
                                if (reads.length() > 0) reads.append(",");
                                reads.append("\"").append(c.getUuid().toString().substring(4, 8))
                                     .append("\":\"").append(hex(c.getValue())).append("\"");
                            }
                            pumpReads(g);
                        }

                        @Override
                        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
                            String u = c.getUuid().toString().substring(4, 8);
                            synchronized (samples) {
                                if ("2ada".equals(u)) {
                                    if (statuses.length() > 0) statuses.append(",");
                                    statuses.append("\"").append(hex(c.getValue())).append("\"");
                                } else {
                                    if (samples.length() > 0) samples.append(",");
                                    samples.append("\"").append(hex(c.getValue())).append("\"");
                                }
                            }
                        }
                    });
                } catch (Exception e) {
                    synchronized (reads) { reads.append("\"error\":\"").append(esc(e.toString())).append("\""); }
                }
            }
        });

        try { Thread.sleep(15000); } catch (Exception ignored) {}

        if (holder[0] != null) {
            try { holder[0].disconnect(); holder[0].close(); } catch (Exception ignored) {}
        }

        StringBuilder out = new StringBuilder();
        out.append("{\"mac\":\"").append(mac).append("\",\"conn\":[");
        synchronized (conns) { out.append(conns.toString()); }
        out.append("],\"reads\":{");
        synchronized (reads) { out.append(reads.toString()); }
        out.append("},\"samples\":[");
        synchronized (samples) { out.append(samples.toString()); }
        out.append("],\"statuses\":[");
        synchronized (statuses) { out.append(statuses.toString()); }
        out.append("]}");
        return out.toString();
    }

    // ---------- вендорский канал FitShow (fff0: fff1 notify, fff2 write) ----------
    private static byte[] hexToBytes(String s) {
        s = s.replace(" ", "").replace(":", "");
        int n = s.length() / 2;
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private String readVendor(String mac, int secs) {
        final StringBuilder frames = new StringBuilder();
        final StringBuilder diag = new StringBuilder();
        final BluetoothGatt[] holder = new BluetoothGatt[1];
        final BluetoothGattCharacteristic[] wch = new BluetoothGattCharacteristic[1];
        final BluetoothDevice dev;
        try {
            dev = adapter.getRemoteDevice(mac);
        } catch (Exception e) {
            return "{\"error\":\"плохой mac\"}";
        }

        // короткий скан, чтобы стек «увидел» устройство
        handler.post(new Runnable() {
            public void run() {
                try {
                    if (scanner != null) {
                        ScanSettings s = new ScanSettings.Builder()
                                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
                        scanner.startScan(null, s, bleCb);
                    }
                } catch (Exception ignored) {}
            }
        });
        try { Thread.sleep(3000); } catch (Exception ignored) {}
        handler.post(new Runnable() {
            public void run() {
                try { if (scanner != null) scanner.stopScan(bleCb); } catch (Exception ignored) {}
            }
        });

        handler.post(new Runnable() {
            public void run() {
                try {
                    holder[0] = dev.connectGatt(MainActivity.this, false, new BluetoothGattCallback() {
                        @Override
                        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
                            synchronized (diag) {
                                if (diag.length() > 0) diag.append(",");
                                diag.append("{\"status\":").append(status).append(",\"state\":").append(newState).append("}");
                            }
                            if (newState == 2) {
                                try { g.discoverServices(); } catch (Exception ignored) {}
                            }
                        }

                        @Override
                        public void onServicesDiscovered(final BluetoothGatt g, int status) {
                            BluetoothGattService vs = g.getService(uuid16("fff0"));
                            if (vs == null) return;
                            final BluetoothGattCharacteristic info = vs.getCharacteristic(uuid16("fff1"));
                            wch[0] = vs.getCharacteristic(uuid16("fff2"));
                            if (info != null) {
                                try {
                                    g.setCharacteristicNotification(info, true);
                                    BluetoothGattDescriptor d = info.getDescriptor(CCCD);
                                    if (d != null) {
                                        d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                                        g.writeDescriptor(d);
                                    }
                                } catch (Exception ignored) {}
                            }
                        }

                        @Override
                        public void onDescriptorWrite(final BluetoothGatt g, BluetoothGattDescriptor d, int status) {
                            synchronized (diag) {
                                if (diag.length() > 0) diag.append(",");
                                diag.append("{\"cccd\":").append(status).append("}");
                            }
                            // опрос статуса раз в секунду, как это делает QZ
                            final byte[] poll = hexToBytes("02515103");
                            for (int i = 0; i < secs; i++) {
                                handler.postDelayed(new Runnable() {
                                    public void run() {
                                        BluetoothGattCharacteristic c = wch[0];
                                        if (c == null) return;
                                        try {
                                            c.setValue(poll);
                                            c.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
                                            g.writeCharacteristic(c);
                                        } catch (Exception ignored) {}
                                    }
                                }, i * 1000L);
                            }
                        }

                        @Override
                        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
                            synchronized (frames) {
                                if (frames.length() > 0) frames.append(",");
                                frames.append("\"").append(hex(c.getValue())).append("\"");
                            }
                        }
                    });
                } catch (Exception e) {
                    synchronized (diag) { diag.append("{\"err\":\"").append(esc(e.toString())).append("\"}"); }
                }
            }
        });

        try { Thread.sleep(secs * 1000L + 6000); } catch (Exception ignored) {}
        if (holder[0] != null) {
            try { holder[0].disconnect(); holder[0].close(); } catch (Exception ignored) {}
        }

        StringBuilder out = new StringBuilder();
        out.append("{\"mac\":\"").append(mac).append("\",\"conn\":[");
        synchronized (diag) { out.append(diag.toString()); }
        out.append("],\"frames\":[");
        synchronized (frames) { out.append(frames.toString()); }
        out.append("]}");
        return out.toString();
    }

    // ---------- вендорский канал: попытка с ретраями ----------
    private static void addItem(StringBuilder sb, String item) {
        if (sb.length() > 0) sb.append(",");
        sb.append(item);
    }

    private boolean vendorAttempt(String mac, int secs, int periodMs, final String[] cmds, final StringBuilder frames, StringBuilder diag) {
        final BluetoothGatt[] holder = new BluetoothGatt[1];
        final BluetoothGattCharacteristic[] wch = new BluetoothGattCharacteristic[1];
        final boolean[] connected = new boolean[1];
        final BluetoothDevice dev;
        try {
            dev = adapter.getRemoteDevice(mac);
        } catch (Exception e) {
            addItem(diag, "{\"err\":\"plohoy mac\"}");
            return false;
        }

        handler.post(new Runnable() {
            public void run() {
                try {
                    if (scanner != null) {
                        ScanSettings s = new ScanSettings.Builder()
                                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
                        scanner.startScan(null, s, bleCb);
                    }
                } catch (Exception ignored) {}
            }
        });
        try { Thread.sleep(2500); } catch (Exception ignored) {}
        handler.post(new Runnable() {
            public void run() {
                try { if (scanner != null) scanner.stopScan(bleCb); } catch (Exception ignored) {}
            }
        });

        handler.post(new Runnable() {
            public void run() {
                try {
                    holder[0] = dev.connectGatt(MainActivity.this, false, new BluetoothGattCallback() {
                        @Override
                        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
                            if (newState == 2) {
                                connected[0] = true;
                                try { g.discoverServices(); } catch (Exception ignored) {}
                            }
                        }

                        @Override
                        public void onServicesDiscovered(final BluetoothGatt g, int status) {
                            BluetoothGattService vs = g.getService(uuid16("fff0"));
                            addItem(diag, "{\"step\":\"services\",\"status\":" + status
                                    + ",\"fff0\":" + (vs != null)
                                    + ",\"count\":" + (g.getServices() == null ? -1 : g.getServices().size()) + "}");
                            if (vs == null) return;
                            BluetoothGattCharacteristic info = vs.getCharacteristic(uuid16("fff1"));
                            wch[0] = vs.getCharacteristic(uuid16("fff2"));
                            addItem(diag, "{\"step\":\"chars\",\"fff1\":" + (info != null)
                                    + ",\"fff2\":" + (wch[0] != null)
                                    + ",\"cccd\":" + (info != null && info.getDescriptor(CCCD) != null) + "}");
                            if (info != null) {
                                try {
                                    g.setCharacteristicNotification(info, true);
                                    BluetoothGattDescriptor d = info.getDescriptor(CCCD);
                                    if (d != null) {
                                        d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                                        g.writeDescriptor(d);
                                    }
                                } catch (Exception e) {
                                    addItem(diag, "{\"step\":\"notify\",\"err\":\"" + esc(e.toString()) + "\"}");
                                }
                            }
                        }

                        @Override
                        public void onDescriptorWrite(final BluetoothGatt g, BluetoothGattDescriptor d, int status) {
                            addItem(diag, "{\"step\":\"cccd\",\"status\":" + status + "}");
                            for (int i = 0; i < secs; i++) {
                                String spec = cmds[i % cmds.length];
                                final boolean withResp = spec.endsWith("!");
                                if (withResp) spec = spec.substring(0, spec.length() - 1);
                                final byte[] poll = hexToBytes(spec);
                                handler.postDelayed(new Runnable() {
                                    public void run() {
                                        BluetoothGattCharacteristic c = wch[0];
                                        if (c == null) return;
                                        try {
                                            c.setValue(poll);
                                            c.setWriteType(withResp
                                                    ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                                                    : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
                                            boolean r = g.writeCharacteristic(c);
                                            synchronized (frames) {
                                                if (!r) {
                                                    if (frames.length() > 0) frames.append(",");
                                                    frames.append("\"write_fail:").append(hex(poll)).append("\"");
                                                }
                                            }
                                        } catch (Exception ignored) {}
                                    }
                                }, (long) i * periodMs);
                            }
                        }

                        @Override
                        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
                            addItem(diag, "{\"step\":\"write\",\"status\":" + status
                                    + ",\"uuid\":\"" + c.getUuid().toString().substring(4, 8) + "\"}");
                        }

                        @Override
                        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
                            synchronized (frames) {
                                if (frames.length() > 0) frames.append(",");
                                frames.append("\"").append(hex(c.getValue())).append("\"");
                            }
                        }
                    });
                } catch (Exception e) {
                    addItem(diag, "{\"err\":\"" + esc(e.toString()) + "\"}");
                }
            }
        });

        try { Thread.sleep(secs * 1000L + 7000); } catch (Exception ignored) {}
        if (holder[0] != null) {
            try { holder[0].disconnect(); } catch (Exception ignored) {}
            try { holder[0].close(); } catch (Exception ignored) {}
        }
        try { Thread.sleep(1500); } catch (Exception ignored) {}
        return connected[0];
    }

    private String readVendorRetry(String mac, int secs, int periodMs, String cmdsParam) {
        StringBuilder frames = new StringBuilder();
        StringBuilder diag = new StringBuilder();
        final String[] cmds;
        if (cmdsParam == null || cmdsParam.trim().length() == 0) {
            cmds = new String[]{"02515103"};
        } else {
            String[] parts = cmdsParam.split("[;,|]");
            java.util.List<String> ok = new ArrayList<String>();
            for (String p : parts) {
                String s = p.replace(" ", "").trim();
                if (s.length() >= 4 && s.length() % 2 == 0) ok.add(s);
            }
            cmds = ok.isEmpty() ? new String[]{"02515103"} : ok.toArray(new String[0]);
        }
        boolean ok = false;
        int used = 0;
        for (int i = 1; i <= 3 && !ok; i++) {
            used = i;
            ok = vendorAttempt(mac, secs, periodMs, cmds, frames, diag);
        }
        StringBuilder out = new StringBuilder();
        out.append("{\"mac\":\"").append(mac)
           .append("\",\"connected\":").append(ok)
           .append(",\"attempts\":").append(used)
           .append(",\"cmds\":[");
        for (int i = 0; i < cmds.length; i++) {
            if (i > 0) out.append(",");
            out.append("\"").append(cmds[i]).append("\"");
        }
        out.append("],\"diag\":[");
        synchronized (diag) { out.append(diag.toString()); }
        out.append("],\"frames\":[");
        synchronized (frames) { out.append(frames.toString()); }
        out.append("]}");
        return out.toString();
    }

    // ---------- управление (FTMS Control Point 0x2AD9) ----------
    private String controlActions(String mac, String actionsParam, boolean confirm) {
        java.util.LinkedList<byte[]> queue = new java.util.LinkedList<byte[]>();
        StringBuilder parse = new StringBuilder();
        String[] parts = actionsParam == null ? new String[0] : actionsParam.split(",");
        for (String raw : parts) {
            String p = raw.trim();
            if (p.length() == 0) continue;
            try {
                if (p.equals("request")) { queue.add(new byte[]{0x00}); }
                else if (p.equals("start")) { queue.add(new byte[]{0x07}); }
                else if (p.equals("stop")) { queue.add(new byte[]{0x08, 0x01}); }
                else if (p.equals("reset")) { queue.add(new byte[]{0x01}); }
                else if (p.startsWith("speed:")) {
                    double v = Double.parseDouble(p.substring(6));
                    if (v < 1.0 || v > 20.0) {
                        return "{\"error\":\"speed вне диапазона 1.00–20.00 км/ч (из 0x2AD4)\",\"got\":" + v + "}";
                    }
                    int r = (int) Math.round(v * 100);
                    queue.add(new byte[]{0x02, (byte) (r & 0xFF), (byte) ((r >> 8) & 0xFF)});
                } else if (p.startsWith("incline:")) {
                    double v = Double.parseDouble(p.substring(8));
                    if (v < 0.0 || v > 15.0) {
                        return "{\"error\":\"incline вне диапазона 0–15 % (из 0x2AD5)\",\"got\":" + v + "}";
                    }
                    int r = (int) Math.round(v * 10);
                    queue.add(new byte[]{0x03, (byte) (r & 0xFF), (byte) ((r >> 8) & 0xFF)});
                } else {
                    return "{\"error\":\"неизвестное действие\",\"action\":\"" + esc(p) + "\"}";
                }
            } catch (Exception e) {
                return "{\"error\":\"разбор действия\",\"action\":\"" + esc(p) + "\"}";
            }
        }
        if (queue.isEmpty()) return "{\"error\":\"нет действий\"}";
        if (!confirm) {
            return "{\"error\":\"нужен confirm=1: команды двигают механизм\",\"actions\":" + queue.size() + "}";
        }

        final java.util.LinkedList<byte[]> q = queue;
        final StringBuilder log = new StringBuilder();
        final BluetoothGatt[] holder = new BluetoothGatt[1];
        final BluetoothGattCharacteristic[] wch = new BluetoothGattCharacteristic[1];
        final BluetoothDevice dev;
        try {
            dev = adapter.getRemoteDevice(mac);
        } catch (Exception e) {
            return "{\"error\":\"плохой mac\"}";
        }

        handler.post(new Runnable() {
            public void run() {
                try {
                    if (scanner != null) {
                        ScanSettings s = new ScanSettings.Builder()
                                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
                        scanner.startScan(null, s, bleCb);
                    }
                } catch (Exception ignored) {}
            }
        });
        try { Thread.sleep(2500); } catch (Exception ignored) {}
        handler.post(new Runnable() {
            public void run() {
                try { if (scanner != null) scanner.stopScan(bleCb); } catch (Exception ignored) {}
            }
        });

        final Runnable sendNext = new Runnable() {
            public void run() {
                BluetoothGatt g = holder[0];
                if (g == null) return;
                byte[] cmd;
                synchronized (q) { cmd = q.poll(); }
                if (cmd == null) return;
                try {
                    BluetoothGattCharacteristic c = wch[0];
                    if (c == null) return;
                    c.setValue(cmd);
                    c.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                    g.writeCharacteristic(c);
                    synchronized (log) {
                        if (log.length() > 0) log.append(",");
                        log.append("{\"tx\":\"").append(hex(cmd)).append("\"}");
                    }
                } catch (Exception e) {
                    synchronized (log) { addItem(log, "{\"tx_err\":\"" + esc(e.toString()) + "\"}"); }
                }
            }
        };

        handler.post(new Runnable() {
            public void run() {
                try {
                    holder[0] = dev.connectGatt(MainActivity.this, false, new BluetoothGattCallback() {
                        @Override
                        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
                            synchronized (log) { addItem(log, "{\"conn\":" + status + "/" + newState + "}"); }
                            if (newState == 2) {
                                try { g.discoverServices(); } catch (Exception ignored) {}
                            }
                        }

                        @Override
                        public void onServicesDiscovered(BluetoothGatt g, int status) {
                            BluetoothGattService ftms = g.getService(uuid16("1826"));
                            if (ftms == null) {
                                synchronized (log) { addItem(log, "{\"err\":\"нет FTMS\"}"); }
                                return;
                            }
                            BluetoothGattCharacteristic cp = ftms.getCharacteristic(uuid16("2ad9"));
                            if (cp == null) {
                                synchronized (log) { addItem(log, "{\"err\":\"нет 2AD9\"}"); }
                                return;
                            }
                            wch[0] = cp;
                            try {
                                g.setCharacteristicNotification(cp, true);
                                BluetoothGattDescriptor d = cp.getDescriptor(CCCD);
                                if (d != null) {
                                    d.setValue(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE);
                                    g.writeDescriptor(d);
                                }
                            } catch (Exception ignored) {}
                        }

                        @Override
                        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
                            synchronized (log) { addItem(log, "{\"cccd\":" + status + "}"); }
                            sendNext.run();
                        }

                        @Override
                        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
                            synchronized (log) { addItem(log, "{\"w\":" + status + "}"); }
                        }

                        @Override
                        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
                            byte[] v = c.getValue();
                            String h = hex(v);
                            synchronized (log) {
                                addItem(log, "{\"rx\":\"" + h + "\"" + (v != null && v.length >= 3 && (v[0] & 0xFF) == 0x80
                                        ? ",\"op\":" + (v[1] & 0xFF) + ",\"result\":" + (v[2] & 0xFF) : "") + "}");
                            }
                            handler.postDelayed(sendNext, 250);
                        }
                    });
                } catch (Exception e) {
                    synchronized (log) { addItem(log, "{\"err\":\"" + esc(e.toString()) + "\"}"); }
                }
            }
        });

        for (int i = 0; i < 14; i++) {
            try { Thread.sleep(1000); } catch (Exception ignored) {}
            synchronized (q) { if (q.isEmpty()) { /* продолжаем ждать последний ответ */ } }
        }
        if (holder[0] != null) {
            try { holder[0].disconnect(); } catch (Exception ignored) {}
            try { holder[0].close(); } catch (Exception ignored) {}
        }
        StringBuilder out = new StringBuilder();
        out.append("{\"mac\":\"").append(mac).append("\",\"log\":[");
        synchronized (log) { out.append(log.toString()); }
        out.append("]}");
        return out.toString();
    }

    // ---------- SPP (классический Bluetooth, RFCOMM) ----------
    private static final java.util.UUID SPP_UUID =
            java.util.UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    private String sppSend(String mac, String hexCmd, int secs, int forceCh) {
        final BluetoothDevice dev;
        try {
            dev = adapter.getRemoteDevice(mac);
        } catch (Exception e) {
            return "{\"error\":\"плохой mac\"}";
        }
        BluetoothSocket sock = null;
        StringBuilder rx = new StringBuilder();
        StringBuilder diag = new StringBuilder();
        try {
            if (dev.getBondState() != BluetoothDevice.BOND_BONDED) {
                try {
                    boolean started = dev.createBond();
                    addItem(diag, "{\"bond\":\"started=" + started + "\"}");
                    for (int i = 0; i < 20; i++) {
                        if (dev.getBondState() == BluetoothDevice.BOND_BONDED) break;
                        try { Thread.sleep(500); } catch (Exception ignored) {}
                    }
                    addItem(diag, "{\"bondState\":" + dev.getBondState() + "}");
                } catch (Exception e) {
                    addItem(diag, "{\"bond_err\":\"" + esc(e.toString()) + "\"}");
                }
            }

            String[] strategies = (forceCh > 0)
                    ? new String[]{"rfcomm" + forceCh}
                    : new String[]{"insecure", "secure", "rfcomm1", "rfcomm2", "rfcomm3", "rfcomm4",
                        "rfcomm5", "rfcomm6", "rfcomm7", "rfcomm8", "rfcomm9", "rfcomm10"};
            for (String st : strategies) {
                try {
                    if ("insecure".equals(st)) {
                        sock = dev.createInsecureRfcommSocketToServiceRecord(SPP_UUID);
                    } else if ("secure".equals(st)) {
                        sock = dev.createRfcommSocketToServiceRecord(SPP_UUID);
                    } else {
                        int ch = Integer.parseInt(st.substring(6));
                        java.lang.reflect.Method m = dev.getClass().getMethod("createRfcommSocket", int.class);
                        sock = (BluetoothSocket) m.invoke(dev, ch);
                    }
                    sock.connect();
                    addItem(diag, "{\"connect\":\"" + st + " ok\"}");
                    break;
                } catch (Exception e) {
                    addItem(diag, "{\"" + st + "\":\"" + esc(e.toString()) + "\"}");
                    try { if (sock != null) sock.close(); } catch (Exception ignored) {}
                    sock = null;
                }
            }
            if (sock == null) throw new java.io.IOException("ни одна стратегия не открыла сокет");

            java.io.OutputStream out = sock.getOutputStream();
            java.io.InputStream in = sock.getInputStream();
            byte[] cmd = hexToBytes(hexCmd);
            out.write(cmd);
            out.flush();
            addItem(diag, "{\"tx\":\"" + hex(cmd) + "\"}");
            // читаем ещё и то, что пришло сразу (приветствие канала)
            try { Thread.sleep(400); } catch (Exception ignored) {}

            long end = System.currentTimeMillis() + secs * 1000L;
            byte[] buf = new byte[512];
            while (System.currentTimeMillis() < end) {
                int avail = in.available();
                if (avail > 0) {
                    int n = in.read(buf);
                    if (n > 0) {
                        if (rx.length() > 0) rx.append(",");
                        byte[] part = new byte[n];
                        System.arraycopy(buf, 0, part, 0, n);
                        rx.append("\"").append(hex(part)).append("\"");
                    }
                } else {
                    try { Thread.sleep(100); } catch (Exception ignored) {}
                }
            }
        } catch (Exception e) {
            addItem(diag, "{\"err\":\"" + esc(e.toString()) + "\"}");
        } finally {
            try { if (sock != null) sock.close(); } catch (Exception ignored) {}
        }
        StringBuilder out = new StringBuilder();
        out.append("{\"mac\":\"").append(mac).append("\",\"diag\":[");
        synchronized (diag) { out.append(diag.toString()); }
        out.append("],\"rx\":[");
        synchronized (rx) { out.append(rx.toString()); }
        out.append("]}");
        return out.toString();
    }

    // ---------- сценарий как у milltender: init_user -> start -> speed + опрос ----------
    private String scenarioRun(String mac, int speedRaw, int inclineRaw, int secs) {
        final StringBuilder frames = new StringBuilder();
        final StringBuilder diag = new StringBuilder();
        final BluetoothGatt[] holder = new BluetoothGatt[1];
        final BluetoothGattCharacteristic[] wch = new BluetoothGattCharacteristic[1];
        final BluetoothDevice dev;
        try {
            dev = adapter.getRemoteDevice(mac);
        } catch (Exception e) {
            return "{\"error\":\"плохой mac\"}";
        }

        handler.post(new Runnable() {
            public void run() {
                try {
                    if (scanner != null) {
                        ScanSettings s = new ScanSettings.Builder()
                                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
                        scanner.startScan(null, s, bleCb);
                    }
                } catch (Exception ignored) {}
            }
        });
        try { Thread.sleep(2500); } catch (Exception ignored) {}
        handler.post(new Runnable() {
            public void run() {
                try { if (scanner != null) scanner.stopScan(bleCb); } catch (Exception ignored) {}
            }
        });

        handler.post(new Runnable() {
            public void run() {
                try {
                    holder[0] = dev.connectGatt(MainActivity.this, false, new BluetoothGattCallback() {
                        @Override
                        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
                            addItem(diag, "{\"conn\":\"" + status + "/" + newState + "\"}");
                            if (newState == 2) {
                                try { g.discoverServices(); } catch (Exception ignored) {}
                            }
                        }

                        @Override
                        public void onServicesDiscovered(BluetoothGatt g, int status) {
                            BluetoothGattService vs = g.getService(uuid16("fff0"));
                            if (vs == null) { addItem(diag, "{\"err\":\"нет fff0\"}"); return; }
                            BluetoothGattCharacteristic info = vs.getCharacteristic(uuid16("fff1"));
                            wch[0] = vs.getCharacteristic(uuid16("fff2"));
                            if (info == null || wch[0] == null) { addItem(diag, "{\"err\":\"нет характеристик\"}"); return; }
                            try {
                                g.setCharacteristicNotification(info, true);
                                BluetoothGattDescriptor d = info.getDescriptor(CCCD);
                                if (d != null) {
                                    d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                                    g.writeDescriptor(d);
                                }
                            } catch (Exception ignored) {}
                        }

                        @Override
                        public void onDescriptorWrite(final BluetoothGatt g, BluetoothGattDescriptor d, int status) {
                            addItem(diag, "{\"cccd\":" + status + "}");
                            final byte[] initUser = hexToBytes("530001006e2850aa");
                            final byte[] startTape = hexToBytes("53010000000000000000");
                            final byte[] setSpeed = new byte[]{0x53, 0x02, (byte) speedRaw, (byte) inclineRaw};
                            final byte[] poll = hexToBytes("51");

                            // 1) пользователь
                            handler.postDelayed(new Runnable() {
                                public void run() { writeFrame(g, wch[0], initUser, diag); }
                            }, 100);
                            // 2) старт сессии через 600 мс
                            handler.postDelayed(new Runnable() {
                                public void run() { writeFrame(g, wch[0], startTape, diag); }
                            }, 600);
                            // 3) скорость через 1600 мс
                            handler.postDelayed(new Runnable() {
                                public void run() { writeFrame(g, wch[0], setSpeed, diag); }
                            }, 1600);
                            // 4) опрос состояния каждые 500 мс на всё время
                            for (int i = 4; i < secs * 2; i++) {
                                handler.postDelayed(new Runnable() {
                                    public void run() { writeFrame(g, wch[0], poll, diag); }
                                }, i * 500L);
                            }
                        }

                        @Override
                        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
                            synchronized (frames) {
                                if (frames.length() > 0) frames.append(",");
                                frames.append("\"").append(hex(c.getValue())).append("\"");
                            }
                        }
                    });
                } catch (Exception e) {
                    addItem(diag, "{\"err\":\"" + esc(e.toString()) + "\"}");
                }
            }
        });

        try { Thread.sleep(secs * 1000L + 7000); } catch (Exception ignored) {}
        if (holder[0] != null) {
            try { holder[0].disconnect(); } catch (Exception ignored) {}
            try { holder[0].close(); } catch (Exception ignored) {}
        }
        StringBuilder out = new StringBuilder();
        out.append("{\"mac\":\"").append(mac).append("\",\"speed_raw\":").append(speedRaw)
           .append(",\"diag\":[");
        synchronized (diag) { out.append(diag.toString()); }
        out.append("],\"frames\":[");
        synchronized (frames) { out.append(frames.toString()); }
        out.append("]}");
        return out.toString();
    }

    private void writeFrame(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] payload, StringBuilder diag) {
        try {
            if (c == null) return;
            int x = 0;
            for (byte b : payload) x ^= b;
            byte[] framed = new byte[payload.length + 3];
            framed[0] = 0x02;
            System.arraycopy(payload, 0, framed, 1, payload.length);
            framed[payload.length + 1] = (byte) x;
            framed[payload.length + 2] = 0x03;
            c.setValue(framed);
            c.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
            g.writeCharacteristic(c);
            addItem(diag, "{\"tx\":\"" + hex(framed) + "\"}");
        } catch (Exception e) {
            addItem(diag, "{\"tx_err\":\"" + esc(e.toString()) + "\"}");
        }
    }

    // ---------- журнал приложения (CHG-6) ----------
    private static final String LOG_DIR = "/sdcard/ble_rssi/logs";
    private final java.util.ArrayDeque<String> logBuf = new java.util.ArrayDeque<String>();
    private volatile String lastError = "";

    private void log(String tag, String msg) {
        String ts = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US)
                .format(new java.util.Date());
        String line = ts + " [" + tag + "] " + msg;
        synchronized (logBuf) {
            logBuf.addLast(line);
            while (logBuf.size() > 600) logBuf.removeFirst();
        }
        try {
            java.io.File dir = new java.io.File(LOG_DIR);
            if (!dir.exists()) dir.mkdirs();
            String fname = "app-" + new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                    .format(new java.util.Date()) + ".log";
            java.io.FileOutputStream o = new java.io.FileOutputStream(new java.io.File(dir, fname), true);
            o.write((line + "\n").getBytes("UTF-8"));
            o.flush();
            o.close();
        } catch (Exception e) {
            lastError = "log_write: " + e;
        }
    }

    private String appLogJson(int tail) {
        StringBuilder sb = new StringBuilder("{\"lines\":[");
        java.util.List<String> all = new java.util.ArrayList<String>();
        synchronized (logBuf) {
            all.addAll(logBuf);
        }
        int from = Math.max(0, all.size() - tail);
        for (int i = from; i < all.size(); i++) {
            if (i > from) sb.append(",");
            sb.append("\"").append(esc(all.get(i))).append("\"");
        }
        sb.append("],\"files\":[");
        try {
            java.io.File dir = new java.io.File(LOG_DIR);
            java.io.File[] fs = dir.listFiles();
            boolean first = true;
            if (fs != null) {
                for (java.io.File f : fs) {
                    if (!first) sb.append(",");
                    first = false;
                    sb.append("{\"name\":\"").append(esc(f.getName()))
                      .append("\",\"size\":").append(f.length()).append("}");
                }
            }
        } catch (Exception ignored) {}
        sb.append("],\"last_error\":\"").append(esc(lastError)).append("\"}");
        return sb.toString();
    }

    private String appLogFile(String name) {
        try {
            if (name.contains("/") || name.contains("..")) return "{\"error\":\"плохое имя\"}";
            java.io.File f = new java.io.File(LOG_DIR, name);
            if (!f.exists()) return "{\"error\":\"нет файла\"}";
            byte[] b = new byte[(int) f.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n <= 0) break;
                off += n;
            }
            in.close();
            return "{\"name\":\"" + esc(name) + "\",\"text\":\""
                    + esc(new String(b, 0, off, "UTF-8")) + "\"}";
        } catch (Exception e) {
            return "{\"error\":\"" + esc(e.toString()) + "\"}";
        }
    }

    // ---------- интерфейс (CHG-5) ----------
    private LinearLayout paneNow, paneHist, histBox, sessionBox;
    private LinearLayout statusBox, statusBtns;
    private View scrollDev, histScroll;
    private TextView btnNow, btnHist, btnDev, btnRec, btnBack, btnSwitch;
    private TextView btnBt, btnRescan, btnChoose;
    private TextView btnChSpeed, btnChIncl, btnChPace;
    private TextView cellTime, cellDist, cellIncl, cellKcal, cellHr, cellAvg;
    private TextView tvDetail, tvSummary;
    private TextView tvSpeed, tvUnit, tvStats, tvStatus, tvSession;
    private ChartView chart, chartS;
    private final float[] liveSeries = new float[1800];
    private final float[] liveInclSeries = new float[1800];
    private final float[] livePaceSeries = new float[1800];
    private int liveLen = 0;
    private int chartMode = 0; // 0 скорость, 1 наклон, 2 темп
    private volatile int recLastHr = 0;
    private volatile int recStartDist = -1;
    private volatile int recStartElapsed = -1;
    private volatile int recStartKcal = -1;
    private long lastNotifTick = 0;

    private TextView cellView() {
        TextView t = new TextView(this);
        t.setTextColor(0xFFD7E4F0);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        t.setPadding(10, 8, 10, 8);
        t.setBackgroundColor(0xFF161D24);
        return t;
    }

    private LinearLayout.LayoutParams cellLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(3, 3, 3, 3);
        return lp;
    }

    private void setCell(TextView tv, String value, String caption) {
        if (tv == null) return;
        tv.setText(value + "\n" + caption);
    }

    private TextView tabButton(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(0xFFD7E4F0);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        t.setPadding(16, 12, 16, 12);
        t.setBackgroundColor(0xFF1B232C);
        return t;
    }

    private void showPane(int i) {
        if (paneNow != null) paneNow.setVisibility(i == 0 ? View.VISIBLE : View.GONE);
        if (paneHist != null) paneHist.setVisibility(i == 1 ? View.VISIBLE : View.GONE);
        if (scrollDev != null) scrollDev.setVisibility(i == 2 ? View.VISIBLE : View.GONE);
        int bg = 0xFF1B232C, on = 0xFF2C6E49;
        if (btnNow != null) btnNow.setBackgroundColor(i == 0 ? on : bg);
        if (btnHist != null) btnHist.setBackgroundColor(i == 1 ? on : bg);
        if (btnDev != null) btnDev.setBackgroundColor(i == 2 ? on : bg);
    }

    private final Runnable uiTick = new Runnable() {
        public void run() {
            try {
                long ageMs = recLastTs == 0 ? -1 : (System.currentTimeMillis() - recLastTs);
                long ageS = ageMs < 0 ? -1 : ageMs / 1000;
                boolean btOn = false;
                try { btOn = adapter != null && adapter.isEnabled(); } catch (Exception ignored) {}
                int trainSecNow = (recStartElapsed >= 0 && recLastElapsed >= recStartElapsed)
                        ? (recLastElapsed - recStartElapsed) : 0;

                // ---- полоса статуса ----
                String st;
                String detail = "";
                int color;
                boolean problem = false;

                if (!btOn) {
                    st = "⚠ Bluetooth выключен";
                    detail = "Без Bluetooth дорожку не найти. Включи его — поиск начнётся сразу.";
                    color = 0xFFFFA726;
                    problem = true;
                } else if (!recRunning) {
                    st = "○ запись остановлена";
                    detail = "Нажми «Начать запись», чтобы вести тренировку.";
                    color = 0xFF7A8B9A;
                } else if (recOut == null) {
                    st = "● подключено · жду движения полотна";
                    detail = "Дорожка на связи. Нажми START на консоли — запись начнётся сама.";
                    color = 0xFF35D07F;
                } else if (ageS > 10) {
                    st = "⚠ данные не идут " + ageS + " с";
                    detail = "Связь с дорожкой есть, но пакеты не приходят. Проверь, что полотно не остановлено, или нажми «Искать заново».";
                    color = 0xFFFF5252;
                    problem = true;
                } else {
                    st = String.format(java.util.Locale.US,
                            "● данные идут · %.1f км/ч · %d:%02d",
                            recLastSpeed, trainSecNow / 60, trainSecNow % 60);
                    color = 0xFF35D07F;
                }
                if (tvStatus != null) {
                    tvStatus.setText(st);
                    tvStatus.setTextColor(color);
                }
                if (tvDetail != null) {
                    tvDetail.setText(detail);
                    tvDetail.setVisibility(detail.length() > 0 ? View.VISIBLE : View.GONE);
                }
                if (statusBtns != null) {
                    statusBtns.setVisibility(problem ? View.VISIBLE : View.GONE);
                }
                if (btnBt != null) {
                    btnBt.setVisibility(!btOn ? View.VISIBLE : View.GONE);
                }
                if (btnRescan != null) {
                    btnRescan.setVisibility(btOn && problem ? View.VISIBLE : View.GONE);
                }
                if (btnChoose != null) {
                    btnChoose.setVisibility(btOn ? View.VISIBLE : View.GONE);
                }

                // ---- главная цифра и сетка ----
                if (tvSpeed != null) {
                    tvSpeed.setText(String.format(java.util.Locale.US, "%.1f", recLastSpeed));
                    tvSpeed.setTextColor(recLastSpeed > 0 ? 0xFF35D07F : 0xFF5A6B7A);
                }
                int mins = recLastElapsed / 60, secs = recLastElapsed % 60;
                int trainSec = trainSecNow;
                setCell(cellTime, String.format(java.util.Locale.US, "%d:%02d", trainSec / 60, trainSec % 60), "время");
                double distKm = (recStartDist >= 0 && recLastDist >= recStartDist)
                        ? (recLastDist - recStartDist) / 1000.0 : 0;
                setCell(cellDist, String.format(java.util.Locale.US, "%.2f", distKm), "км за тренировку");
                setCell(cellIncl, String.format(java.util.Locale.US, "%.1f", recLastIncl), "наклон, %");
                setCell(cellKcal, String.valueOf((recStartKcal >= 0 && recLastKcal >= recStartKcal)
                        ? recLastKcal - recStartKcal : 0), "ккал");
                setCell(cellHr, recLastHr > 0 ? String.valueOf(recLastHr) : "—", "пульс");
                double avg = trainSec > 0 && recStartDist >= 0 && recLastDist >= recStartDist
                        ? ((recLastDist - recStartDist) / 1000.0) / (trainSec / 3600.0) : 0;
                setCell(cellAvg, String.format(java.util.Locale.US, "%.1f", avg), "средняя");

                if (btnRec != null) btnRec.setText(recRunning ? "Пауза записи" : "Начать запись");

                // ---- серии графика ----
                if (recRunning) {
                    double pace = recLastSpeed > 0 ? 60.0 / recLastSpeed : 0;
                    if (liveLen < liveSeries.length) {
                        liveSeries[liveLen] = (float) recLastSpeed;
                        liveInclSeries[liveLen] = (float) recLastIncl;
                        livePaceSeries[liveLen] = (float) pace;
                        liveLen++;
                    } else {
                        System.arraycopy(liveSeries, 1, liveSeries, 0, liveSeries.length - 1);
                        System.arraycopy(liveInclSeries, 1, liveInclSeries, 0, liveInclSeries.length - 1);
                        System.arraycopy(livePaceSeries, 1, livePaceSeries, 0, livePaceSeries.length - 1);
                        liveSeries[liveSeries.length - 1] = (float) recLastSpeed;
                        liveInclSeries[liveInclSeries.length - 1] = (float) recLastIncl;
                        livePaceSeries[livePaceSeries.length - 1] = (float) pace;
                    }
                }
                float[] src;
                String unit, cap;
                if (chartMode == 0) { src = liveSeries; unit = "км/ч"; cap = "скорость, км/ч"; }
                else if (chartMode == 1) { src = liveInclSeries; unit = "%"; cap = "наклон, %"; }
                else { src = livePaceSeries; unit = "мин/км"; cap = "темп, мин/км"; }
                float[] arr = new float[liveLen];
                System.arraycopy(src, 0, arr, 0, liveLen);
                if (chart != null) chart.setData(arr, cap, unit);

                if (tvSummary != null) {
                    float mx = 0, sum = 0;
                    int cnt = 0;
                    for (int i = 0; i < liveLen; i++) {
                        float v = src[i];
                        if (chartMode == 2 && v <= 0) continue;
                        if (v > mx) mx = v;
                        sum += v;
                        cnt++;
                    }
                    if (cnt > 0) {
                        tvSummary.setText(String.format(java.util.Locale.US,
                                "ср. %.1f · макс %.1f %s", sum / cnt, mx, unit));
                    } else {
                        tvSummary.setText("");
                    }
                    int bg = 0xFF1B232C, on = 0xFF2C6E49;
                    if (btnChSpeed != null) btnChSpeed.setBackgroundColor(chartMode == 0 ? on : bg);
                    if (btnChIncl != null) btnChIncl.setBackgroundColor(chartMode == 1 ? on : bg);
                    if (btnChPace != null) btnChPace.setBackgroundColor(chartMode == 2 ? on : bg);
                }

                if (recRunning) {
                    long nowS = System.currentTimeMillis() / 5000;
                    if (nowS != lastNotifTick) {
                        lastNotifTick = nowS;
                        KeepAliveService.update(MainActivity.this, st);
                    }
                }
            } catch (Exception ignored) {}
            handler.postDelayed(this, 1000);
        }
    };

    private String summarize(java.io.File f) {
        String first = null, last = null;
        try {
            java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"));
            String line;
            boolean header = true;
            while ((line = br.readLine()) != null) {
                if (header) { header = false; continue; }
                if (line.trim().length() == 0) continue;
                if (first == null) first = line;
                last = line;
            }
            br.close();
        } catch (Exception e) {
            return "ошибка чтения";
        }
        if (first == null || last == null) return "пусто";
        try {
            String[] a = first.split(";");
            String[] b = last.split(";");
            int e0 = Integer.parseInt(a[1]);
            int e1 = Integer.parseInt(b[1]);
            int d0 = Integer.parseInt(a[4]);
            int d1 = Integer.parseInt(b[4]);
            int dur = Math.max(0, e1 - e0);
            int dist = Math.max(0, d1 - d0);
            double avg = dur > 0 ? (dist / 1000.0) / (dur / 3600.0) : 0;
            return String.format(java.util.Locale.US, "%d:%02d · %.2f км · ср. %.1f км/ч",
                    dur / 60, dur % 60, dist / 1000.0, avg);
        } catch (Exception e) {
            return "разбор не удался";
        }
    }

    private void refreshHistory() {
        if (histBox == null) return;
        histBox.removeAllViews();
        final java.io.File dir = new java.io.File("/sdcard/ble_rssi/sessions");
        new Thread(new Runnable() {
            public void run() {
                final java.util.List<java.io.File> files = new java.util.ArrayList<java.io.File>();
                final java.util.List<String> sums = new java.util.ArrayList<String>();
                try {
                    java.io.File[] fs = dir.listFiles();
                    if (fs != null) {
                        java.util.Arrays.sort(fs, new java.util.Comparator<java.io.File>() {
                            public int compare(java.io.File a, java.io.File b) {
                                return Long.compare(b.lastModified(), a.lastModified());
                            }
                        });
                        for (java.io.File f : fs) {
                            if (!f.getName().endsWith(".csv")) continue;
                            files.add(f);
                            sums.add(summarize(f));
                        }
                    }
                } catch (Exception ignored) {}
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (files.isEmpty()) {
                            TextView t = new TextView(MainActivity.this);
                            t.setText("Пока нет тренировок");
                            t.setTextColor(0xFF7A8B9A);
                            t.setPadding(0, 20, 0, 0);
                            histBox.addView(t);
                            return;
                        }
                        for (int i = 0; i < files.size(); i++) {
                            final java.io.File f = files.get(i);
                            TextView row = new TextView(MainActivity.this);
                            row.setText(f.getName().replace(".csv", "") + "\n" + sums.get(i));
                            row.setTextColor(0xFFD7E4F0);
                            row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                            row.setPadding(12, 18, 12, 18);
                            row.setBackgroundColor(0xFF161D24);
                            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                                    LinearLayout.LayoutParams.MATCH_PARENT,
                                    LinearLayout.LayoutParams.WRAP_CONTENT);
                            lp.bottomMargin = 8;
                            row.setLayoutParams(lp);
                            row.setOnClickListener(new View.OnClickListener() {
                                public void onClick(View v) { openSession(f); }
                            });
                            histBox.addView(row);
                        }
                    }
                });
            }
        }).start();
    }

    private void openSession(final java.io.File f) {
        new Thread(new Runnable() {
            public void run() {
                final java.util.List<Float> vals = new java.util.ArrayList<Float>();
                String summary = summarize(f);
                int maxDist = 0, firstDist = -1;
                try {
                    java.io.BufferedReader br = new java.io.BufferedReader(
                            new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"));
                    String line;
                    boolean header = true;
                    while ((line = br.readLine()) != null) {
                        if (header) { header = false; continue; }
                        String[] p = line.split(";");
                        if (p.length < 5) continue;
                        float sp = Float.parseFloat(p[2]);
                        vals.add(sp);
                        int d = Integer.parseInt(p[4]);
                        if (firstDist < 0) firstDist = d;
                        maxDist = d;
                    }
                    br.close();
                } catch (Exception ignored) {}
                final float[] arr = new float[vals.size()];
                for (int i = 0; i < arr.length; i++) arr[i] = vals.get(i);
                final int dist = (firstDist < 0) ? 0 : maxDist - firstDist;
                runOnUiThread(new Runnable() {
                    public void run() {
                        tvSession.setText(f.getName().replace(".csv", "") + "\n" + summary
                                + (dist > 0 ? "\nдистанция " + String.format(java.util.Locale.US, "%.2f", dist / 1000.0) + " км" : ""));
                        chartS.setData(arr, "скорость по времени", "км/ч");
                        histScroll.setVisibility(View.GONE);
                        sessionBox.setVisibility(View.VISIBLE);
                    }
                });
            }
        }).start();
    }

    // ---------- логгер тренировок (CHG-4) ----------
    private volatile boolean recRunning = false;
    private volatile boolean autoMode = false;
    private volatile int recGen = 0;
    private volatile long idleSince = 0;
    private static final long AUTO_STOP_MS = 30000;
    private volatile String recFile = "";
    private volatile String recStatus = "off";
    private volatile long recLines = 0;
    private volatile long recLastTs = 0;
    private volatile double recLastSpeed = 0, recLastIncl = 0;
    private volatile int recLastDist = 0, recLastKcal = 0, recLastElapsed = 0;
    private java.io.FileOutputStream recOut = null;

    private String recStateJson() {
        return "{\"recording\":" + recRunning
                + ",\"auto\":" + autoMode
                + ",\"file\":\"" + esc(recFile) + "\""
                + ",\"status\":\"" + esc(recStatus) + "\""
                + ",\"lines\":" + recLines
                + ",\"last_age_s\":" + (recLastTs == 0 ? -1 : (System.currentTimeMillis() - recLastTs) / 1000)
                + ",\"speed_kmh\":" + recLastSpeed
                + ",\"incline_pct\":" + recLastIncl
                + ",\"distance_m\":" + recLastDist
                + ",\"kcal\":" + recLastKcal
                + ",\"elapsed_s\":" + recLastElapsed + "}";
    }

    private void recOpenFile() {
        try {
            String ts = new java.text.SimpleDateFormat("yyyy-MM-dd_HHmm", java.util.Locale.US)
                    .format(new java.util.Date());
            java.io.File dir = new java.io.File("/sdcard/ble_rssi/sessions");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, ts + ".csv");
            boolean fresh = !f.exists() || f.length() == 0;
            recOut = new java.io.FileOutputStream(f, true);
            recFile = f.getName();
            recStartDist = -1;
            recStartElapsed = -1;
            recStartKcal = -1;
            log("REC", "файл открыт: " + recFile + (fresh ? " (новый)" : " (продолжение)"));
            if (fresh) {
                recOut.write("ts_iso;elapsed_s;speed_kmh;incline_pct;distance_m;kcal;hr;state\n".getBytes("UTF-8"));
                recOut.flush();
            }
        } catch (Exception e) {
            recStatus = "file_error: " + e;
            log("REC", "ошибка открытия файла: " + e);
            recOut = null;
        }
    }

    private void recWrite(byte[] data) {
        if (data == null || data.length < 19) return;
        try {
            double speed = ((data[2] & 0xFF) | ((data[3] & 0xFF) << 8)) / 100.0;

            // авто-режим: открываем файл при движении, закрываем при простое
            if (autoMode) {
                if (speed > 0) {
                    if (recOut == null) { recOpenFile(); log("REC", "авто-старт: полотно поехало"); }
                    idleSince = 0;
                } else {
                    if (idleSince == 0) idleSince = System.currentTimeMillis();
                    if (recOut != null && System.currentTimeMillis() - idleSince > AUTO_STOP_MS) {
                        try { recOut.close(); } catch (Exception ignored) {}
                        recOut = null;
                        recStatus = "auto_stopped: простой";
                        log("REC", "авто-стоп: полотно стоит 30 с, файл закрыт");
                    }
                }
            }
            if (recOut == null) return;
            int dist = (data[4] & 0xFF) | ((data[5] & 0xFF) << 8) | ((data[6] & 0xFF) << 16);
            double incl = (short) ((data[7] & 0xFF) | ((data[8] & 0xFF) << 8)) / 10.0;
            int kcal = (data[11] & 0xFF) | ((data[12] & 0xFF) << 8);
            int hr = data[16] & 0xFF;
            int elapsed = (data[17] & 0xFF) | ((data[18] & 0xFF) << 8);
            String tsIso = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
                    .format(new java.util.Date());
            int state = speed > 0 ? 3 : 0;
            String line = tsIso + ";" + elapsed + ";" + String.format(java.util.Locale.US, "%.2f", speed)
                    + ";" + String.format(java.util.Locale.US, "%.1f", incl) + ";" + dist
                    + ";" + (kcal == 65535 ? "" : String.valueOf(kcal))
                    + ";" + (hr == 0 ? "" : String.valueOf(hr))
                    + ";" + state + "\n";
            recOut.write(line.getBytes("UTF-8"));
            recOut.flush();
            recLines++;
            recLastTs = System.currentTimeMillis();
            recLastSpeed = speed;
            recLastIncl = incl;
            recLastDist = dist;
            if (recOut != null && recStartDist < 0) recStartDist = dist;
            if (recOut != null && recStartElapsed < 0) recStartElapsed = elapsed;
            if (recOut != null && recStartKcal < 0 && kcal != 65535) recStartKcal = kcal;
            recLastKcal = kcal == 65535 ? 0 : kcal;
            recLastElapsed = elapsed;
            recLastHr = (hr == 0 || hr == 255) ? 0 : hr;
        } catch (Exception e) {
            recStatus = "write_error: " + e;
            log("REC", "ошибка записи строки: " + e);
        }
    }

    private String recStart(String mac, boolean auto) {
        if (recRunning) return "{\"error\":\"уже идёт запись\",\"file\":\"" + esc(recFile) + "\"}";
        log("REC", "старт записи: mac=" + mac + " auto=" + auto);
        KeepAliveService.start(this, "● запись · ожидаю данные");
        recRunning = true;
        autoMode = auto;
        recStatus = auto ? "auto: жду движения" : "starting";
        recLines = 0;
        idleSince = 0;
        if (!auto) recOpenFile();
        final String m = mac;
        final int gen = ++recGen;
        Thread t = new Thread(new Runnable() {
            public void run() { recLoop(m, gen); }
        });
        t.setDaemon(true);
        t.start();
        return "{\"status\":\"starting\",\"auto\":" + auto + ",\"file\":\"" + esc(recFile) + "\"}";
    }

    private void recLoop(String mac, int gen) {
        while (recRunning && gen == recGen) {
            BluetoothGatt g = null;
            try {
                final BluetoothDevice dev = adapter.getRemoteDevice(mac);
                handler.post(new Runnable() {
                    public void run() {
                        try {
                            if (scanner != null) {
                                ScanSettings s = new ScanSettings.Builder()
                                        .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
                                scanner.startScan(null, s, bleCb);
                            }
                        } catch (Exception ignored) {}
                    }
                });
                try { Thread.sleep(2500); } catch (Exception ignored) {}
                handler.post(new Runnable() {
                    public void run() {
                        try { if (scanner != null) scanner.stopScan(bleCb); } catch (Exception ignored) {}
                    }
                });

                final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                final BluetoothGatt[] h = new BluetoothGatt[1];
                handler.post(new Runnable() {
                    public void run() {
                        try {
                            h[0] = dev.connectGatt(MainActivity.this, false, new BluetoothGattCallback() {
                                @Override
                                public void onConnectionStateChange(BluetoothGatt gg, int status, int newState) {
                                    log("GATT", "connect status=" + status + " state=" + newState);
                                    if (newState == 2) {
                                        recStatus = "connected";
                                        try { gg.discoverServices(); } catch (Exception ignored) {}
                                    } else if (newState == 0) {
                                        recStatus = "disconnected";
                                        if (autoMode && recOut != null) {
                                            try { recOut.close(); } catch (Exception ignored) {}
                                            recOut = null;
                                            recStatus = "auto: связь потеряна, файл закрыт";
                                        }
                                        latch.countDown();
                                    }
                                }

                                @Override
                                public void onServicesDiscovered(BluetoothGatt gg, int status) {
                                    log("GATT", "services discovered, status=" + status);
                                    BluetoothGattService ftms = gg.getService(uuid16("1826"));
                                    if (ftms == null) { recStatus = "нет FTMS"; log("GATT", "сервис 1826 не найден"); return; }
                                    for (String u : new String[]{"2acd", "2ada", "2ad3"}) {
                                        BluetoothGattCharacteristic ch = ftms.getCharacteristic(uuid16(u));
                                        if (ch == null) continue;
                                        if ((ch.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0) continue;
                                        gg.setCharacteristicNotification(ch, true);
                                        BluetoothGattDescriptor d = ch.getDescriptor(CCCD);
                                        if (d != null) {
                                            d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                                            gg.writeDescriptor(d);
                                        }
                                    }
                                    recStatus = "recording";
                                }

                                @Override
                                public void onCharacteristicChanged(BluetoothGatt gg, BluetoothGattCharacteristic c) {
                                    if (gen != recGen) return; // старая сессия — не пишем
                                    if ("2acd".equals(c.getUuid().toString().substring(4, 8))) {
                                        recWrite(c.getValue());
                                    }
                                }
                            });
                        } catch (Exception e) {
                            recStatus = "connect_error: " + e;
                            latch.countDown();
                        }
                    }
                });
                latch.await(3, java.util.concurrent.TimeUnit.HOURS);
                g = h[0];
            } catch (Exception e) {
                recStatus = "loop_error: " + e;
            } finally {
                if (g != null) {
                    try { g.disconnect(); } catch (Exception ignored) {}
                    try { g.close(); } catch (Exception ignored) {}
                }
            }
            try { Thread.sleep(3000); } catch (Exception ignored) {}
        }
    }

    private String recStop() {
        log("REC", "остановка записи, строк=" + recLines + ", файл=" + recFile);
        KeepAliveService.stop(this);
        recGen++;
        recRunning = false;
        autoMode = false;
        recStatus = "stopped";
        try { if (recOut != null) recOut.close(); } catch (Exception ignored) {}
        recOut = null;
        recFile = "";
        return recStateJson();
    }

    private String logList() {
        StringBuilder sb = new StringBuilder("{\"files\":[");
        try {
            java.io.File dir = new java.io.File("/sdcard/ble_rssi/sessions");
            java.io.File[] fs = dir.listFiles();
            boolean first = true;
            if (fs != null) {
                java.util.Arrays.sort(fs, new java.util.Comparator<java.io.File>() {
                    public int compare(java.io.File a, java.io.File b) {
                        return Long.compare(b.lastModified(), a.lastModified());
                    }
                });
                for (java.io.File f : fs) {
                    if (!f.getName().endsWith(".csv")) continue;
                    if (!first) sb.append(",");
                    first = false;
                    sb.append("{\"name\":\"").append(esc(f.getName()))
                      .append("\",\"size\":").append(f.length())
                      .append(",\"mtime\":").append(f.lastModified()).append("}");
                }
            }
        } catch (Exception e) {
            sb.append("],\"error\":\"").append(esc(e.toString())).append("\"}");
            return sb.toString();
        }
        sb.append("]}");
        return sb.toString();
    }

    private String logRead(String name) {
        try {
            if (name.contains("/") || name.contains("..")) return "{\"error\":\"плохое имя\"}";
            java.io.File f = new java.io.File("/sdcard/ble_rssi/sessions", name);
            if (!f.exists()) return "{\"error\":\"нет файла\"}";
            byte[] b = new byte[(int) f.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n <= 0) break;
                off += n;
            }
            in.close();
            String body = new String(b, 0, off, "UTF-8");
            return "{\"name\":\"" + esc(name) + "\",\"csv\":\"" + esc(body) + "\"}";
        } catch (Exception e) {
            return "{\"error\":\"" + esc(e.toString()) + "\"}";
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            public void uncaughtException(Thread t, Throwable e) {
                try {
                    log("CRASH", t.getName() + ": " + android.util.Log.getStackTraceString(e));
                } catch (Exception ignored) {}
            }
        });
        log("APP", "старт приложения");
        askPermissions();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(20, 16, 20, 16);
        root.setBackgroundColor(0xFF101418);

        // ---- шапка с вкладками ----
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        header = new TextView(this);
        header.setText("Дорожка T55");
        header.setTextColor(0xFFFFFFFF);
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        top.addView(header, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        btnNow = tabButton("Тренировка");
        btnHist = tabButton("История");
        btnDev = tabButton("BT");
        top.addView(btnNow);
        top.addView(btnHist);
        root.addView(top);

        // ---- контейнер экранов ----
        android.widget.FrameLayout content = new android.widget.FrameLayout(this);
        root.addView(content, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // экран «Тренировка» — единый дашборд
        paneNow = new LinearLayout(this);
        paneNow.setOrientation(LinearLayout.VERTICAL);

        // 1. полоса статуса (разворачивается при проблеме)
        statusBox = new LinearLayout(this);
        statusBox.setOrientation(LinearLayout.VERTICAL);
        statusBox.setBackgroundColor(0xFF151B22);
        statusBox.setPadding(14, 10, 14, 10);

        tvStatus = new TextView(this);
        tvStatus.setTextColor(0xFF7A8B9A);
        tvStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        statusBox.addView(tvStatus);

        tvDetail = new TextView(this);
        tvDetail.setTextColor(0xFF9FB3C8);
        tvDetail.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tvDetail.setPadding(0, 6, 0, 0);
        tvDetail.setVisibility(View.GONE);
        statusBox.addView(tvDetail);

        statusBtns = new LinearLayout(this);
        statusBtns.setOrientation(LinearLayout.HORIZONTAL);
        statusBtns.setPadding(0, 8, 0, 0);
        statusBtns.setVisibility(View.GONE);
        btnBt = tabButton("Включить Bluetooth");
        btnRescan = tabButton("Искать заново");
        btnChoose = tabButton("Выбрать дорожку");
        statusBtns.addView(btnBt);
        statusBtns.addView(btnRescan);
        statusBtns.addView(btnChoose);
        statusBox.addView(statusBtns);
        paneNow.addView(statusBox);

        // 2. главная цифра
        LinearLayout speedRow = new LinearLayout(this);
        speedRow.setOrientation(LinearLayout.HORIZONTAL);
        speedRow.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM);
        speedRow.setPadding(0, 10, 0, 4);

        tvSpeed = new TextView(this);
        tvSpeed.setText("—");
        tvSpeed.setTextColor(0xFF35D07F);
        tvSpeed.setTextSize(TypedValue.COMPLEX_UNIT_SP, 68);
        speedRow.addView(tvSpeed);

        tvUnit = new TextView(this);
        tvUnit.setText(" км/ч");
        tvUnit.setTextColor(0xFF7A8B9A);
        tvUnit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        tvUnit.setPadding(4, 0, 0, 14);
        speedRow.addView(tvUnit);
        paneNow.addView(speedRow);

        // 3. сетка показателей
        LinearLayout grid1 = new LinearLayout(this);
        grid1.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout grid2 = new LinearLayout(this);
        grid2.setOrientation(LinearLayout.HORIZONTAL);

        cellTime = cellView();
        cellDist = cellView();
        cellIncl = cellView();
        cellKcal = cellView();
        cellHr = cellView();
        cellAvg = cellView();
        grid1.addView(cellTime, cellLp());
        grid1.addView(cellDist, cellLp());
        grid1.addView(cellIncl, cellLp());
        grid2.addView(cellKcal, cellLp());
        grid2.addView(cellHr, cellLp());
        grid2.addView(cellAvg, cellLp());
        paneNow.addView(grid1);
        paneNow.addView(grid2);

        // 4. график
        chart = new ChartView(this);
        paneNow.addView(chart, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // 5. переключатель графика
        LinearLayout chartTabs = new LinearLayout(this);
        chartTabs.setOrientation(LinearLayout.HORIZONTAL);
        chartTabs.setGravity(Gravity.CENTER_VERTICAL);
        btnChSpeed = tabButton("скорость");
        btnChIncl = tabButton("наклон");
        btnChPace = tabButton("темп");
        chartTabs.addView(btnChSpeed);
        chartTabs.addView(btnChIncl);
        chartTabs.addView(btnChPace);
        tvSummary = new TextView(this);
        tvSummary.setTextColor(0xFF9FB3C8);
        tvSummary.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvSummary.setGravity(Gravity.END);
        chartTabs.addView(tvSummary, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        paneNow.addView(chartTabs);

        // 6. кнопки
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        btnRec = tabButton("Пауза записи");
        actions.addView(btnRec, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        btnSwitch = tabButton("Сменить дорожку");
        actions.addView(btnSwitch, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        paneNow.addView(actions);
        content.addView(paneNow);

        // экран «История»
        paneHist = new LinearLayout(this);
        paneHist.setOrientation(LinearLayout.VERTICAL);

        histBox = new LinearLayout(this);
        histBox.setOrientation(LinearLayout.VERTICAL);
        ScrollView histScrollV = new ScrollView(this);
        histScrollV.addView(histBox);
        histScroll = histScrollV;
        paneHist.addView(histScrollV, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        sessionBox = new LinearLayout(this);
        sessionBox.setOrientation(LinearLayout.VERTICAL);
        sessionBox.setVisibility(View.GONE);
        tvSession = new TextView(this);
        tvSession.setTextColor(0xFFD7E4F0);
        tvSession.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        sessionBox.addView(tvSession);
        chartS = new ChartView(this);
        sessionBox.addView(chartS, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        btnBack = tabButton("← к списку");
        sessionBox.addView(btnBack);
        paneHist.addView(sessionBox, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        content.addView(paneHist);

        // экран «BT» (сканер + выбор дорожки)
        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(listBox);
        scrollDev = scroll;
        content.addView(scroll);

        // ---- подвал ----
        tvStatus = new TextView(this);
        tvStatus.setTextColor(0xFF7A8B9A);
        tvStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tvStatus.setPadding(0, 0, 0, 10);
        tvStatus.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    if (adapter != null && !adapter.isEnabled()) adapter.enable();
                } catch (Exception ignored) {}
            }
        });
        paneNow.addView(tvStatus, 0);

        setContentView(root);

        btnNow.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showPane(0); }
        });
        btnHist.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showPane(1); refreshHistory(); }
        });
        btnDev.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showPane(2); }
        });
        btnSwitch.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showPane(2); }
        });
        btnBt.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                try { if (adapter != null) adapter.enable(); } catch (Exception ignored) {}
            }
        });
        btnRescan.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    log("REC", "переподключение по кнопке «Искать заново»");
                    recStop();
                    recStart(savedMac(), true);
                } catch (Exception ignored) {}
            }
        });
        btnChoose.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showPane(2); }
        });
        btnChSpeed.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { chartMode = 0; }
        });
        btnChIncl.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { chartMode = 1; }
        });
        btnChPace.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { chartMode = 2; }
        });
        btnRec.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (recRunning) recStop();
                else recStart(savedMac(), true);
            }
        });
        btnBack.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                sessionBox.setVisibility(View.GONE);
                histScroll.setVisibility(View.VISIBLE);
            }
        });
        showPane(0);

        adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) {
            header.setText("Bluetooth не поддерживается");
            return;
        }
        if (!adapter.isEnabled()) {
            header.setText("Bluetooth выключен — включаю…");
            adapter.enable();
        }
        registerReceiver(classicRx, new IntentFilter(BluetoothDevice.ACTION_FOUND));
        if (adapter.getBluetoothLeScanner() != null) {
            scanner = adapter.getBluetoothLeScanner();
        }
        startHttpServer();

        // автологгер: пишем тренировку, как только полотно пошло (CHG-4)
        try {
            recStart(savedMac(), true);
        } catch (Exception ignored) {}
        startScan();
        handler.post(render);
        handler.post(uiTick);
    }

    private void startScan() {
        try {
            if (adapter.isDiscovering()) adapter.cancelDiscovery();
            adapter.startDiscovery();
        } catch (Exception ignored) {}
        if (scanner != null) {
            try {
                ScanSettings s = new ScanSettings.Builder()
                        .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
                scanner.startScan(null, s, bleCb);
            } catch (Exception e) {
                bleErr = e.toString();
            }
        } else {
            bleErr = "getBluetoothLeScanner() == null";
        }
        handler.postDelayed(new Runnable() {
            public void run() {
                startScan();
            }
        }, 20000);
    }

    private long lastListBuild = 0;

    private void rebuildDeviceList(List<Entry> rows, long now, String head) {
        if (listBox == null || now - lastListBuild < 1500) return;
        lastListBuild = now;
        String cur = savedMac();
        listBox.removeAllViews();

        TextView h = new TextView(this);
        h.setText(head);
        h.setTextColor(0xFF7A8B9A);
        h.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        h.setPadding(8, 8, 8, 14);
        listBox.addView(h);

        if (rows.isEmpty()) {
            TextView t = new TextView(this);
            t.setText("Пока ничего не найдено…");
            t.setTextColor(0xFF7A8B9A);
            t.setPadding(8, 8, 8, 8);
            listBox.addView(t);
            return;
        }

        for (Entry e : rows) {
            boolean sel = e.mac != null && e.mac.equalsIgnoreCase(cur);
            String label = devLabel(e).trim();
            TextView t = new TextView(this);
            t.setText((e.name == null ? "(без имени)" : e.name)
                    + (label.length() > 0 ? "   " + label : "")
                    + "\n" + e.mac + " · " + e.rssi + " dBm"
                    + (sel ? "   ✓ выбрана" : ""));
            t.setTextColor(sel ? 0xFF35D07F : 0xFFD7E4F0);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            t.setPadding(12, 12, 12, 12);
            t.setBackgroundColor(sel ? 0xFF1D2E22 : 0xFF161D24);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = 6;
            t.setLayoutParams(lp);
            final String mac = e.mac;
            final String nm = e.name;
            t.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    saveMac(mac, nm);
                    try {
                        recStop();
                        recStart(mac, true);
                    } catch (Exception ignored) {}
                    showPane(0);
                }
            });
            listBox.addView(t);
        }
    }

    private final Runnable render = new Runnable() {
        public void run() {
            List<Entry> rows = new ArrayList<Entry>(found.values());
            Collections.sort(rows, new Comparator<Entry>() {
                public int compare(Entry a, Entry b) {
                    return b.rssi - a.rssi;
                }
            });
            long now = System.currentTimeMillis();
            StringBuilder sb = new StringBuilder();
            int alive = 0;
            for (Entry e : rows) {
                boolean fresh = now - e.last < 30000;
                if (fresh) alive++;
                sb.append(String.format("%4d dBm  %-22s %-18s %s%s%s%n",
                        e.rssi,
                        e.name == null ? "(без имени)" : trunc(e.name, 22),
                        e.mac,
                        e.ble ? "BLE" : "классика",
                        devLabel(e),
                        fresh ? "" : "  (устарело)"));
            }
            StringBuilder head = new StringBuilder();
            head.append("Видимых устройств: ").append(alive).append(" из ").append(rows.size())
                .append("\nНажми на дорожку, чтобы выбрать её для записи")
                .append("\nHTTP: порт ").append(HTTP_PORT);
            if (listBox != null) {
                rebuildDeviceList(rows, now, head.toString());
            }
            handler.postDelayed(this, 1000);
        }
    };

    private static String trunc(String s, int n) {
        return s.length() <= n ? s : s.substring(0, n - 1) + "…";
    }

    @Override
    protected void onDestroy() {
        httpRunning = false;
        try { unregisterReceiver(classicRx); } catch (Exception ignored) {}
        try { if (adapter != null && adapter.isDiscovering()) adapter.cancelDiscovery(); } catch (Exception ignored) {}
        try { if (scanner != null) scanner.stopScan(bleCb); } catch (Exception ignored) {}
        super.onDestroy();
    }
}
