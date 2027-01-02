package uz.unutilmastam.agent;

import android.Manifest;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;
import android.content.pm.PackageInfo;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.widget.Toast;
import androidx.activity.EdgeToEdge;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.print.PrintHelper;
import com.getcapacitor.BridgeActivity;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends BridgeActivity {
    private static final int REQ_BT = 7301;
    private BtPrinter bt;
    private boolean scanAfterPerm;

    /** JS ga hodisa: window 'utbt' (CustomEvent, detail — JSON). */
    private void emitBt(String json) {
        runOnUiThread(() -> getBridge().getWebView().evaluateJavascript(
            "window.dispatchEvent(new CustomEvent('utbt',{detail:" + json + "}))", null));
    }

    private void emitUpd(String json) {
        runOnUiThread(() -> getBridge().getWebView().evaluateJavascript(
            "window.dispatchEvent(new CustomEvent('utupd',{detail:" + json + "}))", null));
    }

    private String[] btPerms() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            return new String[] { Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT };
        return new String[] { Manifest.permission.ACCESS_FINE_LOCATION };
    }

    private boolean hasBtPerms() {
        for (String p : btPerms()) if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code != REQ_BT) return;
        boolean ok = hasBtPerms();
        emitBt("{\"type\":\"perm\",\"ok\":" + ok + "}");
        if (ok && scanAfterPerm) bt.scan();
        scanAfterPerm = false;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
        // UT6: chek rasmini saqlash, ulashish va printerdan chiqarish.
        // Ilovada faqat unutilmastam.uz sahifalari ochiladi (capacitor.config.json → allowNavigation).
        bt = new BtPrinter(this, this::emitBt);
        getBridge().getWebView().addJavascriptInterface(new UtNative(), "UTNative");
    }

    private final class UtNative {
        private byte[] decode(String b64) {
            String s = b64.startsWith("data:") ? b64.substring(b64.indexOf(',') + 1) : b64;
            return Base64.decode(s, Base64.DEFAULT);
        }

        private String safeName(String name) {
            String n = name == null ? "chek" : name.replaceAll("[^A-Za-z0-9_\\-]", "_");
            if (n.isEmpty()) n = "chek";
            if (n.length() > 60) n = n.substring(0, 60);
            return n + ".png";
        }

        private void toast(String t) {
            runOnUiThread(() -> Toast.makeText(MainActivity.this, t, Toast.LENGTH_SHORT).show());
        }

        @JavascriptInterface
        public int version() {
            return 3;
        }

        /** UT8: o'rnatilgan APK versiyasi (versionCode) — ilova o'zini yangilashi uchun. */
        @JavascriptInterface
        public int appVersion() {
            try {
                PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
                return (int) (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ? pi.getLongVersionCode() : pi.versionCode);
            } catch (Exception e) {
                return 0;
            }
        }

        /**
         * UT8: yangi APK ni faqat unutilmastam.uz dan yuklab, Android o'rnatish oynasini ochadi.
         * Hodisalar: 'utupd' — {type:'progress',pct} | {type:'install'} | {type:'perm'} | {type:'error'}.
         */
        @JavascriptInterface
        public boolean installUpdate(String url) {
            if (url == null || !url.startsWith("https://unutilmastam.uz/")) return false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !getPackageManager().canRequestPackageInstalls()) {
                runOnUiThread(() -> {
                    try {
                        startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
                    } catch (Exception ignored) { }
                });
                emitUpd("{\"type\":\"perm\"}");
                return true;
            }
            new Thread(() -> {
                try {
                    File dir = new File(getCacheDir(), "update");
                    if (!dir.exists() && !dir.mkdirs()) throw new Exception("dir");
                    File f = new File(dir, "ut-agent.apk");
                    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                    c.setConnectTimeout(20000);
                    c.setReadTimeout(30000);
                    if (c.getResponseCode() != 200) throw new Exception("http " + c.getResponseCode());
                    long total = c.getContentLengthLong(), got = 0;
                    int last = -1;
                    try (InputStream in = c.getInputStream(); FileOutputStream os = new FileOutputStream(f)) {
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            os.write(buf, 0, n);
                            got += n;
                            if (total > 0) {
                                int pct = (int) (got * 100 / total);
                                if (pct != last) { last = pct; emitUpd("{\"type\":\"progress\",\"pct\":" + pct + "}"); }
                            }
                        }
                    } finally {
                        c.disconnect();
                    }
                    Uri uri = FileProvider.getUriForFile(MainActivity.this, getPackageName() + ".fileprovider", f);
                    Intent i = new Intent(Intent.ACTION_VIEW);
                    i.setDataAndType(uri, "application/vnd.android.package-archive");
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                    runOnUiThread(() -> startActivity(i));
                    emitUpd("{\"type\":\"install\"}");
                } catch (Exception e) {
                    emitUpd("{\"type\":\"error\"}");
                }
            }).start();
            return true;
        }

        /** UT7: Bluetooth printerlarni qidirish (natijalar 'utbt' hodisasi bilan keladi). */
        @JavascriptInterface
        public void btScan() {
            runOnUiThread(() -> {
                if (hasBtPerms()) bt.scan();
                else { scanAfterPerm = true; ActivityCompat.requestPermissions(MainActivity.this, btPerms(), REQ_BT); }
            });
        }

        @JavascriptInterface
        public void btStop() {
            runOnUiThread(() -> bt.stopScan());
        }

        /** UT7: chek rasmini tanlangan Bluetooth printerga yuborish. kind: "ble" | "spp". */
        @JavascriptInterface
        public boolean btPrint(String id, String kind, String b64) {
            try {
                if (!hasBtPerms()) {
                    runOnUiThread(() -> ActivityCompat.requestPermissions(MainActivity.this, btPerms(), REQ_BT));
                    return false;
                }
                byte[] data = decode(b64);
                Bitmap bmp = BitmapFactory.decodeByteArray(data, 0, data.length);
                if (bmp == null) return false;
                return bt.print(id, kind, bmp);
            } catch (Exception e) {
                return false;
            }
        }

        /** Galereyaga (Pictures/UT Agent) saqlaydi. */
        @JavascriptInterface
        public boolean saveImage(String b64, String name) {
            try {
                byte[] data = decode(b64);
                String file = safeName(name);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.Images.Media.DISPLAY_NAME, file);
                    v.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
                    v.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/UT Agent");
                    Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                    if (uri == null) return false;
                    try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                        if (os == null) return false;
                        os.write(data);
                    }
                } else {
                    File dir = new File(getExternalFilesDir(Environment.DIRECTORY_PICTURES), "UT Agent");
                    if (!dir.exists() && !dir.mkdirs()) return false;
                    try (FileOutputStream os = new FileOutputStream(new File(dir, file))) {
                        os.write(data);
                    }
                }
                toast("Chek rasmi galereyaga saqlandi");
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        /** Telegram, WhatsApp va boshqa ilovalarga rasm + matn. */
        @JavascriptInterface
        public boolean shareImage(String b64, String name, String text) {
            try {
                File dir = new File(getCacheDir(), "share");
                if (!dir.exists() && !dir.mkdirs()) return false;
                File f = new File(dir, safeName(name));
                try (FileOutputStream os = new FileOutputStream(f)) {
                    os.write(decode(b64));
                }
                Uri uri = FileProvider.getUriForFile(MainActivity.this, getPackageName() + ".fileprovider", f);
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("image/png");
                i.putExtra(Intent.EXTRA_STREAM, uri);
                if (text != null && !text.isEmpty()) i.putExtra(Intent.EXTRA_TEXT, text);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                Intent chooser = Intent.createChooser(i, "Chekni ulashish");
                runOnUiThread(() -> startActivity(chooser));
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        /** Printerdan chiqarish (Android chop etish xizmati: Wi-Fi/Bluetooth printer yoki PDF). */
        @JavascriptInterface
        public boolean printImage(String b64, String name) {
            try {
                byte[] data = decode(b64);
                Bitmap bmp = BitmapFactory.decodeByteArray(data, 0, data.length);
                if (bmp == null) return false;
                runOnUiThread(() -> {
                    PrintHelper ph = new PrintHelper(MainActivity.this);
                    ph.setScaleMode(PrintHelper.SCALE_MODE_FIT);
                    ph.printBitmap(name == null ? "Chek" : name, bmp);
                });
                return true;
            } catch (Exception e) {
                return false;
            }
        }
    }
}
