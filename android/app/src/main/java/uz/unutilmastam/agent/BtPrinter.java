package uz.unutilmastam.agent;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothSocket;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * UT7: kichik Bluetooth termoprinterlar (58 mm, 384 nuqta).
 * - "Mushuk" printerlar (MX05/MX06/GB01/GT01/X6 ...): BLE, xizmat AE30, o'z protokoli (0x51 0x78 ...).
 * - Boshqa BLE va klassik (SPP) printerlar: ESC/POS rastr rasm (GS v 0).
 * Natijalar JS ga hodisa sifatida yuboriladi (Listener).
 */
@SuppressLint("MissingPermission")
final class BtPrinter {
    interface Listener { void emit(String json); }

    private static final int WIDTH = 384;
    private static final UUID SPP = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb");
    private static final UUID CAT_SERVICE = uuid16("ae30");
    private static final UUID CAT_WRITE = uuid16("ae01");
    private static final String[][] ESC_POS = {
        { "0000ff00-0000-1000-8000-00805f9b34fb", "0000ff02-0000-1000-8000-00805f9b34fb" },
        { "000018f0-0000-1000-8000-00805f9b34fb", "00002af1-0000-1000-8000-00805f9b34fb" },
        { "49535343-fe7d-4ae5-8fa9-9fafd205e455", "49535343-8841-43f4-a8d4-ecbe34729bb3" },
        { "e7810a71-73ae-499d-8c15-faa9aef0c3f2", "bef8d6c9-9c21-4c9e-b632-bd58c1009f9f" },
    };

    private final Context ctx;
    private final Listener out;
    private final Handler main = new Handler(Looper.getMainLooper());
    private ScanCallback scanCb;
    private volatile boolean busy;

    BtPrinter(Context ctx, Listener out) {
        this.ctx = ctx;
        this.out = out;
    }

    private static UUID uuid16(String s) { return UUID.fromString("0000" + s + "-0000-1000-8000-00805f9b34fb"); }

    private static String q(String s) {
        if (s == null) return "null";
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 0x20) b.append(' ');
            else b.append(c);
        }
        return b.append('"').toString();
    }

    private BluetoothAdapter adapter() {
        BluetoothManager m = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        return m == null ? null : m.getAdapter();
    }

    /* ─────────── Qidirish ─────────── */

    void scan() {
        BluetoothAdapter a = adapter();
        if (a == null) { out.emit("{\"type\":\"error\",\"code\":\"no_bt\"}"); return; }
        if (!a.isEnabled()) { out.emit("{\"type\":\"error\",\"code\":\"bt_off\"}"); return; }
        stopScan();
        final Set<String> seen = new HashSet<>();
        // oldin juftlangan klassik printerlar (SPP)
        try {
            for (BluetoothDevice d : a.getBondedDevices()) {
                if (d.getType() == BluetoothDevice.DEVICE_TYPE_LE) continue;
                String n = d.getName();
                if (n == null || n.isEmpty()) continue;
                seen.add(d.getAddress());
                out.emit("{\"type\":\"device\",\"id\":" + q(d.getAddress()) + ",\"name\":" + q(n) + ",\"kind\":\"spp\"}");
            }
        } catch (Exception ignored) { }
        BluetoothLeScanner sc = a.getBluetoothLeScanner();
        if (sc == null) { out.emit("{\"type\":\"scan-end\"}"); return; }
        scanCb = new ScanCallback() {
            @Override public void onScanResult(int t, ScanResult r) {
                BluetoothDevice d = r.getDevice();
                String n = d.getName();
                if (n == null && r.getScanRecord() != null) n = r.getScanRecord().getDeviceName();
                if (n == null || n.isEmpty() || !seen.add(d.getAddress())) return;
                out.emit("{\"type\":\"device\",\"id\":" + q(d.getAddress()) + ",\"name\":" + q(n) + ",\"kind\":\"ble\",\"rssi\":" + r.getRssi() + "}");
            }
            @Override public void onScanFailed(int code) { out.emit("{\"type\":\"error\",\"code\":\"scan_failed\"}"); }
        };
        try {
            sc.startScan(null, new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCb);
        } catch (Exception e) { out.emit("{\"type\":\"error\",\"code\":\"scan_failed\"}"); return; }
        main.postDelayed(() -> { stopScan(); out.emit("{\"type\":\"scan-end\"}"); }, 9000);
    }

    void stopScan() {
        BluetoothAdapter a = adapter();
        if (scanCb != null && a != null && a.getBluetoothLeScanner() != null) {
            try { a.getBluetoothLeScanner().stopScan(scanCb); } catch (Exception ignored) { }
        }
        scanCb = null;
    }

    /* ─────────── Chop etish ─────────── */

    boolean print(String id, String kind, Bitmap src) {
        if (busy) return false;
        BluetoothAdapter a = adapter();
        if (a == null || !a.isEnabled()) { out.emit("{\"type\":\"print\",\"ok\":false,\"code\":\"bt_off\"}"); return true; }
        busy = true;
        stopScan();
        new Thread(() -> {
            String err = null;
            try {
                boolean[][] px = mono(src);
                BluetoothDevice d = a.getRemoteDevice(id);
                if ("spp".equals(kind)) sendSpp(d, escPos(px));
                else sendBle(d, px);
            } catch (Exception e) {
                err = e.getMessage() == null ? "error" : e.getMessage();
            } finally {
                busy = false;
            }
            out.emit(err == null ? "{\"type\":\"print\",\"ok\":true}" : "{\"type\":\"print\",\"ok\":false,\"code\":" + q(err) + "}");
        }).start();
        return true;
    }

    /** Rasmni 384 nuqta kenglikka keltirib, oq-qora (Floyd–Steinberg) qiladi. */
    private static boolean[][] mono(Bitmap src) {
        int h = Math.max(1, Math.round(src.getHeight() * (WIDTH / (float) src.getWidth())));
        Bitmap b = Bitmap.createBitmap(WIDTH, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        c.drawColor(Color.WHITE);
        c.drawBitmap(Bitmap.createScaledBitmap(src, WIDTH, h, true), 0, 0, null);
        int[] p = new int[WIDTH * h];
        b.getPixels(p, 0, WIDTH, 0, 0, WIDTH, h);
        float[] g = new float[WIDTH * h];
        for (int i = 0; i < p.length; i++) {
            int v = p[i];
            g[i] = 0.299f * ((v >> 16) & 255) + 0.587f * ((v >> 8) & 255) + 0.114f * (v & 255);
        }
        boolean[][] r = new boolean[h][WIDTH];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < WIDTH; x++) {
                int i = y * WIDTH + x;
                float o = g[i], n = o < 150 ? 0 : 255, e = o - n;
                r[y][x] = n == 0;
                if (x + 1 < WIDTH) g[i + 1] += e * 7 / 16;
                if (y + 1 < h) {
                    if (x > 0) g[i + WIDTH - 1] += e * 3 / 16;
                    g[i + WIDTH] += e * 5 / 16;
                    if (x + 1 < WIDTH) g[i + WIDTH + 1] += e / 16;
                }
            }
        }
        return r;
    }

    /* ESC/POS: GS v 0 rastr (MSB birinchi), 200 qatorlik bo'laklar. */
    private static byte[] escPos(boolean[][] px) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int bw = WIDTH / 8;
        o.write(0x1B); o.write(0x40);
        for (int y0 = 0; y0 < px.length; y0 += 200) {
            int hh = Math.min(200, px.length - y0);
            o.write(0x1D); o.write(0x76); o.write(0x30); o.write(0x00);
            o.write(bw & 255); o.write(bw >> 8); o.write(hh & 255); o.write(hh >> 8);
            for (int y = y0; y < y0 + hh; y++) {
                for (int bx = 0; bx < bw; bx++) {
                    int v = 0;
                    for (int k = 0; k < 8; k++) if (px[y][bx * 8 + k]) v |= 0x80 >> k;
                    o.write(v);
                }
            }
        }
        o.write(0x1B); o.write(0x64); o.write(4);
        return o.toByteArray();
    }

    /* "Mushuk" printer protokoli. */
    private static int crc8(byte[] d) {
        int c = 0;
        for (byte x : d) {
            c ^= x & 255;
            for (int i = 0; i < 8; i++) c = (c & 0x80) != 0 ? ((c << 1) ^ 0x07) & 255 : (c << 1) & 255;
        }
        return c;
    }

    private static void cat(ByteArrayOutputStream o, int cmd, byte[] data) {
        o.write(0x51); o.write(0x78); o.write(cmd); o.write(0x00);
        o.write(data.length & 255); o.write(data.length >> 8);
        o.write(data, 0, data.length);
        o.write(crc8(data)); o.write(0xFF);
    }

    private static byte[] b(int... v) {
        byte[] r = new byte[v.length];
        for (int i = 0; i < v.length; i++) r[i] = (byte) v[i];
        return r;
    }

    private static byte[] catJob(boolean[][] px) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        cat(o, 0xA3, b(0x00));                       // holat
        cat(o, 0xA4, b(0x33));                       // sifat
        cat(o, 0xAF, b(0xE0, 0x2E));                 // quvvat (0x2EE0)
        cat(o, 0xBE, b(0x00));                       // rasm rejimi
        cat(o, 0xBD, b(0x20));                       // tezlik
        cat(o, 0xA6, b(0xAA, 0x55, 0x17, 0x38, 0x44, 0x5F, 0x5F, 0x5F, 0x44, 0x38, 0x2C));
        for (boolean[] row : px) {
            byte[] line = new byte[WIDTH / 8];
            for (int x = 0; x < WIDTH; x++) if (row[x]) line[x >> 3] |= (byte) (1 << (x & 7));
            cat(o, 0xA2, line);
        }
        cat(o, 0xA6, b(0xAA, 0x55, 0x17, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x17));
        cat(o, 0xA1, b(0x70, 0x00));                 // qog'ozni chiqarish
        cat(o, 0xA3, b(0x00));
        return o.toByteArray();
    }

    private void sendSpp(BluetoothDevice d, byte[] data) throws Exception {
        BluetoothSocket s = d.createRfcommSocketToServiceRecord(SPP);
        try {
            s.connect();
            OutputStream os = s.getOutputStream();
            for (int i = 0; i < data.length; i += 512) {
                os.write(data, i, Math.min(512, data.length - i));
                os.flush();
                Thread.sleep(8);
            }
            Thread.sleep(600);
        } finally {
            try { s.close(); } catch (Exception ignored) { }
        }
    }

    private void sendBle(BluetoothDevice d, boolean[][] px) throws Exception {
        final Semaphore step = new Semaphore(0);
        final Semaphore wrote = new Semaphore(0);
        final int[] mtu = { 23 };
        final boolean[] connected = { false };
        BluetoothGattCallback cb = new BluetoothGattCallback() {
            @Override public void onConnectionStateChange(BluetoothGatt g, int status, int state) {
                if (state == BluetoothProfile.STATE_CONNECTED) { connected[0] = true; step.release(); }
                else if (state == BluetoothProfile.STATE_DISCONNECTED) { connected[0] = false; step.release(); wrote.release(); }
            }
            @Override public void onMtuChanged(BluetoothGatt g, int m, int status) { if (status == BluetoothGatt.GATT_SUCCESS) mtu[0] = m; step.release(); }
            @Override public void onServicesDiscovered(BluetoothGatt g, int status) { step.release(); }
            @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) { wrote.release(); }
        };
        BluetoothGatt g = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
            ? d.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
            : d.connectGatt(ctx, false, cb);
        try {
            if (!step.tryAcquire(12, TimeUnit.SECONDS) || !connected[0]) throw new Exception("connect");
            if (g.requestMtu(200)) step.tryAcquire(3, TimeUnit.SECONDS);
            if (!g.discoverServices() || !step.tryAcquire(10, TimeUnit.SECONDS)) throw new Exception("services");
            BluetoothGattCharacteristic ch = null;
            boolean isCat = false;
            BluetoothGattService cs = g.getService(CAT_SERVICE);
            if (cs != null) { ch = cs.getCharacteristic(CAT_WRITE); isCat = ch != null; }
            if (ch == null) {
                for (String[] u : ESC_POS) {
                    BluetoothGattService s = g.getService(UUID.fromString(u[0]));
                    if (s != null && s.getCharacteristic(UUID.fromString(u[1])) != null) { ch = s.getCharacteristic(UUID.fromString(u[1])); break; }
                }
            }
            if (ch == null) {
                List<BluetoothGattService> all = g.getServices();
                for (BluetoothGattService s : all) {
                    for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                        int p = c.getProperties();
                        if ((p & (BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE | BluetoothGattCharacteristic.PROPERTY_WRITE)) != 0) { ch = c; break; }
                    }
                    if (ch != null) break;
                }
            }
            if (ch == null) throw new Exception("not_printer");
            byte[] data = isCat ? catJob(px) : escPos(px);
            boolean noResp = (ch.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0;
            ch.setWriteType(noResp ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            int chunk = Math.max(20, Math.min(180, mtu[0] - 3));
            int total = data.length, sent = 0, lastPct = -1;
            while (sent < total) {
                if (!connected[0]) throw new Exception("disconnected");
                int n = Math.min(chunk, total - sent);
                byte[] part = new byte[n];
                System.arraycopy(data, sent, part, 0, n);
                boolean ok = false;
                for (int t = 0; t < 30 && !ok; t++) {
                    ch.setValue(part);
                    ok = g.writeCharacteristic(ch);
                    if (!ok) Thread.sleep(15);
                }
                if (!ok) throw new Exception("write");
                wrote.tryAcquire(2, TimeUnit.SECONDS);
                sent += n;
                Thread.sleep(isCat ? 12 : 6);
                int pct = sent * 100 / total;
                if (pct / 5 != lastPct / 5) { lastPct = pct; out.emit("{\"type\":\"progress\",\"pct\":" + pct + "}"); }
            }
            Thread.sleep(isCat ? 1500 : 800);
        } finally {
            try { g.disconnect(); } catch (Exception ignored) { }
            try { g.close(); } catch (Exception ignored) { }
        }
    }
}
