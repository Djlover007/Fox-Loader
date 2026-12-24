package de.foxloader.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.os.Handler;
import android.os.Looper;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.MergingMediaSource;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.ui.PlayerView;

import androidx.activity.result.ActivityResult;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.json.JSONObject;

// Fox Loader: Links von X, TikTok, Instagram, Facebook, Reddit, YouTube auslesen,
// Videos/Bilder/Ton in die Galerie laden, Video und Ton zusammenfuegen, teilen, abspielen.
@CapacitorPlugin(name = "Loader")
public class LoaderPlugin extends Plugin {

    static final String UA = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
    private static final String FOLDER = "Fox Loader";

    private final Set<String> cancelled = Collections.synchronizedSet(new HashSet<String>());
    private String pendingShare = null;
    static volatile boolean visible = false;   // Oberflaeche gerade zu sehen (dann prueft sie die Favoriten selbst)

    @Override
    protected void handleOnResume() {
        super.handleOnResume();
        visible = true;
    }

    @Override
    protected void handleOnPause() {
        super.handleOnPause();
        visible = false;
    }

    // ---------------- Teilen an Fox Loader ----------------

    @Override
    public void load() {
        Activity a = getActivity();
        if (a != null) {
            String t = textOf(a.getIntent());
            if (t != null) {
                pendingShare = t;
            }
        }
        try {
            DownloadEngine e = DownloadEngine.get(getContext());
            e.setListener(job -> {
                try {
                    notifyListeners("dm", new JSObject(job.toString()));
                } catch (Exception ignored) {
                    // Oberflaeche gerade nicht da
                }
            });
            e.kick();
        } catch (Throwable ignored) {
            // egal
        }
    }

    @Override
    protected void handleOnDestroy() {
        try {
            DownloadEngine.get(getContext()).setListener(null);
        } catch (Throwable ignored) {
            // egal
        }
        super.handleOnDestroy();
    }

    // ---------------- Download-Manager (wie 1DM) ----------------

    private DownloadEngine eng() {
        return DownloadEngine.get(getContext());
    }

    private boolean askedNoti = false;

    private boolean needStorage() {
        if (Build.VERSION.SDK_INT < 29
                && ContextCompat.checkSelfPermission(getContext(), Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            if (getActivity() != null) {
                ActivityCompat.requestPermissions(getActivity(), new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 4711);
            }
            return true;
        }
        if (Build.VERSION.SDK_INT >= 33 && !askedNoti && getActivity() != null
                && ContextCompat.checkSelfPermission(getContext(), "android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            askedNoti = true;
            ActivityCompat.requestPermissions(getActivity(), new String[]{"android.permission.POST_NOTIFICATIONS"}, 4712);
        }
        return false;
    }

    @PluginMethod
    public void dmAdd(PluginCall call) {
        if (needStorage()) {
            call.reject("storage");
            return;
        }
        String url = call.getString("url", "");
        if (url == null) {
            url = "";
        }
        if ("torrent".equals(call.getString("type", "file"))) {
            String b64 = call.getString("b64", "");
            String file = call.getString("file", "");
            boolean ok = url.startsWith("magnet:") || url.startsWith("https://") || url.startsWith("http://")
                    || (b64 != null && !b64.isEmpty()) || (file != null && !file.isEmpty());
            if (!ok) {
                call.reject("Das ist kein Torrent.");
                return;
            }
            String ex = eng().findTorrent(DownloadEngine.magnetHash(url));
            if (ex != null) {
                JSObject o = new JSObject();
                o.put("id", ex);
                o.put("dup", true);
                call.resolve(o);
                return;
            }
        } else if (!(url.startsWith("https://") || url.startsWith("http://"))) {
            call.reject("Ungueltige Adresse");
            return;
        }
        try {
            JSObject o = new JSObject();
            o.put("id", eng().add(call.getData()));
            call.resolve(o);
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    /** Dateien eines Torrents (mit Fortschritt) fuer die Auswahl. */
    @PluginMethod
    public void dmFiles(PluginCall call) {
        try {
            call.resolve(new JSObject(eng().torrentFiles(call.getString("id", "")).toString()));
        } catch (Exception e) {
            call.reject("Dateiliste nicht lesbar");
        }
    }

    /** Auswahl uebernehmen: sel = Nummern der gewuenschten Dateien. */
    @PluginMethod
    public void dmSetFiles(PluginCall call) {
        JSArray a = call.getArray("sel", new JSArray());
        List<Integer> sel = new ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++) {
            int v = a.optInt(i, -1);
            if (v >= 0) {
                sel.add(v);
            }
        }
        String err = eng().setTorrentFiles(call.getString("id", ""), sel);
        if (err.isEmpty()) {
            call.resolve();
        } else {
            call.reject(err);
        }
    }

    @PluginMethod
    public void dmList(PluginCall call) {
        try {
            JSObject o = new JSObject();
            o.put("jobs", new JSArray(eng().list().toString()));
            call.resolve(o);
        } catch (Exception e) {
            call.reject("Liste nicht lesbar");
        }
    }

    @PluginMethod
    public void dmPause(PluginCall call) {
        eng().pause(call.getString("id", ""));
        call.resolve();
    }

    @PluginMethod
    public void dmResume(PluginCall call) {
        if (needStorage()) {
            call.reject("storage");
            return;
        }
        eng().resume(call.getString("id", ""), Boolean.TRUE.equals(call.getBoolean("now", false)));
        call.resolve();
    }

    @PluginMethod
    public void dmCancel(PluginCall call) {
        eng().cancel(call.getString("id", ""));
        call.resolve();
    }

    @PluginMethod
    public void dmRemove(PluginCall call) {
        eng().remove(call.getString("id", ""), Boolean.TRUE.equals(call.getBoolean("deleteFile", false)));
        call.resolve();
    }

    @PluginMethod
    public void dmPauseAll(PluginCall call) {
        eng().pauseAll();
        call.resolve();
    }

    @PluginMethod
    public void dmResumeAll(PluginCall call) {
        eng().resumeAll();
        call.resolve();
    }

    @PluginMethod
    public void dmConfig(PluginCall call) {
        DownloadEngine e = eng();
        e.config(call.getInt("parts", e.defParts), call.getInt("maxActive", e.maxActive),
                Boolean.TRUE.equals(call.getBoolean("wifiOnly", e.wifiOnly)), !Boolean.FALSE.equals(call.getBoolean("autoResume", e.autoResume)));
        JSObject sc = call.getObject("sched", null);
        long limit = e.throttle.rate();
        try {
            if (call.getData().has("limit")) {
                limit = Math.max(0, call.getData().getLong("limit"));
            }
        } catch (Exception ignored) {
            // egal
        }
        boolean on = sc == null ? e.schedOn : sc.optBoolean("on", false);
        String from = sc == null ? e.schedFrom : sc.optString("from", "01:00");
        String to = sc == null ? e.schedTo : sc.optString("to", "06:00");
        if (limit != e.throttle.rate() || on != e.schedOn || !from.equals(e.schedFrom) || !to.equals(e.schedTo)) {
            e.limits(limit, on, from, to);
        }
        call.resolve();
    }

    /** Frische Adresse fuer einen Download, dessen Link abgelaufen ist. */
    @PluginMethod
    public void dmUpdate(PluginCall call) {
        JSObject o = new JSObject();
        o.put("ok", eng().update(call.getString("id", ""), call.getString("url", ""), call.getString("audio", null), call.getObject("headers", null)));
        call.resolve(o);
    }

    // ---------------- Speicherort ----------------

    @PluginMethod
    public void dirs(PluginCall call) {
        JSObject o = new JSObject();
        o.put("folder", Store.treeName(getContext()));
        call.resolve(o);
    }

    /** Eigenen Ordner waehlen (auch SD-Karte); reset = wieder Galerie und Downloads. */
    @PluginMethod
    public void pickDir(PluginCall call) {
        if (Boolean.TRUE.equals(call.getBoolean("reset", false))) {
            Store.setTree(getContext(), null);
            JSObject o = new JSObject();
            o.put("folder", "");
            call.resolve(o);
            return;
        }
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
            startActivityForResult(call, i, "dirPicked");
        } catch (Exception e) {
            call.reject("Auf diesem Handy gibt es keine Ordner-Auswahl.");
        }
    }

    @ActivityCallback
    private void dirPicked(PluginCall call, ActivityResult r) {
        if (call == null) {
            return;
        }
        Uri u = r.getData() == null ? null : r.getData().getData();
        JSObject o = new JSObject();
        if (u == null) {
            o.put("canceled", true);
            call.resolve(o);
            return;
        }
        try {
            Store.setTree(getContext(), u);
            o.put("folder", Store.treeName(getContext()));
            call.resolve(o);
        } catch (Exception e) {
            call.reject("Android erlaubt diesen Ordner nicht. Nimm einen anderen.");
        }
    }

    // ---------------- Kleine Helfer ----------------

    @PluginMethod
    public void copy(PluginCall call) {
        ClipboardManager cm = (ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Fox Loader", call.getString("text", "")));
        }
        call.resolve();
    }

    /** Angaben zum Geraet fuer den Fehlerbericht (keine Namen, keine Konten). */
    @PluginMethod
    public void sysInfo(PluginCall call) {
        String wv = "?";
        try {
            android.content.pm.PackageInfo pi = Build.VERSION.SDK_INT >= 26 ? WebView.getCurrentWebViewPackage() : null;
            wv = pi == null ? "?" : pi.versionName;
        } catch (Throwable ignored) {
            // egal
        }
        JSObject o = new JSObject();
        o.put("text", "Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ") · " + Build.MANUFACTURER + " " + Build.MODEL + " · WebView " + wv);
        call.resolve(o);
    }

    /** Adresse pruefen: Groesse, Typ, Dateiname, Laden in Teilen moeglich? */
    @PluginMethod
    public void probe(final PluginCall call) {
        final String url = call.getString("url", "");
        if (url == null || !(url.startsWith("https://") || url.startsWith("http://"))) {
            call.reject("Ungueltige Adresse");
            return;
        }
        final DownloadEngine.Job pj = new DownloadEngine.Job();
        JSObject h = call.getObject("headers", null);
        if (h != null) {
            pj.headers = h;
        }
        pj.cookies = Boolean.TRUE.equals(call.getBoolean("cookies", false));
        new Thread(() -> {
            try {
                call.resolve(new JSObject(eng().probe(pj, url).toString()));
            } catch (Exception e) {
                call.reject("Keine Verbindung: " + e.getMessage());
            }
        }).start();
    }

    @Override
    protected void handleOnNewIntent(Intent intent) {
        super.handleOnNewIntent(intent);
        String t = textOf(intent);
        if (t != null) {
            JSObject o = new JSObject();
            o.put("text", t);
            notifyListeners("shared", o, true);
        }
    }

    /** .torrent-Datei aus "Oeffnen mit" / "Teilen" in den Cache kopieren. */
    private String torrentFromIntent(Intent i) {
        try {
            String act = i.getAction();
            Uri u = null;
            if (Intent.ACTION_VIEW.equals(act)) {
                u = i.getData();
            } else if (Intent.ACTION_SEND.equals(act)) {
                u = i.getParcelableExtra(Intent.EXTRA_STREAM);
            }
            if (u == null) {
                return null;
            }
            String scheme = u.getScheme() == null ? "" : u.getScheme();
            if (!"content".equals(scheme) && !"file".equals(scheme)) {
                return null;
            }
            String type = i.getType() == null ? "" : i.getType();
            String path = u.getPath() == null ? "" : u.getPath().toLowerCase(java.util.Locale.ROOT);
            if (!type.contains("bittorrent") && !path.endsWith(".torrent")) {
                return null;
            }
            InputStream in = getContext().getContentResolver().openInputStream(u);
            if (in == null) {
                return null;
            }
            File f = new File(getContext().getCacheDir(), "shared-" + System.currentTimeMillis() + ".torrent");
            FileOutputStream fo = new FileOutputStream(f);
            byte[] b = new byte[65536];
            int n;
            long tot = 0;
            while ((n = in.read(b)) > 0 && tot < 30L * 1024 * 1024) {
                fo.write(b, 0, n);
                tot += n;
            }
            fo.close();
            in.close();
            return "foxtorrent:" + f.getAbsolutePath();
        } catch (Exception e) {
            return null;
        }
    }

    private String textOf(Intent i) {
        if (i == null) {
            return null;
        }
        String act = i.getAction();
        String tf = torrentFromIntent(i);
        if (tf != null) {
            i.setAction(Intent.ACTION_MAIN); // nur einmal verarbeiten
            return tf;
        }
        String t = i.getStringExtra("fox_open");
        if (t != null) {
            i.removeExtra("fox_open"); // nur einmal verarbeiten
            return t;
        }
        if (Intent.ACTION_SEND.equals(act)) {
            t = i.getStringExtra(Intent.EXTRA_TEXT);
            if (t == null) {
                CharSequence cs = i.getCharSequenceExtra(Intent.EXTRA_TEXT);
                t = cs == null ? null : cs.toString();
            }
        } else if (Intent.ACTION_VIEW.equals(act)) {
            t = i.getDataString();
        }
        if (t != null) {
            i.setAction(Intent.ACTION_MAIN); // nur einmal verarbeiten
        }
        return t;
    }

    @PluginMethod
    public void getShared(PluginCall call) {
        JSObject o = new JSObject();
        o.put("text", pendingShare == null ? "" : pendingShare);
        pendingShare = null;
        call.resolve(o);
    }

    @PluginMethod
    public void clip(PluginCall call) {
        JSObject o = new JSObject();
        String t = "";
        try {
            ClipboardManager cm = (ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip()) {
                ClipData cd = cm.getPrimaryClip();
                if (cd != null && cd.getItemCount() > 0) {
                    CharSequence cs = cd.getItemAt(0).coerceToText(getContext());
                    if (cs != null) {
                        t = cs.toString();
                    }
                }
            }
        } catch (Exception e) {
            // Zwischenablage nicht lesbar
        }
        o.put("text", t);
        call.resolve(o);
    }

    // ---------------- Internet ----------------

    private static class Req {
        String method = "GET";
        String body = null;
        JSObject headers = new JSObject();
        boolean cookies = false;
    }

    static Req reqOf(JSONObject a) {
        Req r = new Req();
        r.method = a.optString("method", "GET");
        r.body = a.has("body") && !a.isNull("body") ? a.optString("body") : null;
        JSONObject h = a.optJSONObject("headers");
        if (h != null) {
            try {
                r.headers = new JSObject(h.toString());
            } catch (Exception ignored) {
                // ohne Kopfzeilen
            }
        }
        r.cookies = a.optBoolean("cookies", false);
        return r;
    }

    private Req reqOf(PluginCall call) {
        Req r = new Req();
        r.method = call.getString("method", "GET");
        r.body = call.getString("body", null);
        JSObject h = call.getObject("headers", null);
        if (h != null) {
            r.headers = h;
        }
        r.cookies = Boolean.TRUE.equals(call.getBoolean("cookies", false));
        return r;
    }

    private static String webCookies(String url) {
        try {
            String c = CookieManager.getInstance().getCookie(url);
            return c == null ? "" : c;
        } catch (Exception e) {
            return "";
        }
    }

    // Verbindung oeffnen, Weiterleitungen (Kurzlinks) selbst verfolgen
    private static HttpURLConnection open(String url, Req r, String range) throws Exception {
        String u = url;
        String method = r == null ? "GET" : r.method;
        for (int i = 0; i < 8; i++) {
            HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
            c.setConnectTimeout(20000);
            c.setReadTimeout(40000);
            c.setInstanceFollowRedirects(false);
            c.setRequestMethod(method);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Accept-Language", "de-DE,de;q=0.9,en;q=0.8");
            if (r != null) {
                Iterator<String> it = r.headers.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    c.setRequestProperty(k, r.headers.getString(k));
                }
                if (r.cookies) {
                    String ck = webCookies(u);
                    String extra = r.headers.has("Cookie") ? r.headers.getString("Cookie") : "";
                    String all = (ck + (ck.isEmpty() || extra.isEmpty() ? "" : "; ") + extra).trim();
                    if (!all.isEmpty()) {
                        c.setRequestProperty("Cookie", all);
                    }
                }
            }
            if (range != null) {
                c.setRequestProperty("Range", range);
            }
            if (r != null && r.body != null && !"GET".equals(method) && !"HEAD".equals(method)) {
                c.setDoOutput(true);
                byte[] b = r.body.getBytes("UTF-8");
                c.setFixedLengthStreamingMode(b.length);
                OutputStream os = c.getOutputStream();
                os.write(b);
                os.close();
            }
            int code = c.getResponseCode();
            if (code >= 300 && code < 400 && code != 304) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null) {
                    throw new Exception("Weiterleitung ohne Ziel");
                }
                u = new URL(new URL(u), loc).toString();
                if (code == 303 || ((code == 301 || code == 302) && "POST".equals(method))) {
                    method = "GET";
                }
                continue;
            }
            return c;
        }
        throw new Exception("Zu viele Weiterleitungen");
    }

    /** Abruf mit eigenen Kopfzeilen; auch vom Hintergrund-Auftrag benutzt. */
    static JSObject fetch(JSONObject a) throws Exception {
        String url = a.optString("url", "");
        if (!url.startsWith("https://")) {
            throw new Exception("Ungültige Adresse");
        }
        Req r = reqOf(a);
        HttpURLConnection c = null;
        try {
            c = open(url, r, null);
            int code = c.getResponseCode();
            String body = "";
            if (!"HEAD".equals(r.method)) {
                InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                if (in != null) {
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    byte[] buf = new byte[32768];
                    int n;
                    while ((n = in.read(buf)) > 0 && bo.size() < 12000000) {
                        bo.write(buf, 0, n);
                    }
                    in.close();
                    body = bo.toString("UTF-8");
                }
            }
            StringBuilder sc = new StringBuilder();
            List<String> cookies = c.getHeaderFields().get("Set-Cookie");
            if (cookies == null) {
                cookies = c.getHeaderFields().get("set-cookie");
            }
            if (cookies != null) {
                for (String s : cookies) {
                    String p = s.split(";", 2)[0];
                    if (sc.length() > 0) {
                        sc.append("; ");
                    }
                    sc.append(p);
                }
            }
            JSObject o = new JSObject();
            o.put("status", code);
            o.put("body", body);
            o.put("url", c.getURL().toString());
            o.put("cookies", sc.toString());
            o.put("type", c.getContentType() == null ? "" : c.getContentType());
            o.put("length", c.getContentLength());
            return o;
        } catch (Exception e) {
            throw new Exception("Keine Verbindung: " + DownloadEngine.errText(e));
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    @PluginMethod
    public void get(final PluginCall call) {
        final JSObject a = call.getData();
        new Thread(() -> {
            try {
                call.resolve(fetch(a));
            } catch (Exception e) {
                call.reject(e.getMessage());
            }
        }).start();
    }

    // Vorschaubild als data:-Adresse (manche Seiten sperren Bilder in fremden Apps)
    @PluginMethod
    public void image(final PluginCall call) {
        final String url = call.getString("url", "");
        if (url == null || !url.startsWith("https://")) {
            call.reject("Ungueltige Adresse");
            return;
        }
        final Req r = reqOf(call);
        new Thread(new Runnable() {
            @Override
            public void run() {
                HttpURLConnection c = null;
                try {
                    c = open(url, r, null);
                    if (c.getResponseCode() != 200) {
                        throw new Exception("HTTP " + c.getResponseCode());
                    }
                    InputStream in = c.getInputStream();
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    byte[] buf = new byte[32768];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        bo.write(buf, 0, n);
                        if (bo.size() > 4000000) {
                            throw new Exception("zu gross");
                        }
                    }
                    in.close();
                    String type = c.getContentType();
                    if (type == null || !type.startsWith("image/")) {
                        type = "image/jpeg";
                    }
                    JSObject o = new JSObject();
                    o.put("data", "data:" + type.split(";")[0] + ";base64," + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP));
                    call.resolve(o);
                } catch (Exception e) {
                    call.reject(String.valueOf(e.getMessage()));
                } finally {
                    if (c != null) {
                        c.disconnect();
                    }
                }
            }
        }).start();
    }

    // ---------------- Abruf wie im Browser (unsichtbare Seite der jeweiligen Plattform) ----------------
    // Instagram blockt Abrufe, die nicht aus einer echten Webseite kommen. Darum laeuft der Abruf
    // in einer unsichtbaren WebView auf instagram.com, mit allen Cookies und Kopfzeilen eines Browsers.

    static final String DESK_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private WebView hv = null;
    private String hvOrigin = null;
    private boolean hvReady = false;
    private final List<Runnable> hvWait = new ArrayList<>();
    private final HashMap<String, PluginCall> hvCalls = new HashMap<>();
    private int hvSeq = 0;

    public class HvBridge {
        @JavascriptInterface
        public void done(String id, int status, String body) {
            PluginCall c;
            synchronized (hvCalls) {
                c = hvCalls.remove(id);
            }
            if (c != null) {
                JSObject o = new JSObject();
                o.put("status", status);
                o.put("body", body == null ? "" : body);
                c.resolve(o);
            }
        }
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private void ensureHv(Activity act, String origin) {
        if (hv == null) {
            hv = new WebView(act);
            WebSettings st = hv.getSettings();
            st.setJavaScriptEnabled(true);
            st.setDomStorageEnabled(true);
            st.setUserAgentString(DESK_UA);
            CookieManager.getInstance().setAcceptCookie(true);
            CookieManager.getInstance().setAcceptThirdPartyCookies(hv, true);
            hv.addJavascriptInterface(new HvBridge(), "FoxHv");
            hv.setWebViewClient(new WebViewClient() {
                @Override
                public void onPageFinished(WebView view, String url) {
                    if (!hvReady) {
                        hvReady = true;
                        List<Runnable> w = new ArrayList<>(hvWait);
                        hvWait.clear();
                        for (Runnable r : w) {
                            r.run();
                        }
                    }
                }
            });
        }
        if (!origin.equals(hvOrigin)) {
            hvOrigin = origin;
            hvReady = false;
            hv.loadUrl(origin + "/robots.txt");
        }
    }

    @PluginMethod
    public void webFetch(final PluginCall call) {
        final String origin = call.getString("origin", "https://www.instagram.com");
        final String url = call.getString("url", "");
        final String method = call.getString("method", "GET");
        final String body = call.getString("body", null);
        JSObject h = call.getObject("headers", null);
        final String headers = h == null ? "{}" : h.toString();
        final Activity act = getActivity();
        if (act == null || url == null || !url.startsWith(origin + "/")) {
            call.reject("Adresse passt nicht");
            return;
        }
        final String id = "f" + (++hvSeq);
        synchronized (hvCalls) {
            hvCalls.put(id, call);
        }
        final String js = "(function(){var h=" + headers + ";"
                + "try{var m=document.cookie.match(/(?:^|; )csrftoken=([^;]+)/);if(m&&!h['X-CSRFToken'])h['X-CSRFToken']=m[1];}catch(e){}"
                + "fetch(" + JSONObject.quote(url) + ",{method:" + JSONObject.quote(method) + ",headers:h,credentials:'include'"
                + (body != null ? ",body:" + JSONObject.quote(body) : "") + "})"
                + ".then(function(r){return r.text().then(function(t){FoxHv.done('" + id + "',r.status,t);});})"
                + ".catch(function(e){FoxHv.done('" + id + "',0,String(e));});})();";
        act.runOnUiThread(() -> {
            try {
                ensureHv(act, origin);
                Runnable run = () -> hv.evaluateJavascript(js, null);
                if (hvReady) {
                    run.run();
                } else {
                    hvWait.add(run);
                }
            } catch (Throwable e) {
                PluginCall c;
                synchronized (hvCalls) {
                    c = hvCalls.remove(id);
                }
                if (c != null) {
                    c.reject(String.valueOf(e.getMessage()));
                }
            }
        });
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            PluginCall c;
            synchronized (hvCalls) {
                c = hvCalls.remove(id);
            }
            if (c != null) {
                c.reject("Zeitueberschreitung");
            }
        }, 45000);
    }

    // ---------------- Seite im Hintergrund oeffnen und mitlesen ----------------
    // Oeffnet z. B. ein Instagram-Profil unsichtbar wie ein Browser und reicht alle Daten,
    // die die Seite selbst laedt und die "match" enthalten, an die App weiter.

    private WebView gv = null;
    private String gMatch = "";

    public class GrabBridge {
        @JavascriptInterface
        public void data(String text) {
            JSObject o = new JSObject();
            o.put("text", text);
            notifyListeners("grab", o);
        }

        @JavascriptInterface
        public void url(String u) {
            JSObject o = new JSObject();
            o.put("url", u);
            notifyListeners("grabUrl", o);
        }
    }

    private String hookJs() {
        return "(function(){if(window.__foxHook)return;window.__foxHook=1;var M=" + JSONObject.quote(gMatch) + ";"
                + "function send(t){try{if(t&&typeof t==='string'&&t.indexOf(M)>=0)FoxGrab.data(t);}catch(e){}}"
                + "try{var of=window.fetch;window.fetch=function(){return of.apply(this,arguments).then(function(r){try{r.clone().text().then(send).catch(function(){});}catch(e){}return r;});};}catch(e){}"
                + "try{var os=XMLHttpRequest.prototype.send;XMLHttpRequest.prototype.send=function(){var x=this;"
                + "x.addEventListener('load',function(){try{if(!x.responseType||x.responseType==='text')send(x.responseText);else if(x.responseType==='json')send(JSON.stringify(x.response));}catch(e){}});return os.apply(this,arguments);};}catch(e){}"
                + "})();";
    }

    private static final String SCAN_JS = "(function(){try{FoxGrab.url(location.href);var s=document.scripts;for(var i=0;i<s.length;i++){var t=s[i].textContent;"
            + "if(t&&t.indexOf(window.__foxM||'')>=0)FoxGrab.data(t);}}catch(e){}})();";

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface", "RequiresFeature"})
    @PluginMethod
    public void grabStart(final PluginCall call) {
        final String url = call.getString("url", "");
        final String match = call.getString("match", "");
        final Activity act = getActivity();
        if (act == null || url == null || !url.startsWith("https://")) {
            call.reject("Ungueltige Adresse");
            return;
        }
        act.runOnUiThread(() -> {
            try {
                gMatch = match;
                if (gv == null) {
                    gv = new WebView(act);
                    WebSettings st = gv.getSettings();
                    st.setJavaScriptEnabled(true);
                    st.setDomStorageEnabled(true);
                    st.setUserAgentString(DESK_UA);
                    st.setMediaPlaybackRequiresUserGesture(true);
                    st.setLoadsImagesAutomatically(false);
                    CookieManager.getInstance().setAcceptThirdPartyCookies(gv, true);
                    gv.addJavascriptInterface(new GrabBridge(), "FoxGrab");
                    gv.setWebViewClient(new WebViewClient() {
                        @Override
                        public void onPageCommitVisible(WebView view, String u) {
                            view.evaluateJavascript(hookJs(), null);
                        }

                        @Override
                        public void onPageFinished(WebView view, String u) {
                            view.evaluateJavascript(hookJs(), null);
                            view.evaluateJavascript("window.__foxM=" + JSONObject.quote(gMatch) + ";" + SCAN_JS, null);
                            view.postDelayed(() -> {
                                if (gv != null) {
                                    gv.evaluateJavascript(SCAN_JS, null);
                                }
                            }, 2500);
                        }
                    });
                    // hinter der App-Oberflaeche einhaengen, damit die Seite eine echte Groesse hat
                    ViewGroup content = act.findViewById(android.R.id.content);
                    content.addView(gv, 0, new ViewGroup.LayoutParams(dp(act, 420), dp(act, 900)));
                }
                if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    try {
                        HashSet<String> rules = new HashSet<>();
                        rules.add("*");
                        WebViewCompat.addDocumentStartJavaScript(gv, hookJs(), rules);
                    } catch (Throwable ignored) {
                        // aeltere WebView: Haken kommt dann beim Seitenaufbau
                    }
                }
                gv.loadUrl(url);
                call.resolve();
            } catch (Throwable e) {
                call.reject(String.valueOf(e.getMessage()));
            }
        });
    }

    @PluginMethod
    public void grabScroll(final PluginCall call) {
        final Activity act = getActivity();
        if (act == null) {
            call.resolve();
            return;
        }
        act.runOnUiThread(() -> {
            if (gv != null) {
                gv.evaluateJavascript("window.scrollBy(0,-300);setTimeout(function(){window.scrollTo(0,document.documentElement.scrollHeight);},200);", null);
            }
            call.resolve();
        });
    }

    @PluginMethod
    public void grabStop(final PluginCall call) {
        final Activity act = getActivity();
        if (act == null) {
            call.resolve();
            return;
        }
        act.runOnUiThread(() -> {
            if (gv != null) {
                try {
                    ViewGroup content = act.findViewById(android.R.id.content);
                    content.removeView(gv);
                    gv.destroy();
                } catch (Exception ignored) {
                    // egal
                }
                gv = null;
            }
            call.resolve();
        });
    }

    // ---------------- Seite unsichtbar oeffnen und nach Videos durchsuchen ----------------
    // Fuer Seiten, die sich erst mit JavaScript aufbauen: liefert das fertige HTML,
    // eingebettete Player (iframes), Video-Elemente und Video-Adressen, die die Seite laedt.

    private static final String SCAN_PAGE_JS = "(function(){try{var o={u:location.href,t:document.title||'',f:[],v:[]};"
            + "var fr=document.querySelectorAll('iframe');for(var i=0;i<fr.length;i++){var s=fr[i].src||fr[i].getAttribute('data-src')||'';if(s)o.f.push(s);}"
            + "var vs=document.querySelectorAll('video,source');for(var j=0;j<vs.length;j++){var e=vs[j],s2=e.currentSrc||e.src||'';if(s2&&s2.indexOf('blob:')!==0)o.v.push(s2);}"
            + "var h=document.documentElement.outerHTML||'';o.h=h.length>1500000?h.slice(0,1500000):h;return JSON.stringify(o);}catch(x){return '{}';}})()";

    @SuppressLint("SetJavaScriptEnabled")
    @PluginMethod
    public void scanPage(final PluginCall call) {
        final String url = call.getString("url", "");
        final int waitMs = Math.max(1500, Math.min(15000, call.getInt("wait", 5000)));
        final Activity act = getActivity();
        if (act == null || url == null || !(url.startsWith("https://") || url.startsWith("http://"))) {
            call.reject("Ungueltige Adresse");
            return;
        }
        loadAdList();
        act.runOnUiThread(() -> {
            try {
                final WebView w = new WebView(act);
                WebSettings st = w.getSettings();
                st.setJavaScriptEnabled(true);
                st.setDomStorageEnabled(true);
                st.setUserAgentString(UA);
                st.setMediaPlaybackRequiresUserGesture(true);
                st.setLoadsImagesAutomatically(false);
                CookieManager.getInstance().setAcceptThirdPartyCookies(w, true);
                final String pageHost = hostOf(url);
                final org.json.JSONArray net = new org.json.JSONArray();
                final HashSet<String> seen = new HashSet<>();
                final boolean[] done = {false};
                final Runnable[] collect = new Runnable[1];
                collect[0] = () -> {
                    if (done[0]) {
                        return;
                    }
                    done[0] = true;
                    w.evaluateJavascript(SCAN_PAGE_JS, value -> {
                        JSObject o = new JSObject();
                        try {
                            Object v = new org.json.JSONTokener(value == null ? "null" : value).nextValue();
                            if (v instanceof String) {
                                JSONObject r = new JSONObject((String) v);
                                o.put("url", r.optString("u", url));
                                o.put("title", r.optString("t", ""));
                                o.put("html", r.optString("h", ""));
                                org.json.JSONArray f = r.optJSONArray("f");
                                o.put("frames", f == null ? new org.json.JSONArray() : f);
                                org.json.JSONArray vv = r.optJSONArray("v");
                                o.put("videos", vv == null ? new org.json.JSONArray() : vv);
                            }
                        } catch (Exception ignored) {
                            // Seite gibt nichts her
                        }
                        try {
                            synchronized (net) {
                                o.put("net", new org.json.JSONArray(net.toString()));
                            }
                        } catch (Exception ignored) {
                            // egal
                        }
                        try {
                            w.stopLoading();
                            if (w.getParent() != null) {
                                ((ViewGroup) w.getParent()).removeView(w);
                            }
                            w.destroy();
                        } catch (Exception ignored) {
                            // egal
                        }
                        call.resolve(o);
                    });
                };
                w.setWebViewClient(new WebViewClient() {
                    @Override
                    public android.webkit.WebResourceResponse shouldInterceptRequest(WebView view, android.webkit.WebResourceRequest req) {
                        if (req.isForMainFrame()) {
                            return null;
                        }
                        String host = req.getUrl().getHost();
                        if (isAd(host, pageHost)) {
                            return new android.webkit.WebResourceResponse("text/plain", "utf-8", new java.io.ByteArrayInputStream(new byte[0]));
                        }
                        String u = req.getUrl().toString();
                        String path = req.getUrl().getPath() == null ? "" : req.getUrl().getPath();
                        boolean hls = path.toLowerCase(java.util.Locale.ROOT).endsWith(".m3u8");
                        if (MEDIA_EXT.matcher(path).find() && (hls || !SEGMENT.matcher(path).find())) {
                            synchronized (net) {
                                if (seen.add(u) && net.length() < 40) {
                                    try {
                                        JSONObject x = new JSONObject();
                                        x.put("url", u);
                                        x.put("ref", reqHeader(req, "Referer"));
                                        net.put(x);
                                    } catch (Exception ignored) {
                                        // egal
                                    }
                                }
                            }
                        }
                        return null;
                    }

                    @Override
                    public void onPageFinished(WebView view, String u) {
                        if (!done[0]) {
                            view.postDelayed(collect[0], waitMs);
                        }
                    }

                    @Override
                    public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest req) {
                        String s = req.getUrl().toString();
                        return !(s.startsWith("https://") || s.startsWith("http://"));
                    }
                });
                // hinter der App-Oberflaeche einhaengen, damit die Seite eine echte Groesse hat
                ViewGroup content = act.findViewById(android.R.id.content);
                content.addView(w, 0, new ViewGroup.LayoutParams(dp(act, 400), dp(act, 820)));
                w.loadUrl(url);
                w.postDelayed(collect[0], 22000); // Notbremse, falls die Seite nie fertig wird
            } catch (Throwable e) {
                call.reject(String.valueOf(e.getMessage()));
            }
        });
    }

    // ---------------- Browser in der App (Seite durchsuchen, dann "Laden") ----------------

    private WebView bv = null;
    private String bvHost = "";
    private volatile String bvPage = "";
    private volatile String bvTitle = "";
    private final java.util.LinkedHashMap<String, String> bvMedia = new java.util.LinkedHashMap<>();
    private TextView bvFab = null;

    // Medien-Erkennung (wie bei 1DM): Video-/Ton-Adressen, die eine Seite laedt
    private static final Pattern MEDIA_EXT = Pattern.compile("(?i)\\.(mp4|m4v|webm|mkv|mov|flv|3gp|avi|wmv|m3u8|mp3|m4a|aac|ogg|oga|opus|wav|flac)$");
    private static final Pattern SEGMENT = Pattern.compile("(?i)(seg|segment|chunk|frag|fragment|part)[-_]?\\d+|/\\d+\\.(mp4|m4s)$|/init[^/]*$|\\.m4s$");
    // eingebettete Video-Player (Bunny.net Stream), deren Video Fox Loader selbst aufloesen kann
    private static final Pattern EMBED = Pattern.compile("(?i)^https?://((iframe|player)\\.mediadelivery\\.net|video\\.bunnycdn\\.com)/(embed|play)/\\d+/[0-9a-f-]{36}");
    // von welcher Seite eine Adresse angefragt wurde (manche Server liefern nur mit passendem Referer)
    private final Map<String, String> bvRefs = Collections.synchronizedMap(new HashMap<String, String>());

    public class SniffBridge {
        @JavascriptInterface
        public void found(String u, String title) {
            if (title != null && !title.isEmpty()) {
                bvTitle = title;
            }
            sniff(u, "seite");
        }
    }

    private void sniff(String u, String how) {
        sniff(u, how, null);
    }

    private void sniff(String u, String how, String ref) {
        try {
            if (u == null || !(u.startsWith("https://") || u.startsWith("http://"))) {
                return;
            }
            Uri x = Uri.parse(u);
            String path = x.getPath() == null ? "" : x.getPath();
            String host = x.getHost() == null ? "" : x.getHost().toLowerCase();
            if (host.contains("googlevideo.com") || host.contains("doubleclick") || isAd(host, bvHost)) {
                return;
            }
            boolean player = EMBED.matcher(u).find();
            boolean hls = path.toLowerCase().endsWith(".m3u8");
            if (!player) {
                if (!MEDIA_EXT.matcher(path).find()) {
                    return;
                }
                if (!hls && SEGMENT.matcher(path).find()) {
                    return;
                }
            }
            boolean added;
            synchronized (bvMedia) {
                if (bvMedia.containsKey(u) || bvMedia.size() >= 40) {
                    return;
                }
                bvMedia.put(u, player ? "player" : how);
                added = true;
            }
            if (ref != null && !ref.isEmpty()) {
                bvRefs.put(u, ref);
            }
            if (added) {
                updateFab();
            }
        } catch (Exception ignored) {
            // egal
        }
    }

    private static String reqHeader(android.webkit.WebResourceRequest req, String name) {
        try {
            Map<String, String> h = req.getRequestHeaders();
            if (h == null) {
                return "";
            }
            for (Map.Entry<String, String> e : h.entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) {
                    return e.getValue() == null ? "" : e.getValue();
                }
            }
        } catch (Exception ignored) {
            // egal
        }
        return "";
    }

    private static String originOf(String u) {
        try {
            Uri p = Uri.parse(u);
            if (p.getScheme() == null || p.getHost() == null) {
                return "";
            }
            return p.getScheme() + "://" + p.getHost() + (p.getPort() > 0 ? ":" + p.getPort() : "");
        } catch (Exception e) {
            return "";
        }
    }

    private void updateFab() {
        final TextView f = bvFab;
        if (f == null) {
            return;
        }
        final int n;
        synchronized (bvMedia) {
            n = bvMedia.size();
        }
        f.post(() -> {
            f.setText("\uD83C\uDFAC " + n);
            f.setVisibility(n > 0 ? android.view.View.VISIBLE : android.view.View.GONE);
        });
    }

    private static String shortName(String u) {
        try {
            String p = Uri.parse(u).getLastPathSegment();
            if (p == null || p.isEmpty()) {
                return "Datei";
            }
            return p.length() > 40 ? p.substring(0, 37) + "\u2026" : p;
        } catch (Exception e) {
            return "Datei";
        }
    }

    /** Download aus dem Browser an den Download-Manager geben. */
    private String browserGrab(String u, String name, String ext, String mime, String kind, String ua) {
        try {
            JSONObject spec = new JSONObject();
            boolean hls = Uri.parse(u).getPath() != null && Uri.parse(u).getPath().toLowerCase().endsWith(".m3u8");
            spec.put("url", u);
            spec.put("type", hls ? "hls" : "file");
            spec.put("name", name == null ? "" : name);
            spec.put("ext", hls ? "mp4" : (ext == null ? "" : ext));
            if (mime != null && !mime.isEmpty() && !mime.equals("application/octet-stream")) {
                spec.put("mime", mime);
            }
            spec.put("kind", hls ? "video" : (kind == null ? "auto" : kind));
            JSONObject h = new JSONObject();
            h.put("User-Agent", ua == null || ua.isEmpty() ? UA : ua);
            String ref = bvRefs.get(u);
            if (ref != null && !ref.isEmpty()) {
                // so, wie der Player der Seite die Adresse selbst abgefragt hat
                h.put("Referer", ref);
                String org = originOf(ref);
                if (!org.isEmpty()) {
                    h.put("Origin", org);
                }
            } else if (!bvPage.isEmpty()) {
                h.put("Referer", bvPage);
            }
            spec.put("headers", h);
            spec.put("cookies", true);
            JSONObject meta = new JSONObject();
            meta.put("src", "browser");
            meta.put("page", bvPage);
            meta.put("title", bvTitle);
            spec.put("meta", meta.toString());
            if (needStorage()) {
                return null;
            }
            eng().add(spec);
            return name;
        } catch (Exception e) {
            return null;
        }
    }

    private void toastOn(Activity act, String msg) {
        act.runOnUiThread(() -> android.widget.Toast.makeText(act, msg, android.widget.Toast.LENGTH_SHORT).show());
    }

    private void grabFromPage(Activity act, String u, String kind) {
        String title = bvTitle == null ? "" : bvTitle.replaceAll("\\s+", " ").trim();
        String fn = shortName(u);
        String base = fn;
        String ext = "";
        int dot = fn.lastIndexOf('.');
        if (dot > 0) {
            base = fn.substring(0, dot);
            ext = fn.substring(dot + 1).toLowerCase();
        }
        String name = !title.isEmpty() && !"file".equals(kind) ? title : base;
        String r = browserGrab(u, name, ext, "", kind, UA);
        toastOn(act, r == null ? "Download konnte nicht starten" : "\u2B07 Wird geladen \u2013 siehe Downloads");
    }

    // ---- Werbeblocker: blockt Anfragen an bekannte Werbe- und Tracker-Adressen ----
    private static final String[] AD_BUILTIN = {
        "doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google.com", "pagead2.googlesyndication.com",
        "google-analytics.com", "googletagmanager.com", "googletagservices.com", "adnxs.com", "taboola.com", "outbrain.com",
        "criteo.com", "criteo.net", "amazon-adsystem.com", "moatads.com", "pubmatic.com", "rubiconproject.com", "openx.net",
        "smartadserver.com", "adform.net", "adcolony.com", "applovin.com", "scorecardresearch.com", "quantserve.com",
        "exoclick.com", "exosrv.com", "exdynsrv.com", "trafficjunky.net", "trafficjunky.com", "juicyads.com", "popads.net",
        "popcash.net", "propellerads.com", "adsterra.com", "tsyndicate.com", "realsrv.com", "magsrv.com", "a-ads.com",
        "adskeeper.com", "mgid.com", "onclickads.net", "trafficfactory.biz", "traffichaus.com", "ero-advertising.com",
        "adxpansion.com", "plugrush.com", "hilltopads.net", "clickadu.com", "galaksion.com", "adspyglass.com", "bidgear.com",
        "trafficstars.com", "tsyndicate.net", "twinrdsrv.com", "adtng.com", "adsco.re", "clickaine.com", "pemsrv.com",
        "dtscout.com", "dtscdn.com", "highperformanceformat.com", "profitablecpmrate.com", "effectivegatecpm.com",
        "ad-maven.com", "admaven.com", "monetag.com", "rtmark.net", "acint.net", "adsessionserv.com", "lijit.com",
        "zeropark.com", "richpush.co", "pushame.com", "notix.io", "push-sdk.com", "onesignal.com", "yandex.ru/ads",
        "adsrvr.org", "casalemedia.com", "teads.tv", "sharethrough.com", "3lift.com", "bidswitch.net", "media.net",
        "adroll.com", "ads.yahoo.com", "advertising.com", "zedo.com", "revcontent.com", "yieldmo.com", "contextweb.com"
    };
    private static final Set<String> adHosts = Collections.synchronizedSet(new HashSet<String>());
    private static volatile boolean adListLoaded = false;
    private int adCount = 0;

    private void loadAdList() {
        if (adListLoaded) {
            return;
        }
        adListLoaded = true;
        for (String h : AD_BUILTIN) {
            adHosts.add(h);
        }
        new Thread(() -> {
            File f = new File(getContext().getFilesDir(), "adhosts.txt");
            try {
                boolean fresh = f.exists() && System.currentTimeMillis() - f.lastModified() < 7L * 24 * 3600 * 1000;
                if (!fresh) {
                    HttpURLConnection c = open("https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts", null, null);
                    if (c.getResponseCode() == 200) {
                        File tmp = new File(getContext().getFilesDir(), "adhosts.tmp");
                        InputStream in = c.getInputStream();
                        FileOutputStream fo = new FileOutputStream(tmp);
                        byte[] b = new byte[65536];
                        int n;
                        while ((n = in.read(b)) > 0) {
                            fo.write(b, 0, n);
                        }
                        fo.close();
                        in.close();
                        tmp.renameTo(f);
                    }
                    c.disconnect();
                }
            } catch (Exception ignored) {
                // ohne Internet bleibt die eingebaute Liste
            }
            try {
                if (f.exists()) {
                    java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(new FileInputStream(f), "UTF-8"));
                    String line;
                    HashSet<String> tmpSet = new HashSet<>();
                    while ((line = br.readLine()) != null) {
                        if (line.startsWith("0.0.0.0 ")) {
                            String h = line.substring(8).trim();
                            int sp = h.indexOf(' ');
                            if (sp > 0) {
                                h = h.substring(0, sp);
                            }
                            if (!h.isEmpty() && !h.equals("0.0.0.0")) {
                                tmpSet.add(h.toLowerCase());
                            }
                        }
                    }
                    br.close();
                    adHosts.addAll(tmpSet);
                }
            } catch (Exception ignored) {
                // egal
            }
        }).start();
    }

    private boolean isAd(String host, String pageHost) {
        if (host == null) {
            return false;
        }
        String h = host.toLowerCase();
        // die Seite selbst nie blocken
        if (!pageHost.isEmpty() && (h.equals(pageHost) || h.endsWith("." + pageHost))) {
            return false;
        }
        while (true) {
            if (adHosts.contains(h)) {
                return true;
            }
            int dot = h.indexOf('.');
            if (dot < 0 || h.indexOf('.', dot + 1) < 0) {
                return false;
            }
            h = h.substring(dot + 1);
        }
    }

    private static String hostOf(String u) {
        try {
            String h = new URL(u).getHost().toLowerCase();
            return h.replaceFirst("^(www|m|mobile)\\.", "");
        } catch (Exception e) {
            return "";
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @PluginMethod
    public void browse(final PluginCall call) {
        final String url = call.getString("url", "");
        final boolean adblock = !Boolean.FALSE.equals(call.getBoolean("adblock", true));
        final Activity act = getActivity();
        if (act == null || url == null || !url.startsWith("https://")) {
            call.reject("Ungueltige Adresse");
            return;
        }
        if (adblock) {
            loadAdList();
        }
        act.runOnUiThread(() -> {
            try {
                final String[] action = {"close"};
                if (bv == null) {
                    bv = new WebView(act);
                    WebSettings st = bv.getSettings();
                    st.setJavaScriptEnabled(true);
                    st.setDomStorageEnabled(true);
                    st.setUserAgentString(UA);
                    st.setSupportMultipleWindows(false);
                    st.setJavaScriptCanOpenWindowsAutomatically(false);
                    st.setMediaPlaybackRequiresUserGesture(true);
                    CookieManager.getInstance().setAcceptThirdPartyCookies(bv, true);
                    bv.addJavascriptInterface(new SniffBridge(), "FoxSniff");
                }
                if (bv.getParent() != null) {
                    ((ViewGroup) bv.getParent()).removeView(bv);
                }
                String h = hostOf(url);
                if (bv.getUrl() == null || !h.equals(bvHost)) {
                    bvHost = h;
                    bv.clearHistory();
                    bv.loadUrl(url);
                }

                LinearLayout root = new LinearLayout(act);
                root.setOrientation(LinearLayout.VERTICAL);
                root.setBackgroundColor(Color.WHITE);
                LinearLayout bar = new LinearLayout(act);
                bar.setOrientation(LinearLayout.HORIZONTAL);
                bar.setGravity(Gravity.CENTER_VERTICAL);
                bar.setBackgroundColor(Color.rgb(17, 17, 20));
                bar.setPadding(dp(act, 4), dp(act, 6), dp(act, 8), dp(act, 6));
                Button close = new Button(act);
                close.setText("\u2715");
                close.setTextColor(Color.WHITE);
                close.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
                close.setBackgroundColor(Color.TRANSPARENT);
                bar.addView(close, new LinearLayout.LayoutParams(dp(act, 48), dp(act, 46)));
                Button back = new Button(act);
                back.setText("\u2039");
                back.setTextColor(Color.WHITE);
                back.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
                back.setBackgroundColor(Color.TRANSPARENT);
                bar.addView(back, new LinearLayout.LayoutParams(dp(act, 44), dp(act, 46)));
                final TextView t = new TextView(act);
                t.setTextColor(Color.rgb(220, 220, 220));
                t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                t.setMaxLines(1);
                t.setEllipsize(android.text.TextUtils.TruncateAt.END);
                t.setText(bv.getUrl() == null ? url : bv.getUrl());
                bar.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                final TextView shield = new TextView(act);
                shield.setTextColor(Color.rgb(120, 220, 160));
                shield.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                shield.setPadding(dp(act, 6), 0, dp(act, 8), 0);
                shield.setText(adblock ? "\uD83D\uDEE1 " + adCount : "");
                bar.addView(shield);
                Button load = new Button(act);
                load.setText("\u2193 Laden");
                load.setAllCaps(false);
                load.setTextColor(Color.WHITE);
                load.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
                load.setBackgroundColor(Color.rgb(232, 100, 12));
                load.setPadding(dp(act, 14), 0, dp(act, 14), 0);
                bar.addView(load, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(act, 42)));
                root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                android.widget.FrameLayout frame = new android.widget.FrameLayout(act);
                frame.addView(bv, new android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                final TextView fab = new TextView(act);
                android.graphics.drawable.GradientDrawable fbg = new android.graphics.drawable.GradientDrawable();
                fbg.setColor(Color.rgb(232, 100, 12));
                fbg.setCornerRadius(dp(act, 28));
                fab.setBackground(fbg);
                fab.setTextColor(Color.WHITE);
                fab.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
                fab.setPadding(dp(act, 18), dp(act, 12), dp(act, 18), dp(act, 12));
                fab.setElevation(dp(act, 6));
                fab.setVisibility(android.view.View.GONE);
                android.widget.FrameLayout.LayoutParams flp = new android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                flp.gravity = Gravity.BOTTOM | Gravity.END;
                flp.setMargins(0, 0, dp(act, 16), dp(act, 24));
                frame.addView(fab, flp);
                root.addView(frame, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
                bvFab = fab;
                updateFab();
                final String[] outUrl = {null};
                final String[] outRef = {null};

                fab.setOnClickListener(v -> {
                    final List<String> keys;
                    synchronized (bvMedia) {
                        keys = new ArrayList<>(bvMedia.keySet());
                    }
                    if (keys.isEmpty()) {
                        return;
                    }
                    String[] labels = new String[keys.size()];
                    final boolean[] isPlayer = new boolean[keys.size()];
                    for (int i = 0; i < keys.size(); i++) {
                        String u = keys.get(i);
                        String lp = u.toLowerCase();
                        boolean hlsU = lp.contains(".m3u8");
                        boolean aud = lp.matches(".*\\.(mp3|m4a|aac|ogg|oga|opus|wav|flac)(\\?.*)?$");
                        String host = Uri.parse(u).getHost();
                        String how;
                        synchronized (bvMedia) {
                            how = bvMedia.get(u);
                        }
                        isPlayer[i] = "player".equals(how);
                        labels[i] = (isPlayer[i] ? "\u25B6 Eingebetteter Video-Player" : hlsU ? "\uD83D\uDCFA Stream (HLS)" : aud ? "\uD83C\uDFB5 " + shortName(u) : "\uD83C\uDFAC " + shortName(u)) + "  \u00B7  " + (host == null ? "" : host);
                    }
                    new android.app.AlertDialog.Builder(act)
                            .setTitle("Gefundene Medien (" + keys.size() + ") \u2013 antippen zum Laden")
                            .setItems(labels, (dlg, which) -> {
                                if (isPlayer[which]) {
                                    // Player-Seite in Fox Loader aufloesen (Qualitaeten, Titel, Vorschau)
                                    outUrl[0] = keys.get(which);
                                    outRef[0] = bvPage;
                                    action[0] = "load";
                                    ((Dialog) bv.getTag()).dismiss();
                                } else {
                                    grabFromPage(act, keys.get(which), "auto");
                                }
                            })
                            .setNegativeButton("Schlie\u00DFen", null)
                            .show();
                });

                // Dateien, die die Seite zum Herunterladen anbietet (ZIP, APK, PDF ...)
                bv.setDownloadListener((u, ua, cd, mime, len) -> {
                    if (u == null || !(u.startsWith("https://") || u.startsWith("http://"))) {
                        toastOn(act, "Diese Datei erzeugt die Seite selbst, die kann ich nicht laden.");
                        return;
                    }
                    String fn = URLUtil.guessFileName(u, cd, mime);
                    String base = fn;
                    String ext = "";
                    int dot = fn.lastIndexOf('.');
                    if (dot > 0) {
                        base = fn.substring(0, dot);
                        ext = fn.substring(dot + 1).toLowerCase();
                    }
                    String r = browserGrab(u, base, ext, mime, "auto", ua);
                    toastOn(act, r == null ? "Download konnte nicht starten" : "\u2B07 " + fn + " wird geladen \u2013 siehe Downloads");
                });

                // Lange druecken auf Link oder Bild
                bv.setOnLongClickListener(v -> {
                    WebView.HitTestResult hr = bv.getHitTestResult();
                    if (hr == null) {
                        return false;
                    }
                    final String ex = hr.getExtra();
                    int ty = hr.getType();
                    if (ex == null || !(ex.startsWith("https://") || ex.startsWith("http://"))) {
                        return false;
                    }
                    boolean img = ty == WebView.HitTestResult.IMAGE_TYPE || ty == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE;
                    boolean link = ty == WebView.HitTestResult.SRC_ANCHOR_TYPE;
                    if (!img && !link) {
                        return false;
                    }
                    String[] items = img
                            ? new String[]{"Bild speichern", "Bild in Fox Loader \u00F6ffnen", "Bildadresse kopieren"}
                            : new String[]{"In Fox Loader \u00F6ffnen (Video suchen)", "Als Datei laden", "Link kopieren"};
                    new android.app.AlertDialog.Builder(act)
                            .setTitle(shortName(ex))
                            .setItems(items, (dlg, which) -> {
                                if (which == 0 && img) {
                                    grabFromPage(act, ex, "image");
                                } else if (which == 0 || (which == 1 && img)) {
                                    outUrl[0] = ex;
                                    outRef[0] = bvPage;
                                    action[0] = "load";
                                    ((Dialog) bv.getTag()).dismiss();
                                } else if (which == 1) {
                                    grabFromPage(act, ex, "auto");
                                } else {
                                    ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
                                    if (cm != null) {
                                        cm.setPrimaryClip(ClipData.newPlainText("Link", ex));
                                        toastOn(act, "Kopiert");
                                    }
                                }
                            })
                            .show();
                    return true;
                });

                bv.setWebViewClient(new WebViewClient() {
                    @Override
                    public void onPageStarted(WebView view, String u, android.graphics.Bitmap icon) {
                        bvPage = u;
                        bvTitle = "";
                        synchronized (bvMedia) {
                            bvMedia.clear();
                        }
                        bvRefs.clear();
                        updateFab();
                    }

                    @Override
                    public android.webkit.WebResourceResponse shouldInterceptRequest(WebView view, android.webkit.WebResourceRequest req) {
                        if (adblock && !req.isForMainFrame() && isAd(req.getUrl().getHost(), bvHost)) {
                            adCount++;
                            shield.post(() -> shield.setText("\uD83D\uDEE1 " + adCount));
                            return new android.webkit.WebResourceResponse("text/plain", "utf-8", new java.io.ByteArrayInputStream(new byte[0]));
                        }
                        if (!req.isForMainFrame()) {
                            sniff(req.getUrl().toString(), "netz", reqHeader(req, "Referer"));
                        }
                        return null;
                    }

                    @Override
                    public void onPageFinished(WebView view, String u) {
                        bvPage = u;
                        view.evaluateJavascript("(function(){if(window.__foxSniff)return;window.__foxSniff=1;var seen={};"
                                + "function chk(){try{var els=document.querySelectorAll('video,audio,source');for(var i=0;i<els.length;i++){var e=els[i];"
                                + "var u=e.currentSrc||e.src||'';if(u&&u.indexOf('blob:')!==0&&u.indexOf('data:')!==0&&!seen[u]){seen[u]=1;FoxSniff.found(u,document.title||'');}}"
                                + "var fr=document.querySelectorAll('iframe');for(var k=0;k<fr.length;k++){var s=fr[k].src||fr[k].getAttribute('data-src')||'';"
                                + "if(/mediadelivery\\.net\\/(embed|play)\\/|video\\.bunnycdn\\.com\\/(embed|play)\\//.test(s)&&!seen[s]){seen[s]=1;FoxSniff.found(s,document.title||'');}}"
                                + "if(document.title)FoxSniff.found('',document.title);}catch(x){}}chk();setInterval(chk,2500);})();", null);
                        if (adblock) {
                            // uebliche Werbeflaechen ausblenden
                            view.evaluateJavascript("(function(){if(document.getElementById('foxab'))return;var s=document.createElement('style');s.id='foxab';"
                                    + "s.textContent='[id^=\"ad-\"],[id^=\"ads-\"],[class*=\"advert\"],[class*=\"ad-banner\"],[class*=\"adsbox\"],[class*=\"ad-container\"],"
                                    + "[class*=\"sponsor\"],iframe[src*=\"ads\"],ins.adsbygoogle,.exo-native-widget,.remove-ads,#video-ad,.video-ad{display:none!important}';"
                                    + "(document.head||document.documentElement).appendChild(s);})();", null);
                        }
                    }

                    @Override
                    public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest req) {
                        String s = req.getUrl().toString();
                        if (s.startsWith("magnet:")) {
                            onMagnet(act, s);
                            return true;
                        }
                        // keine fremden Apps oder Werbe-Weiterleitungen starten
                        return !(s.startsWith("https://") || s.startsWith("http://"));
                    }

                    @Override
                    public void doUpdateVisitedHistory(WebView view, String u, boolean reload) {
                        t.setText(u);
                        bvPage = u;
                    }
                });

                final Dialog d = new Dialog(act, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
                bv.setTag(d);
                close.setOnClickListener(v -> d.dismiss());
                back.setOnClickListener(v -> {
                    if (bv.canGoBack()) {
                        bv.goBack();
                    }
                });
                load.setOnClickListener(v -> {
                    action[0] = "load";
                    d.dismiss();
                });
                d.setOnKeyListener((di, code, ev) -> {
                    if (code == android.view.KeyEvent.KEYCODE_BACK && ev.getAction() == android.view.KeyEvent.ACTION_UP) {
                        if (bv.canGoBack()) {
                            bv.goBack();
                        } else {
                            d.dismiss();
                        }
                        return true;
                    }
                    return code == android.view.KeyEvent.KEYCODE_BACK;
                });
                d.setOnDismissListener(di -> {
                    bvFab = null;
                    String cu = outUrl[0] != null ? outUrl[0] : bv.getUrl();
                    try {
                        bv.onPause();
                        bv.evaluateJavascript("document.querySelectorAll('video,audio').forEach(function(m){try{m.pause()}catch(e){}})", null);
                        if (bv.getParent() != null) {
                            ((ViewGroup) bv.getParent()).removeView(bv);
                        }
                    } catch (Exception ignored) {
                        // egal
                    }
                    JSObject o = new JSObject();
                    o.put("action", action[0]);
                    o.put("url", cu == null ? "" : cu);
                    o.put("ref", outRef[0] == null ? "" : outRef[0]);
                    call.resolve(o);
                });
                bv.onResume();
                d.setContentView(root);
                d.show();
            } catch (Throwable e) {
                call.reject(String.valueOf(e.getMessage()));
            }
        });
    }

    /** Magnet-Link (Torrent) aus dem Browser. */
    private void onMagnet(Activity act, String magnet) {
        JSObject o = new JSObject();
        o.put("text", magnet);
        notifyListeners("magnet", o, true);
        toastOn(act, "Torrent erkannt \u2013 siehe Downloads");
    }

    // ---------------- Anmeldung (Instagram, Facebook) ----------------

    private static String siteUrl(String site) {
        return "facebook".equals(site) ? "https://www.facebook.com" : "x".equals(site) ? "https://x.com" : "https://www.instagram.com";
    }

    private static boolean loggedIn(String site) {
        String c = webCookies(siteUrl(site));
        return "facebook".equals(site) ? c.contains("c_user=") : "x".equals(site) ? c.contains("auth_token=") : c.contains("sessionid=");
    }

    // Einzelnes Cookie lesen (z. B. ct0 fuer X)
    static String cookieOf(String url, String name) {
        String val = "";
        for (String part : webCookies(url).split(";")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length == 2 && kv[0].equals(name)) {
                val = kv[1];
            }
        }
        return val;
    }

    @PluginMethod
    public void cookie(PluginCall call) {
        JSObject o = new JSObject();
        o.put("value", cookieOf(call.getString("url", "https://x.com"), call.getString("name", "")));
        call.resolve(o);
    }

    static JSObject loginState() {
        JSObject o = new JSObject();
        o.put("instagram", loggedIn("instagram"));
        o.put("facebook", loggedIn("facebook"));
        o.put("x", loggedIn("x"));
        return o;
    }

    @PluginMethod
    public void logins(PluginCall call) {
        call.resolve(loginState());
    }

    // ---------------- Favoriten beobachten ----------------

    /** Regelmaessig im Hintergrund nachsehen, ob Favoriten Neues haben. */
    @PluginMethod
    public void watch(PluginCall call) {
        int h = Boolean.TRUE.equals(call.getBoolean("on", false)) ? Math.max(1, call.getInt("hours", 3)) : 0;
        if (h > 0) {
            needStorage(); // fragt auch nach der Erlaubnis fuer Benachrichtigungen
        }
        try {
            WatchWorker.plan(getContext(), h, Boolean.TRUE.equals(call.getBoolean("wifi", false)));
            call.resolve();
        } catch (Throwable e) {
            call.reject("Hintergrund-Prüfung nicht möglich");
        }
    }

    @PluginMethod
    public void notify(PluginCall call) {
        DownloadService.note(getContext(), call.getString("title", ""), call.getString("text", ""), call.getString("open", ""));
        call.resolve();
    }

    @PluginMethod
    public void logout(PluginCall call) {
        String site = call.getString("site", "instagram");
        String[] domains = "facebook".equals(site)
                ? new String[]{"https://www.facebook.com", "https://m.facebook.com", "https://facebook.com"}
                : "x".equals(site) ? new String[]{"https://x.com", "https://twitter.com"}
                : new String[]{"https://www.instagram.com", "https://instagram.com"};
        String dom = "facebook".equals(site) ? ".facebook.com" : "x".equals(site) ? ".x.com" : ".instagram.com";
        CookieManager cm = CookieManager.getInstance();
        for (String d : domains) {
            String all = cm.getCookie(d);
            if (all == null) {
                continue;
            }
            for (String part : all.split(";")) {
                String name = part.split("=", 2)[0].trim();
                if (name.isEmpty()) {
                    continue;
                }
                String exp = name + "=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/";
                cm.setCookie(d, exp);
                cm.setCookie(d, exp + "; Domain=" + dom);
            }
        }
        cm.flush();
        hvOrigin = null;
        JSObject o = new JSObject();
        o.put("ok", !loggedIn(site));
        call.resolve(o);
    }

    @PluginMethod
    public void login(final PluginCall call) {
        final String site = call.getString("site", "instagram");
        final Activity act = getActivity();
        if (act == null) {
            call.reject("Keine Ansicht");
            return;
        }
        act.runOnUiThread(new Runnable() {
            @SuppressLint("SetJavaScriptEnabled")
            @Override
            public void run() {
                try {
                    final Dialog d = new Dialog(act, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
                    LinearLayout root = new LinearLayout(act);
                    root.setOrientation(LinearLayout.VERTICAL);
                    root.setBackgroundColor(Color.WHITE);

                    LinearLayout bar = new LinearLayout(act);
                    bar.setOrientation(LinearLayout.HORIZONTAL);
                    bar.setGravity(Gravity.CENTER_VERTICAL);
                    bar.setBackgroundColor(Color.rgb(17, 17, 20));
                    int pad = dp(act, 10);
                    bar.setPadding(dp(act, 16), pad, pad, pad);
                    TextView t = new TextView(act);
                    t.setText("facebook".equals(site) ? "Bei Facebook anmelden" : "x".equals(site) ? "Bei X anmelden" : "Bei Instagram anmelden");
                    t.setTextColor(Color.WHITE);
                    t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
                    bar.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                    Button done = new Button(act);
                    done.setText("Fertig");
                    done.setAllCaps(false);
                    done.setTextColor(Color.WHITE);
                    done.setBackgroundColor(Color.rgb(232, 100, 12));
                    bar.addView(done);
                    root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                    final WebView w = new WebView(act);
                    WebSettings s = w.getSettings();
                    s.setJavaScriptEnabled(true);
                    s.setDomStorageEnabled(true);
                    s.setUserAgentString(UA);
                    CookieManager.getInstance().setAcceptCookie(true);
                    CookieManager.getInstance().setAcceptThirdPartyCookies(w, true);
                    w.setWebViewClient(new WebViewClient());
                    root.addView(w, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
                    w.loadUrl("facebook".equals(site) ? "https://m.facebook.com/login/" : "x".equals(site) ? "https://x.com/i/flow/login" : "https://www.instagram.com/accounts/login/");

                    done.setOnClickListener(v -> d.dismiss());
                    d.setOnDismissListener(di -> {
                        CookieManager.getInstance().flush();
                        hvOrigin = null;
                        try {
                            w.destroy();
                        } catch (Exception ignored) {
                            // egal
                        }
                        JSObject o = new JSObject();
                        o.put("ok", loggedIn(site));
                        call.resolve(o);
                    });
                    d.setContentView(root);
                    d.show();
                } catch (Exception e) {
                    call.reject(String.valueOf(e.getMessage()));
                }
            }
        });
    }

    // ---------------- Vorschau (Video/Ton in der App abspielen, ohne zu speichern) ----------------

    @SuppressLint("UnsafeOptInUsageError")
    @PluginMethod
    public void preview(final PluginCall call) {
        final List<JSONObject> items = new ArrayList<>();
        try {
            JSArray arr = call.getArray("items", null);
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    items.add(arr.getJSONObject(i));
                }
            }
            if (items.isEmpty()) {
                JSONObject one = new JSONObject();
                one.put("url", call.getString("url", ""));
                one.put("audio", call.getString("audio", null));
                one.put("title", call.getString("title", "Vorschau"));
                JSObject h = call.getObject("headers", null);
                if (h != null) {
                    one.put("headers", h);
                }
                items.add(one);
            }
        } catch (Exception e) {
            call.reject("Liste nicht lesbar");
            return;
        }
        final int start = Math.max(0, Math.min(items.size() - 1, call.getInt("start", 0)));
        final boolean canLoad = !Boolean.FALSE.equals(call.getBoolean("download", true));
        final boolean cookies = Boolean.TRUE.equals(call.getBoolean("cookies", false));
        final Activity act = getActivity();
        if (act == null) {
            call.reject("Keine Ansicht");
            return;
        }
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    final int n = items.size();
                    final int[] idx = {start};
                    final boolean[] done = new boolean[n];
                    for (int i = 0; i < n; i++) {
                        done[i] = items.get(i).optBoolean("done", false);
                    }
                    final ExoPlayer[] P = new ExoPlayer[1];

                    LinearLayout root = new LinearLayout(act);
                    root.setOrientation(LinearLayout.VERTICAL);
                    root.setBackgroundColor(Color.BLACK);

                    LinearLayout bar = new LinearLayout(act);
                    bar.setOrientation(LinearLayout.HORIZONTAL);
                    bar.setGravity(Gravity.CENTER_VERTICAL);
                    bar.setPadding(dp(act, 6), dp(act, 8), dp(act, 10), dp(act, 8));
                    Button close = new Button(act);
                    close.setText("\u2715");
                    close.setTextColor(Color.WHITE);
                    close.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
                    close.setBackgroundColor(Color.TRANSPARENT);
                    bar.addView(close, new LinearLayout.LayoutParams(dp(act, 52), dp(act, 48)));
                    final TextView t = new TextView(act);
                    t.setTextColor(Color.WHITE);
                    t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                    t.setMaxLines(2);
                    t.setEllipsize(android.text.TextUtils.TruncateAt.END);
                    bar.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                    final Button load = new Button(act);
                    load.setAllCaps(false);
                    load.setTextColor(Color.WHITE);
                    load.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
                    load.setPadding(dp(act, 16), 0, dp(act, 16), 0);
                    if (canLoad) {
                        bar.addView(load, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(act, 44)));
                    }
                    root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                    // Quellen bauen (jede mit eigenen Kopfzeilen; Bild+Ton zusammengesetzt)
                    List<MediaSource> srcs = new ArrayList<>();
                    for (JSONObject it : items) {
                        HashMap<String, String> hdr = new HashMap<>();
                        String ua = UA;
                        JSONObject h = it.optJSONObject("headers");
                        if (h != null) {
                            Iterator<String> ks = h.keys();
                            while (ks.hasNext()) {
                                String k = ks.next();
                                if ("User-Agent".equalsIgnoreCase(k)) {
                                    ua = h.optString(k, UA);
                                } else {
                                    hdr.put(k, h.optString(k, ""));
                                }
                            }
                        }
                        String url = it.optString("url", "");
                        if (cookies) {
                            String ck = webCookies(url);
                            if (!ck.isEmpty()) {
                                hdr.put("Cookie", ck);
                            }
                        }
                        DefaultHttpDataSource.Factory hf = new DefaultHttpDataSource.Factory()
                                .setUserAgent(ua)
                                .setAllowCrossProtocolRedirects(true)
                                .setConnectTimeoutMs(20000)
                                .setReadTimeoutMs(30000)
                                .setDefaultRequestProperties(hdr);
                        ProgressiveMediaSource.Factory pf = new ProgressiveMediaSource.Factory(hf);
                        String upath = Uri.parse(url).getPath();
                        boolean isHls = it.optBoolean("hls", false) || (upath != null && upath.toLowerCase(java.util.Locale.ROOT).endsWith(".m3u8"));
                        MediaSource src = isHls
                                ? new HlsMediaSource.Factory(hf).createMediaSource(MediaItem.fromUri(url))
                                : pf.createMediaSource(MediaItem.fromUri(url));
                        String audio = it.isNull("audio") ? "" : it.optString("audio", "");
                        if (audio.startsWith("https://")) {
                            src = new MergingMediaSource(src, pf.createMediaSource(MediaItem.fromUri(audio)));
                        }
                        srcs.add(src);
                    }
                    final ExoPlayer player = new ExoPlayer.Builder(act).build();
                    P[0] = player;
                    player.setMediaSources(srcs, start, 0);
                    player.setRepeatMode(Player.REPEAT_MODE_ONE);
                    player.prepare();
                    player.setPlayWhenReady(true);

                    final PlayerView pv = new PlayerView(act);
                    pv.setPlayer(player);
                    pv.setKeepScreenOn(true);
                    root.addView(pv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

                    final TextView info = new TextView(act);
                    info.setTextColor(Color.rgb(200, 200, 200));
                    info.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                    info.setGravity(Gravity.CENTER);
                    info.setPadding(dp(act, 16), dp(act, 8), dp(act, 16), dp(act, 14));
                    root.addView(info, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                    final Runnable upd = new Runnable() {
                        @Override
                        public void run() {
                            int i = idx[0];
                            String title = items.get(i).optString("title", "Vorschau");
                            t.setText(n > 1 ? (i + 1) + " / " + n + "  \u00b7  " + title : title);
                            load.setText(done[i] ? "\u2713 Geladen" : "\u2193 Laden");
                            load.setBackgroundColor(done[i] ? Color.rgb(23, 138, 90) : Color.rgb(232, 100, 12));
                            info.setTextColor(Color.rgb(200, 200, 200));
                            info.setText(n > 1 ? "Nach oben wischen = n\u00e4chstes Video \u00b7 nach unten = vorheriges" : "");
                            info.setVisibility(n > 1 ? android.view.View.VISIBLE : android.view.View.GONE);
                        }
                    };
                    upd.run();

                    player.addListener(new Player.Listener() {
                        @Override
                        public void onPlayerError(PlaybackException e) {
                            info.setVisibility(android.view.View.VISIBLE);
                            info.setTextColor(Color.rgb(255, 170, 150));
                            info.setText("Vorschau geht hier nicht (" + e.getErrorCodeName() + "). Laden klappt trotzdem meistens." + (n > 1 ? "\nWeiterwischen zum n\u00e4chsten Video." : ""));
                        }

                        @Override
                        public void onMediaItemTransition(MediaItem mi, int reason) {
                            int c = player.getCurrentMediaItemIndex();
                            if (c >= 0 && c < n) {
                                idx[0] = c;
                                upd.run();
                            }
                        }
                    });

                    final GestureDetector gd = new GestureDetector(act, new GestureDetector.SimpleOnGestureListener() {
                        @Override
                        public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                            if (e1 == null || n < 2) {
                                return false;
                            }
                            float dy = e2.getY() - e1.getY();
                            float dx = e2.getX() - e1.getX();
                            if (Math.abs(dy) < dp(act, 70) || Math.abs(dy) < Math.abs(dx) * 1.3f || Math.abs(vy) < 500) {
                                return false;
                            }
                            int nx = idx[0] + (dy < 0 ? 1 : -1);
                            if (nx < 0 || nx >= n) {
                                info.setVisibility(android.view.View.VISIBLE);
                                info.setTextColor(Color.rgb(255, 210, 120));
                                info.setText(nx < 0 ? "Das ist das erste Video." : "Das war das letzte Video.");
                                return true;
                            }
                            idx[0] = nx;
                            P[0].seekTo(nx, 0);
                            P[0].setPlayWhenReady(true);
                            upd.run();
                            return true;
                        }
                    });

                    final Dialog d = new Dialog(act, android.R.style.Theme_Black_NoTitleBar_Fullscreen) {
                        @Override
                        public boolean dispatchTouchEvent(MotionEvent ev) {
                            if (gd.onTouchEvent(ev)) {
                                MotionEvent c = MotionEvent.obtain(ev);
                                c.setAction(MotionEvent.ACTION_CANCEL);
                                super.dispatchTouchEvent(c);
                                c.recycle();
                                return true;
                            }
                            return super.dispatchTouchEvent(ev);
                        }
                    };

                    close.setOnClickListener(v -> d.dismiss());
                    load.setOnClickListener(v -> {
                        int i = idx[0];
                        if (done[i]) {
                            return;
                        }
                        done[i] = true;
                        upd.run();
                        JSObject o = new JSObject();
                        o.put("index", i);
                        notifyListeners("previewDownload", o);
                    });
                    d.setOnDismissListener(di -> {
                        try {
                            pv.setPlayer(null);
                            player.release();
                        } catch (Exception ignored) {
                            // egal
                        }
                        JSObject o = new JSObject();
                        o.put("action", "close");
                        o.put("index", idx[0]);
                        call.resolve(o);
                    });
                    d.setContentView(root);
                    d.show();
                } catch (Throwable e) {
                    call.reject(String.valueOf(e.getMessage()));
                }
            }
        });
    }

    private static int dp(Context c, int v) {
        return (int) (v * c.getResources().getDisplayMetrics().density + 0.5f);
    }

    // ---------------- Herunterladen ----------------

    @PluginMethod
    public void cancel(PluginCall call) {
        String id = call.getString("id", "");
        cancelled.add(id);
        try {
            eng().cancelByTag(id);
        } catch (Throwable ignored) {
            // egal
        }
        call.resolve();
    }

    private interface Prog {
        void on(long got, long total);
    }

    // Laedt eine Adresse in einen Strom. chunked: in 8-MB-Stuecken (YouTube drosselt sonst).
    private long fetchTo(String id, String url, Req r, boolean chunked, OutputStream out, Prog p) throws Exception {
        long got = 0;
        long total = -1;
        final long CH = 8L * 1024 * 1024;
        byte[] buf = new byte[65536];
        while (true) {
            String range = chunked ? "bytes=" + got + "-" + (got + CH - 1) : null;
            HttpURLConnection c = open(url, r, range);
            try {
                int code = c.getResponseCode();
                if (code == 416 && chunked && got > 0) {
                    break;
                }
                if (code != 200 && code != 206) {
                    throw new Exception("Server antwortet mit " + code + (got > 0 ? " (nach " + (got / 1048576) + " MB)" : ""));
                }
                if (total < 0) {
                    String cr = c.getHeaderField("Content-Range");
                    if (cr != null && cr.contains("/")) {
                        try {
                            total = Long.parseLong(cr.substring(cr.lastIndexOf('/') + 1).trim());
                        } catch (Exception ignored) {
                            total = -1;
                        }
                    }
                    if (total < 0 && code == 200) {
                        total = c.getContentLength();
                    }
                }
                InputStream in = c.getInputStream();
                long part = 0;
                int n;
                long lastT = 0;
                while ((n = in.read(buf)) > 0) {
                    if (cancelled.contains(id)) {
                        in.close();
                        throw new InterruptedException("abgebrochen");
                    }
                    out.write(buf, 0, n);
                    got += n;
                    part += n;
                    long now = System.currentTimeMillis();
                    if (now - lastT > 200) {
                        lastT = now;
                        p.on(got, total);
                    }
                }
                in.close();
                if (!chunked || code == 200 || part < CH || (total > 0 && got >= total)) {
                    break;
                }
            } finally {
                c.disconnect();
            }
        }
        p.on(got, total);
        if (total > 0 && got < total) {
            throw new Exception("Download unvollstaendig");
        }
        if (got == 0) {
            throw new Exception("Leere Datei");
        }
        return got;
    }

    private void progress(String id, int pct, long got, String phase) {
        JSObject p = new JSObject();
        p.put("id", id);
        p.put("got", got);
        p.put("pct", pct);
        p.put("phase", phase);
        notifyListeners("progress", p);
    }

    /** Datei nur zwischenspeichern (z. B. Ton fuer die MP3-Umwandlung in der App). */
    @PluginMethod
    public void download(final PluginCall call) {
        final String id = call.getString("id", "x");
        final String url = call.getString("url", "");
        final String ext = call.getString("ext", "m4a").toLowerCase().replaceAll("[^a-z0-9]", "");
        final boolean chunked = Boolean.TRUE.equals(call.getBoolean("chunked", false));
        final Req r = reqOf(call);
        r.method = "GET";
        r.body = null;
        if (url == null || !url.startsWith("https://")) {
            call.reject("Ungültige Adresse");
            return;
        }
        cancelled.remove(id);
        new Thread(() -> {
            File cf = new File(getContext().getCacheDir(), "conv-" + id.replaceAll("[^A-Za-z0-9_-]", "_") + "." + ext);
            try {
                long size;
                FileOutputStream fo = new FileOutputStream(cf);
                try {
                    size = fetchTo(id, url, r, chunked, fo, (g, t) -> progress(id, t > 0 ? (int) (g * 100 / t) : -1, g, "load"));
                } finally {
                    fo.close();
                }
                JSObject res = new JSObject();
                res.put("path", cf.getAbsolutePath());
                res.put("size", size);
                call.resolve(res);
            } catch (Throwable e) {
                cf.delete();
                call.reject(e instanceof InterruptedException ? "abgebrochen" : DownloadEngine.errText(e));
            } finally {
                cancelled.remove(id);
            }
        }).start();
    }

    // ---------------- Datei stueckweise schreiben (fuer Telegram: Daten kommen aus der App-Seite) ----------------

    private final HashMap<String, Saved> parts = new HashMap<>();
    private final HashMap<String, String[]> partInfo = new HashMap<>();
    private final HashMap<String, long[]> partSize = new HashMap<>();

    @PluginMethod
    public void fileOpen(PluginCall call) {
        String id = call.getString("id", "x");
        String kind = call.getString("kind", "video");
        String ext = call.getString("ext", "mp4").toLowerCase().replaceAll("[^a-z0-9]", "");
        String name = clean(call.getString("name", "fox"));
        if (Build.VERSION.SDK_INT < 29
                && ContextCompat.checkSelfPermission(getContext(), Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            if (getActivity() != null) {
                ActivityCompat.requestPermissions(getActivity(), new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 4711);
            }
            call.reject("storage");
            return;
        }
        try {
            String mime = mimeOf(ext);
            Saved sv = newFile(kind, call.getString("sub", ""), mime, name, ext);
            synchronized (parts) {
                parts.put(id, sv);
                partInfo.put(id, new String[]{mime, name + "." + ext});
                partSize.put(id, new long[]{0});
            }
            call.resolve();
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    @PluginMethod
    public void fileWrite(PluginCall call) {
        String id = call.getString("id", "x");
        Saved sv;
        long[] sz;
        synchronized (parts) {
            sv = parts.get(id);
            sz = partSize.get(id);
        }
        if (sv == null) {
            call.reject("Datei nicht offen");
            return;
        }
        try {
            byte[] b = Base64.decode(call.getString("data", ""), Base64.DEFAULT);
            sv.out.write(b);
            sz[0] += b.length;
            call.resolve();
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    @PluginMethod
    public void fileClose(PluginCall call) {
        String id = call.getString("id", "x");
        Saved sv;
        String[] info;
        long[] sz;
        synchronized (parts) {
            sv = parts.remove(id);
            info = partInfo.remove(id);
            sz = partSize.remove(id);
        }
        if (sv == null) {
            call.reject("Datei nicht offen");
            return;
        }
        try {
            sv.out.close();
            String uri = finish(sv, info[0]);
            JSObject o = new JSObject();
            o.put("uri", uri);
            o.put("mime", info[0]);
            o.put("file", info[1]);
            o.put("size", sz[0]);
            call.resolve(o);
        } catch (Exception e) {
            sv.abort();
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    @PluginMethod
    public void fileAbort(PluginCall call) {
        String id = call.getString("id", "x");
        Saved sv;
        synchronized (parts) {
            sv = parts.remove(id);
            partInfo.remove(id);
            partSize.remove(id);
        }
        if (sv != null) {
            sv.abort();
        }
        call.resolve();
    }

    private static String mimeOf(String ext) {
        switch (ext) {
            case "png":
                return "image/png";
            case "webp":
                return "image/webp";
            case "gif":
                return "image/gif";
            case "jpg":
            case "jpeg":
                return "image/jpeg";
            case "m4a":
                return "audio/mp4";
            case "mp3":
                return "audio/mpeg";
            case "srt":
                return "application/x-subrip";
            case "txt":
                return "text/plain";
            default:
                return "video/mp4";
        }
    }

    private static class Saved {
        Store.Ref ref;
        Context ctx;
        OutputStream out;

        void abort() {
            try {
                if (out != null) {
                    out.close();
                }
            } catch (Exception ignored) {
                // egal
            }
            try {
                Store.delete(ctx, ref.uri, ref.path);
            } catch (Exception ignored) {
                // egal
            }
        }
    }

    private Saved newFile(String kind, String sub, String mime, String name, String ext) throws Exception {
        Saved s = new Saved();
        s.ctx = getContext();
        String k = "image".equals(kind) || "audio".equals(kind) || "file".equals(kind) ? kind : "video";
        s.ref = Store.create(s.ctx, k, sub == null || sub.isEmpty() ? "" : clean(sub), name, ext, mime);
        if (s.ref.path.isEmpty()) {
            s.out = s.ctx.getContentResolver().openOutputStream(Uri.parse(s.ref.uri), "w");
        } else {
            s.out = new FileOutputStream(s.ref.path);
        }
        if (s.out == null) {
            throw new Exception("Datei lässt sich nicht anlegen");
        }
        return s;
    }

    private String finish(Saved s, String mime) {
        Store.finish(s.ctx, s.ref, mime);
        return s.ref.uri;
    }

    // Alle Spuren (Bild + Ton) einer Datei in eine normale MP4 umpacken (ohne Neukodieren)
    @SuppressLint("WrongConstant")
    static void remuxAll(File in, File out) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        MediaMuxer mm = null;
        try {
            ex.setDataSource(in.getAbsolutePath());
            int n = ex.getTrackCount();
            List<Integer> src = new ArrayList<>();
            mm = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            List<Integer> dst = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && (mime.startsWith("video/") || mime.startsWith("audio/"))) {
                    src.add(i);
                    dst.add(mm.addTrack(f));
                }
            }
            if (src.isEmpty()) {
                throw new Exception("Keine Bild- oder Tonspur im Stream");
            }
            mm.start();
            ByteBuffer bb = ByteBuffer.allocate(8 * 1024 * 1024);
            for (int k = 0; k < src.size(); k++) {
                ex.selectTrack(src.get(k));
                ex.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                copy(ex, mm, dst.get(k), bb, 0);
                ex.unselectTrack(src.get(k));
            }
            mm.stop();
        } finally {
            if (mm != null) {
                try {
                    mm.release();
                } catch (Exception ignored) {
                    // egal
                }
            }
            ex.release();
        }
    }

    // Video-Spur aus der einen Datei und Ton-Spur aus der anderen in eine MP4 packen (ohne Neukodieren)
    static void mux(File video, File audio, File out) throws Exception {
        MediaExtractor ev = new MediaExtractor();
        MediaExtractor ea = new MediaExtractor();
        MediaMuxer mm = null;
        try {
            ev.setDataSource(video.getAbsolutePath());
            ea.setDataSource(audio.getAbsolutePath());
            int tv = track(ev, "video/");
            int ta = track(ea, "audio/");
            if (tv < 0) {
                throw new Exception("Keine Bildspur gefunden");
            }
            mm = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            ev.selectTrack(tv);
            MediaFormat fv = ev.getTrackFormat(tv);
            if (fv.containsKey("rotation-degrees")) {
                mm.setOrientationHint(fv.getInteger("rotation-degrees"));
            }
            int ov = mm.addTrack(fv);
            int oa = -1;
            if (ta >= 0) {
                ea.selectTrack(ta);
                oa = mm.addTrack(ea.getTrackFormat(ta));
            }
            mm.start();
            ByteBuffer bb = ByteBuffer.allocate(8 * 1024 * 1024);
            // Streams beginnen oft nicht bei 0. Liegen Bild und Ton nah beieinander, bleibt ihr Abstand erhalten,
            // sonst (z. B. Ton ohne Zeitangabe) beginnt beides gemeinsam am Anfang.
            long bv0 = Math.max(0, ev.getSampleTime());
            long ba0 = oa >= 0 ? Math.max(0, ea.getSampleTime()) : bv0;
            if (Math.abs(bv0 - ba0) < 3000000L) {
                long m0 = Math.min(bv0, ba0);
                bv0 = m0 < 500000L ? 0 : m0;
                ba0 = bv0;
            }
            copy(ev, mm, ov, bb, bv0);
            if (oa >= 0) {
                copy(ea, mm, oa, bb, ba0);
            }
            mm.stop();
        } finally {
            if (mm != null) {
                try {
                    mm.release();
                } catch (Exception ignored) {
                    // egal
                }
            }
            ev.release();
            ea.release();
        }
    }

    private static int track(MediaExtractor e, String prefix) {
        for (int i = 0; i < e.getTrackCount(); i++) {
            String m = e.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (m != null && m.startsWith(prefix)) {
                return i;
            }
        }
        return -1;
    }

    @SuppressLint("WrongConstant")
    private static void copy(MediaExtractor ex, MediaMuxer mm, int outTrack, ByteBuffer bb, long base) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            bb.clear();
            int n = ex.readSampleData(bb, 0);
            if (n < 0) {
                break;
            }
            info.offset = 0;
            info.size = n;
            info.presentationTimeUs = Math.max(0, ex.getSampleTime() - base);
            int f = ex.getSampleFlags();
            info.flags = (f & MediaExtractor.SAMPLE_FLAG_SYNC) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
            mm.writeSampleData(outTrack, bb, info);
            ex.advance();
        }
    }

    private static String clean(String s) {
        String t = s == null ? "" : s.replaceAll("[\\\\/:*?\"<>|\\n\\r\\t]+", " ").trim();
        if (t.length() > 80) {
            t = t.substring(0, 80).trim();
        }
        return t.isEmpty() ? "fox" : t;
    }

    // ---------------- Fertige Dateien ----------------

    @PluginMethod
    public void cacheDelete(PluginCall call) {
        String path = call.getString("path", "");
        File f = new File(path == null ? "" : path);
        try {
            if (f.getCanonicalPath().startsWith(getContext().getCacheDir().getCanonicalPath())) {
                f.delete();
            }
        } catch (Exception ignored) {
            // egal
        }
        call.resolve();
    }

    @PluginMethod
    public void exists(PluginCall call) {
        JSObject o = new JSObject();
        boolean ok = false;
        try {
            Uri u = Uri.parse(call.getString("uri", ""));
            Cursor cur = getContext().getContentResolver().query(u, null, null, null, null);
            if (cur != null) {
                ok = cur.getCount() > 0;
                cur.close();
            }
        } catch (Exception e) {
            ok = false;
        }
        o.put("ok", ok);
        call.resolve(o);
    }

    @PluginMethod
    public void remove(PluginCall call) {
        try {
            Store.delete(getContext(), call.getString("uri", ""), "");
            call.resolve();
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    @PluginMethod
    public void play(PluginCall call) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(Uri.parse(call.getString("uri", "")), call.getString("mime", "video/mp4"));
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
            call.resolve();
        } catch (Exception e) {
            call.reject("Keine App zum Abspielen gefunden");
        }
    }

    @PluginMethod
    public void share(PluginCall call) {
        try {
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType(call.getString("mime", "video/mp4"));
            i.putExtra(Intent.EXTRA_STREAM, Uri.parse(call.getString("uri", "")));
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Intent ch = Intent.createChooser(i, "Teilen");
            ch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            getContext().startActivity(ch);
            call.resolve();
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    @PluginMethod
    public void openUrl(PluginCall call) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(call.getString("url", "")));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
            call.resolve();
        } catch (Exception e) {
            call.reject("Keine App gefunden");
        }
    }
}
