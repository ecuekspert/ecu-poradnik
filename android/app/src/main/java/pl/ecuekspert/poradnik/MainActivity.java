package pl.ecuekspert.poradnik;

import android.app.Activity;
import android.content.ClipData;
import android.content.ContentValues;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import org.json.JSONArray;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.util.UUID;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.speech.RecognizerIntent;
import org.json.JSONObject;
import java.util.ArrayList;
import android.net.Uri;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.os.Bundle;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebResourceRequest;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

public class MainActivity extends Activity {
    private WebView web;
    private ValueCallback<Uri[]> fileCb;
    private static final int REQ_FILE = 7;
    private static final int REQ_MOWA = 9;
    // tester OBD (ELM327): Bluetooth SPP albo WiFi (TCP)
    private static final UUID SPP = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    private volatile BluetoothSocket obdBt;
    private volatile java.net.Socket obdTcp;
    private volatile InputStream obdIn;
    private volatile OutputStream obdOut;

    private void obdEv(final String ev, final String msg) {
        runOnUiThread(() -> web.evaluateJavascript("window.__obdEv&&window.__obdEv(" + JSONObject.quote(ev) + "," + JSONObject.quote(msg == null ? "" : msg) + ")", null));
    }

    private void obdZamknij() {
        try { if (obdBt != null) obdBt.close(); } catch (Exception e) { }
        try { if (obdTcp != null) obdTcp.close(); } catch (Exception e) { }
        obdBt = null; obdTcp = null; obdIn = null; obdOut = null;
    }

    private void obdCzytaj(final InputStream in) {
        new Thread(() -> {
            byte[] b = new byte[512];
            try {
                int n;
                while ((n = in.read(b)) > 0) {
                    final String t = new String(b, 0, n, StandardCharsets.ISO_8859_1);
                    runOnUiThread(() -> web.evaluateJavascript("window.__obdData&&window.__obdData(" + JSONObject.quote(t) + ")", null));
                }
            } catch (Exception e) { }
            if (obdIn == in) { obdZamknij(); obdEv("close", ""); }
        }).start();
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req == 11) obdEv("perm", "");
    }

    private void glos(final String tekst, final String blad) {
        runOnUiThread(() -> web.evaluateJavascript("window.__glos&&window.__glos(" + JSONObject.quote(tekst) + "," + (blad == null ? "null" : JSONObject.quote(blad)) + ")", null));
    }

    // identyfikator urzadzenia dla licencji (skrot z ANDROID_ID)
    public class Bridge {
        @JavascriptInterface
        public String id() {
            try {
                String a = Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID);
                if (a == null) a = "brak";
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] h = md.digest(("ECU-EKSPERT|" + a).getBytes(StandardCharsets.UTF_8));
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < 8; i++) sb.append(String.format("%02X", h[i]));
                String x = sb.toString();
                return "A-" + x.substring(0, 4) + "-" + x.substring(4, 8) + "-" + x.substring(8, 12) + "-" + x.substring(12, 16);
            } catch (Exception e) {
                return null;
            }
        }

        // raport PDF: udostępnianie (WhatsApp, e-mail…) i zapis w Pobranych
        private String bezpiecznaNazwa(String n) {
            if (n == null || n.isEmpty()) n = "raport.pdf";
            return n.replaceAll("[^A-Za-z0-9._-]", "_");
        }

        @JavascriptInterface
        public String shareFile(String b64, String name, String mime, String text) {
            try {
                byte[] d = Base64.decode(b64, Base64.DEFAULT);
                File dir = new File(getCacheDir(), "share");
                dir.mkdirs();
                File[] stare = dir.listFiles();
                if (stare != null) for (File f : stare) f.delete();
                String n = bezpiecznaNazwa(name);
                File f = new File(dir, n);
                FileOutputStream o = new FileOutputStream(f);
                o.write(d);
                o.close();
                final Uri u = Uri.parse("content://" + PlikiProvider.AUTH + "/" + Uri.encode(n));
                final Intent i = new Intent(Intent.ACTION_SEND);
                i.setType(mime == null || mime.isEmpty() ? "application/pdf" : mime);
                i.putExtra(Intent.EXTRA_STREAM, u);
                if (text != null && !text.isEmpty()) i.putExtra(Intent.EXTRA_TEXT, text);
                i.setClipData(ClipData.newRawUri(n, u));
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                runOnUiThread(() -> {
                    try {
                        Intent ch = Intent.createChooser(i, "Wyślij raport");
                        ch.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivity(ch);
                    } catch (Exception e) { }
                });
                return "ok";
            } catch (Exception e) {
                return "err: " + e.getMessage();
            }
        }

        @JavascriptInterface
        public String btList() {
            try {
                if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission("android.permission.BLUETOOTH_CONNECT") != PackageManager.PERMISSION_GRANTED) {
                    runOnUiThread(() -> requestPermissions(new String[]{"android.permission.BLUETOOTH_CONNECT"}, 11));
                    return "perm";
                }
                BluetoothAdapter a = BluetoothAdapter.getDefaultAdapter();
                if (a == null) return "nobt";
                if (!a.isEnabled()) return "off";
                JSONArray arr = new JSONArray();
                for (BluetoothDevice d : a.getBondedDevices()) {
                    JSONObject o = new JSONObject();
                    o.put("n", d.getName() == null ? "?" : d.getName());
                    o.put("a", d.getAddress());
                    arr.put(o);
                }
                return arr.toString();
            } catch (Exception e) {
                return "err";
            }
        }

        @JavascriptInterface
        public void btConnect(final String addr) {
            new Thread(() -> {
                try {
                    obdZamknij();
                    BluetoothAdapter a = BluetoothAdapter.getDefaultAdapter();
                    BluetoothDevice d = a.getRemoteDevice(addr);
                    try { a.cancelDiscovery(); } catch (Exception e) { }
                    BluetoothSocket s;
                    try {
                        s = d.createRfcommSocketToServiceRecord(SPP);
                        s.connect();
                    } catch (Exception e1) {
                        s = d.createInsecureRfcommSocketToServiceRecord(SPP);
                        s.connect();
                    }
                    obdBt = s;
                    obdOut = s.getOutputStream();
                    obdIn = s.getInputStream();
                    obdCzytaj(obdIn);
                    obdEv("open", d.getName() == null ? addr : d.getName());
                } catch (Exception e) {
                    obdZamknij();
                    obdEv("err", e.getMessage() == null ? "Bluetooth" : e.getMessage());
                }
            }).start();
        }

        @JavascriptInterface
        public void tcpConnect(final String host, final int port) {
            new Thread(() -> {
                try {
                    obdZamknij();
                    java.net.Socket s = new java.net.Socket();
                    // adapter WiFi nie ma internetu – połączenie musi iść przez WiFi, a nie dane komórkowe
                    if (Build.VERSION.SDK_INT >= 23) {
                        ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
                        for (Network n : cm.getAllNetworks()) {
                            NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                            if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) { try { n.bindSocket(s); } catch (Exception e) { } break; }
                        }
                    }
                    s.connect(new InetSocketAddress(host, port), 6000);
                    s.setTcpNoDelay(true);
                    obdTcp = s;
                    obdOut = s.getOutputStream();
                    obdIn = s.getInputStream();
                    obdCzytaj(obdIn);
                    obdEv("open", host);
                } catch (Exception e) {
                    obdZamknij();
                    obdEv("err", e.getMessage() == null ? "WiFi" : e.getMessage());
                }
            }).start();
        }

        @JavascriptInterface
        public void obdWrite(String t) {
            try {
                OutputStream o = obdOut;
                if (o != null) { o.write(t.getBytes(StandardCharsets.ISO_8859_1)); o.flush(); }
            } catch (Exception e) {
                obdEv("err", e.getMessage());
            }
        }

        @JavascriptInterface
        public void obdClose() {
            obdZamknij();
        }

        // dyktowanie wyników pomiarów – systemowe rozpoznawanie mowy
        @JavascriptInterface
        public void listen(final String jezyk) {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
                    i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
                    i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, jezyk == null || jezyk.isEmpty() ? "pl-PL" : jezyk);
                    i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 4);
                    i.putExtra(RecognizerIntent.EXTRA_PROMPT, "en-US".equals(jezyk) ? "Say the reading" : "Powiedz wynik pomiaru");
                    startActivityForResult(i, REQ_MOWA);
                } catch (ActivityNotFoundException e) {
                    glos("", "brak usługi rozpoznawania mowy w telefonie");
                } catch (Exception e) {
                    glos("", e.getMessage() == null ? "błąd" : e.getMessage());
                }
            });
        }

        @JavascriptInterface
        public String saveFile(String b64, String name, String mime) {
            try {
                byte[] d = Base64.decode(b64, Base64.DEFAULT);
                String n = bezpiecznaNazwa(name);
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.MediaColumns.DISPLAY_NAME, n);
                    v.put(MediaStore.MediaColumns.MIME_TYPE, mime == null || mime.isEmpty() ? "application/pdf" : mime);
                    v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ECU Ekspert");
                    Uri u = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                    if (u == null) return "err: brak dostępu";
                    OutputStream o = getContentResolver().openOutputStream(u);
                    o.write(d);
                    o.close();
                    return "Pobrane / ECU Ekspert / " + n;
                } else {
                    File dir = getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS);
                    if (dir == null) return "err: brak pamięci";
                    dir.mkdirs();
                    File f = new File(dir, n);
                    FileOutputStream o = new FileOutputStream(f);
                    o.write(d);
                    o.close();
                    return f.getAbsolutePath();
                }
            } catch (Exception e) {
                return "err: " + e.getMessage();
            }
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowUniversalAccessFromFileURLs(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        web.addJavascriptInterface(new Bridge(), "Native");
        // linki do stron internetowych otwieraj w przeglądarce, nie w aplikacji
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                Uri u = req.getUrl();
                String sc = u.getScheme();
                if ("http".equals(sc) || "https".equals(sc) || "mailto".equals(sc) || "tel".equals(sc)) {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception e) { }
                    return true;
                }
                return false;
            }
        });
        web.getSettings().setSupportMultipleWindows(false);
        // wybór zdjęcia z galerii / aparatu dla <input type="file">
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCb != null) fileCb.onReceiveValue(null);
                fileCb = cb;
                try {
                    Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("image/*");
                    startActivityForResult(Intent.createChooser(i, "Zdjęcie"), REQ_FILE);
                } catch (Exception e) {
                    fileCb = null;
                    return false;
                }
                return true;
            }
        });
        setContentView(web);
        web.loadUrl("file:///android_asset/start.html");
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_FILE && fileCb != null) {
            Uri[] r = null;
            if (res == RESULT_OK && data != null && data.getData() != null) r = new Uri[]{data.getData()};
            fileCb.onReceiveValue(r);
            fileCb = null;
        }
        if (req == REQ_MOWA) {
            ArrayList<String> w = (res == RESULT_OK && data != null) ? data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS) : null;
            if (w != null && !w.isEmpty()) glos(android.text.TextUtils.join("|", w), null);
            else glos("", res == RESULT_OK ? "nomatch" : "aborted");
        }
    }

    @Override
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack(); else super.onBackPressed();
    }
}
