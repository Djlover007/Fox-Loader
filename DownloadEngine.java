package de.foxloader.app;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.webkit.CookieManager;
import android.webkit.MimeTypeMap;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fox Loader Download-Manager (wie 1DM): Dateien in mehreren Teilen gleichzeitig laden,
 * Pause/Fortsetzen (auch nach Neustart), Warteschlange, HLS-Streams, Bild+Ton zusammenfuegen.
 * Laeuft unabhaengig von der Oberflaeche; DownloadService haelt die App im Hintergrund wach.
 */
public class DownloadEngine {

    public interface Listener {
        void onJob(JSONObject job);
    }

    static final String UA = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
    private static final long CHUNK = 8L * 1024 * 1024;   // hoechstens 8 MB pro Anfrage (manche Server drosseln sonst)
    private static final long MIN_PART = 1024L * 1024;     // Teile nicht kleiner als 1 MB

    private static DownloadEngine inst;

    public static synchronized DownloadEngine get(Context c) {
        if (inst == null) {
            inst = new DownloadEngine(c.getApplicationContext());
        }
        return inst;
    }

    static class StopEx extends Exception {
        StopEx() {
            super("gestoppt");
        }
    }

    static class HttpErr extends Exception {
        final int code;

        HttpErr(int code, long after) {
            super("Server antwortet mit " + code + (after > 0 ? " (nach " + (after / 1048576) + " MB)" : ""));
            this.code = code;
        }
    }

    static class Part {
        long start;
        long end;   // einschliesslich; -1 = unbekannt
        long done;

        JSONObject json() throws Exception {
            JSONObject o = new JSONObject();
            o.put("s", start);
            o.put("e", end);
            o.put("d", done);
            return o;
        }

        static Part of(JSONObject o) {
            Part p = new Part();
            p.start = o.optLong("s", 0);
            p.end = o.optLong("e", -1);
            p.done = o.optLong("d", 0);
            return p;
        }

        boolean complete() {
            return end >= 0 && start + done > end;
        }
    }

    static class Job {
        String id;
        String tag = "";
        String type = "file";      // file | hls | mux | torrent
        String url = "";
        String audio = "";
        String name = "";
        String ext = "";
        String kind = "auto";      // auto | video | image | audio | file
        String mime = "";
        String meta = "";
        JSONObject headers = new JSONObject();
        boolean cookies = false;
        String state = "wait";     // wait | run | merge | pause | done | error
        String error = "";
        String note = "";
        String uri = "";
        String path = "";
        long size = -1;
        long sizeA = -1;
        long created;
        long finished;
        boolean resumable = false;
        boolean resumableA = false;
        boolean inited = false;
        int nparts = 8;
        List<Part> parts = new ArrayList<>();
        List<Part> partsA = new ArrayList<>();
        List<String> segs = new ArrayList<>();   // Adresse oder "Adresse<Tab>bytes=a-b"; erst Bild, dann getrennter Ton
        int nv = 0;                 // so viele Stuecke gehoeren zum Bild, der Rest ist Ton
        String init = "";
        String initA = "";
        String sub = "";            // Unterordner (z. B. Name der Seite)
        int code = 0;               // HTTP-Fehler (403 = Adresse abgelaufen)
        boolean now = false;        // trotz Zeitplan sofort laden
        boolean recheck = false;    // neue Adresse bekommen: Groesse nochmal pruefen
        boolean[] segDone = new boolean[0];
        long segBytes = 0;
        // Torrent
        String ih = "";
        JSONArray tfiles = new JSONArray();   // [{p: Pfad, s: Groesse, on: ausgewaehlt, pad: Fuelldatei}]
        JSONArray outs = new JSONArray();     // gespeicherte Dateien [{r: Pfad im Torrent, u: Adresse, f: Datei, s: Groesse, m: Typ}]
        long tdone = 0;
        boolean exporting = false;
        volatile Object th;                   // TorrentHandle, solange er laeuft
        volatile String phase = "";
        volatile int peers = 0;
        volatile int seeds = 0;
        volatile long up = 0;
        volatile long down = 0;
        volatile long[] fprog;
        // nur zur Laufzeit
        volatile boolean stop = false;
        volatile String stopReason = "";
        Thread runner;
        final Set<HttpURLConnection> conns = Collections.synchronizedSet(new HashSet<HttpURLConnection>());   // offene Verbindungen
        final AtomicLong live = new AtomicLong(0);
        double speed = 0;
        long lastBytes = -1;
        long lastT = 0;
        int activeParts = 0;

        long doneBytes() {
            if ("torrent".equals(type)) {
                long l = live.get();
                return l > 0 ? l : tdone;
            }
            if ("hls".equals(type)) {
                return segBytes + Math.max(0, live.get());
            }
            long s = 0;
            for (Part p : parts) {
                s += p.done;
            }
            for (Part p : partsA) {
                s += p.done;
            }
            return s;
        }

        long totalBytes() {
            if ("hls".equals(type)) {
                int n = segDone.length;
                int d = segsDone();
                if (d == 0 || n == 0) {
                    return -1;
                }
                return segBytes * n / d;
            }
            if ("mux".equals(type)) {
                return size > 0 && sizeA > 0 ? size + sizeA : -1;
            }
            return size;
        }

        int segsDone() {
            int d = 0;
            for (boolean b : segDone) {
                if (b) {
                    d++;
                }
            }
            return d;
        }

        JSONObject json(boolean forUi) throws Exception {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("tag", tag);
            o.put("type", type);
            o.put("url", url);
            o.put("audio", audio);
            o.put("name", name);
            o.put("ext", ext);
            o.put("kind", kind);
            o.put("mime", mime);
            o.put("meta", meta);
            o.put("headers", headers);
            o.put("cookies", cookies);
            // haelt gerade an: schon als Pause zeigen und merken
            o.put("state", stop && "run".equals(state) && "pause".equals(stopReason) ? "pause" : state);
            o.put("error", error);
            o.put("note", note);
            o.put("uri", uri);
            o.put("path", path);
            o.put("size", size);
            o.put("sizeA", sizeA);
            o.put("created", created);
            o.put("finished", finished);
            o.put("resumable", resumable);
            o.put("resumableA", resumableA);
            o.put("inited", inited);
            o.put("nparts", nparts);
            o.put("init", init);
            o.put("initA", initA);
            o.put("nv", nv);
            o.put("sub", sub);
            o.put("code", code);
            o.put("now", now);
            o.put("recheck", recheck);
            o.put("segBytes", segBytes);
            o.put("ih", ih);
            o.put("tdone", tdone);
            o.put("exporting", exporting);
            if (forUi) {
                int nf = 0;
                for (int i = 0; i < tfiles.length(); i++) {
                    JSONObject f = tfiles.optJSONObject(i);
                    if (f != null && !f.optBoolean("pad", false)) {
                        nf++;
                    }
                }
                o.put("nfiles", nf);
                o.put("nouts", outs.length());
                o.put("phase", phase);
                o.put("peers", peers);
                o.put("seeds", seeds);
                o.put("up", up);
                o.put("done", doneBytes());
                o.put("total", totalBytes());
                o.put("speed", (long) speed);
                o.put("active", activeParts);
                o.put("segs", segDone.length);
                o.put("segsDone", segsDone());
                o.put("partsN", "hls".equals(type) ? 0 : parts.size());
            } else {
                JSONArray a = new JSONArray();
                for (Part p : parts) {
                    a.put(p.json());
                }
                o.put("parts", a);
                JSONArray b = new JSONArray();
                for (Part p : partsA) {
                    b.put(p.json());
                }
                o.put("partsA", b);
                JSONArray s = new JSONArray();
                for (String x : segs) {
                    s.put(x);
                }
                o.put("segs", s);
                StringBuilder sd = new StringBuilder();
                for (boolean x : segDone) {
                    sd.append(x ? '1' : '0');
                }
                o.put("segDone", sd.toString());
                o.put("tfiles", tfiles);
                o.put("outs", outs);
            }
            return o;
        }

        static Job of(JSONObject o) {
            Job j = new Job();
            j.id = o.optString("id");
            j.tag = o.optString("tag", "");
            j.type = o.optString("type", "file");
            j.url = o.optString("url", "");
            j.audio = o.optString("audio", "");
            j.name = o.optString("name", "");
            j.ext = o.optString("ext", "");
            j.kind = o.optString("kind", "auto");
            j.mime = o.optString("mime", "");
            j.meta = o.optString("meta", "");
            JSONObject h = o.optJSONObject("headers");
            j.headers = h == null ? new JSONObject() : h;
            j.cookies = o.optBoolean("cookies", false);
            j.state = o.optString("state", "wait");
            j.error = o.optString("error", "");
            j.note = o.optString("note", "");
            j.uri = o.optString("uri", "");
            j.path = o.optString("path", "");
            j.size = o.optLong("size", -1);
            j.sizeA = o.optLong("sizeA", -1);
            j.created = o.optLong("created", System.currentTimeMillis());
            j.finished = o.optLong("finished", 0);
            j.resumable = o.optBoolean("resumable", false);
            j.resumableA = o.optBoolean("resumableA", false);
            j.inited = o.optBoolean("inited", false);
            j.nparts = o.optInt("nparts", 8);
            j.init = o.optString("init", "");
            j.initA = o.optString("initA", "");
            j.sub = o.optString("sub", "");
            j.code = o.optInt("code", 0);
            j.now = o.optBoolean("now", false);
            j.recheck = o.optBoolean("recheck", false);
            j.segBytes = o.optLong("segBytes", 0);
            j.ih = o.optString("ih", "");
            j.tdone = o.optLong("tdone", 0);
            j.exporting = o.optBoolean("exporting", false);
            JSONArray tf = o.optJSONArray("tfiles");
            j.tfiles = tf == null ? new JSONArray() : tf;
            JSONArray ou = o.optJSONArray("outs");
            j.outs = ou == null ? new JSONArray() : ou;
            JSONArray a = o.optJSONArray("parts");
            if (a != null) {
                for (int i = 0; i < a.length(); i++) {
                    JSONObject p = a.optJSONObject(i);
                    if (p != null) {
                        j.parts.add(Part.of(p));
                    }
                }
            }
            JSONArray b = o.optJSONArray("partsA");
            if (b != null) {
                for (int i = 0; i < b.length(); i++) {
                    JSONObject p = b.optJSONObject(i);
                    if (p != null) {
                        j.partsA.add(Part.of(p));
                    }
                }
            }
            JSONArray s = o.optJSONArray("segs");
            if (s != null) {
                for (int i = 0; i < s.length(); i++) {
                    j.segs.add(s.optString(i));
                }
            }
            j.nv = o.optInt("nv", j.segs.size());
            String sd = o.optString("segDone", "");
            j.segDone = new boolean[j.segs.size()];
            for (int i = 0; i < j.segDone.length && i < sd.length(); i++) {
                j.segDone[i] = sd.charAt(i) == '1';
            }
            return j;
        }
    }

    final Context ctx;
    private final List<Job> jobs = new ArrayList<>();
    private Listener listener;
    private final File stateFile;
    private final ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor();
    private final AtomicInteger seq = new AtomicInteger(0);
    private long lastSave = 0;
    private volatile boolean dirty = false;

    // Einstellungen
    int defParts = 8;
    int maxActive = 3;
    boolean wifiOnly = false;
    boolean autoResume = true;
    final Throttle throttle = new Throttle();
    boolean schedOn = false;
    String schedFrom = "01:00";
    String schedTo = "06:00";

    /** Tempolimit fuer alle Downloads zusammen. */
    static class Throttle {
        private volatile long rate = 0;   // Bytes pro Sekunde, 0 = ohne Limit
        private long next = 0;

        synchronized void set(long r) {
            rate = Math.max(0, r);
            next = 0;
        }

        long rate() {
            return rate;
        }

        void take(int n) throws InterruptedException {
            if (rate <= 0) {
                return;
            }
            long wait;
            synchronized (this) {
                long now = System.nanoTime();
                long at = Math.max(now, next);
                next = at + n * 1000000000L / Math.max(1, rate);
                wait = (at - now) / 1000000L;
            }
            if (wait > 3) {
                Thread.sleep(wait);
            }
        }
    }

    private DownloadEngine(Context c) {
        ctx = c;
        stateFile = new File(c.getFilesDir(), "dm-jobs.json");
        loadSettings();
        load();
        ticker.scheduleWithFixedDelay(this::tick, 800, 800, TimeUnit.MILLISECONDS);
        watchNetwork();
    }

    public synchronized void setListener(Listener l) {
        listener = l;
    }

    /** Warteschlange anstossen (z. B. beim App-Start: unterbrochene Downloads fortsetzen). */
    public void kick() {
        schedule();
    }

    // ---------------- Zustand speichern / laden ----------------

    private void loadSettings() {
        android.content.SharedPreferences p = ctx.getSharedPreferences("foxdm", Context.MODE_PRIVATE);
        defParts = p.getInt("parts", 8);
        maxActive = p.getInt("maxActive", 3);
        wifiOnly = p.getBoolean("wifiOnly", false);
        autoResume = p.getBoolean("autoResume", true);
        throttle.set(p.getLong("limit", 0));
        if (throttle.rate() > 0) {
            TorrentHub.limit(throttle.rate());
        }
        schedOn = p.getBoolean("schedOn", false);
        schedFrom = p.getString("schedFrom", "01:00");
        schedTo = p.getString("schedTo", "06:00");
    }

    /** Tempolimit (Bytes pro Sekunde, 0 = aus) und Zeitplan (nur in diesem Zeitraum laden). */
    public void limits(long limit, boolean on, String from, String to) {
        throttle.set(limit);
        synchronized (this) {
            schedOn = on;
            schedFrom = from;
            schedTo = to;
        }
        ctx.getSharedPreferences("foxdm", Context.MODE_PRIVATE).edit().putLong("limit", limit)
                .putBoolean("schedOn", on).putString("schedFrom", from).putString("schedTo", to).apply();
        TorrentHub.limit(limit);
        checkWindow();
        SchedReceiver.plan(ctx, this);
        schedule();
    }

    static int minutes(String t) {
        try {
            String[] x = t.split(":");
            return Integer.parseInt(x[0].trim()) * 60 + Integer.parseInt(x[1].trim());
        } catch (Exception e) {
            return 0;
        }
    }

    synchronized boolean inWindow() {
        if (!schedOn) {
            return true;
        }
        int a = minutes(schedFrom);
        int b = minutes(schedTo);
        java.util.Calendar c = java.util.Calendar.getInstance();
        int n = c.get(java.util.Calendar.HOUR_OF_DAY) * 60 + c.get(java.util.Calendar.MINUTE);
        return a == b || (a < b ? n >= a && n < b : n >= a || n < b);
    }

    /** Ausserhalb des Zeitplans laufende Downloads anhalten (ausser "Jetzt laden"). */
    private void checkWindow() {
        if (inWindow()) {
            return;
        }
        synchronized (this) {
            for (Job j : jobs) {
                if (j.runner != null && "run".equals(j.state) && !j.now) {
                    halt(j, "wait");
                }
            }
        }
    }

    synchronized boolean hasWaiting() {
        for (Job j : jobs) {
            if ("wait".equals(j.state)) {
                return true;
            }
        }
        return false;
    }

    public synchronized void config(int parts, int max, boolean wifi, boolean auto) {
        defParts = Math.max(1, Math.min(32, parts));
        maxActive = Math.max(1, Math.min(10, max));
        wifiOnly = wifi;
        autoResume = auto;
        ctx.getSharedPreferences("foxdm", Context.MODE_PRIVATE).edit()
                .putInt("parts", defParts).putInt("maxActive", maxActive)
                .putBoolean("wifiOnly", wifiOnly).putBoolean("autoResume", autoResume).apply();
        schedule();
    }

    private void load() {
        try {
            if (!stateFile.exists()) {
                return;
            }
            byte[] b = new byte[(int) stateFile.length()];
            FileInputStream in = new FileInputStream(stateFile);
            int off = 0;
            int n;
            while (off < b.length && (n = in.read(b, off, b.length - off)) > 0) {
                off += n;
            }
            in.close();
            JSONArray a = new JSONArray(new String(b, 0, off, "UTF-8"));
            for (int i = 0; i < a.length(); i++) {
                Job j = Job.of(a.getJSONObject(i));
                if ("run".equals(j.state) || "merge".equals(j.state)) {
                    j.state = autoResume ? "wait" : "pause";
                }
                jobs.add(j);
            }
        } catch (Exception ignored) {
            // kaputte Datei: neu anfangen
        }
    }

    private final Object saveLock = new Object();

    private void save() {
        synchronized (saveLock) {
            saveNow();
        }
    }

    private void saveNow() {
        try {
            JSONArray a = new JSONArray();
            synchronized (this) {
                for (Job j : jobs) {
                    a.put(j.json(false));
                }
            }
            File tmp = new File(stateFile.getPath() + ".tmp");
            FileOutputStream fo = new FileOutputStream(tmp);
            fo.write(a.toString().getBytes("UTF-8"));
            fo.close();
            tmp.renameTo(stateFile);
            lastSave = System.currentTimeMillis();
            dirty = false;
        } catch (Exception ignored) {
            // egal
        }
    }

    private void emit(Job j) {
        Listener l = listener;
        if (l == null) {
            return;
        }
        try {
            l.onJob(j.json(true));
        } catch (Exception ignored) {
            // egal
        }
    }

    void emitJob(Job j) {
        emit(j);
    }

    void changedJob(Job j) {
        changed(j);
    }

    private void changed(Job j) {
        dirty = true;
        emit(j);
        save();
        updateService();
    }

    // ---------------- Oeffentliche Befehle ----------------

    public synchronized JSONArray list() {
        JSONArray a = new JSONArray();
        for (Job j : jobs) {
            try {
                a.put(j.json(true));
            } catch (Exception ignored) {
                // egal
            }
        }
        return a;
    }

    public String add(JSONObject spec) throws Exception {
        Job j = new Job();
        j.id = "j" + System.currentTimeMillis() + "_" + seq.incrementAndGet();
        j.tag = spec.optString("tag", "");
        j.type = spec.optString("type", "file");
        j.url = spec.optString("url", "");
        j.audio = spec.optString("audio", "");
        j.name = clean(spec.optString("name", ""));
        j.ext = spec.optString("ext", "").toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        j.kind = spec.optString("kind", "auto");
        j.mime = spec.optString("mime", "");
        j.meta = spec.optString("meta", "");
        JSONObject h = spec.optJSONObject("headers");
        j.headers = h == null ? new JSONObject() : h;
        j.cookies = spec.optBoolean("cookies", false);
        j.sub = clean(spec.optString("sub", ""));
        j.now = spec.optBoolean("now", false);
        int np = spec.optInt("parts", 0);
        j.nparts = np > 0 ? Math.min(32, np) : defParts;
        j.created = System.currentTimeMillis();
        if (!"audio".equals(j.kind) && !"video".equals(j.kind) && !"image".equals(j.kind) && !"file".equals(j.kind)) {
            j.kind = "auto";
        }
        if ("torrent".equals(j.type)) {
            j.kind = "file";
            j.ext = "";
            j.ih = magnetHash(j.url);
            if (j.name.isEmpty()) {
                j.name = magnetName(j.url);
            }
            if (j.name.isEmpty()) {
                j.name = "Torrent";
            }
            String b64 = spec.optString("b64", "");
            String file = spec.optString("file", "");
            if (!b64.isEmpty() || !file.isEmpty()) {
                File meta = new File(tempDir(j), "meta.torrent");
                byte[] b;
                if (!b64.isEmpty()) {
                    b = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
                } else {
                    File src = new File(file);
                    b = new byte[(int) Math.min(src.length(), 30L * 1024 * 1024)];
                    FileInputStream in = new FileInputStream(src);
                    int off = 0;
                    int n;
                    while (off < b.length && (n = in.read(b, off, b.length - off)) > 0) {
                        off += n;
                    }
                    in.close();
                    src.delete();
                }
                if (b.length < 20 || b[0] != 'd') {
                    deleteTemp(j);
                    throw new Exception("Das ist keine Torrent-Datei.");
                }
                FileOutputStream fo = new FileOutputStream(meta);
                fo.write(b);
                fo.close();
            }
        }
        synchronized (this) {
            jobs.add(j);
        }
        changed(j);
        schedule();
        return j.id;
    }

    /** Laeuft dieser Torrent schon (gleiche Kennung)? Liefert die Job-ID oder null. */
    public synchronized String findTorrent(String ih) {
        if (ih == null || ih.isEmpty()) {
            return null;
        }
        for (Job j : jobs) {
            if ("torrent".equals(j.type) && ih.equalsIgnoreCase(j.ih) && !"done".equals(j.state)) {
                return j.id;
            }
        }
        return null;
    }

    static String magnetHash(String m) {
        Matcher x = Pattern.compile("(?i)xt=urn:btih:([0-9a-z]+)").matcher(m == null ? "" : m);
        if (!x.find()) {
            return "";
        }
        String h = x.group(1).toLowerCase(Locale.ROOT);
        if (h.length() == 32) {
            h = base32ToHex(h);
        }
        return h.length() == 40 ? h : "";
    }

    static String base32ToHex(String s) {
        String alpha = "abcdefghijklmnopqrstuvwxyz234567";
        StringBuilder bits = new StringBuilder();
        for (char c : s.toCharArray()) {
            int v = alpha.indexOf(c);
            if (v < 0) {
                return "";
            }
            String b = Integer.toBinaryString(v);
            while (b.length() < 5) {
                b = "0" + b;
            }
            bits.append(b);
        }
        StringBuilder hex = new StringBuilder();
        for (int i = 0; i + 4 <= bits.length(); i += 4) {
            hex.append(Integer.toHexString(Integer.parseInt(bits.substring(i, i + 4), 2)));
        }
        return hex.toString();
    }

    static String magnetName(String m) {
        try {
            Matcher x = Pattern.compile("[?&]dn=([^&]+)").matcher(m == null ? "" : m);
            if (x.find()) {
                return clean(java.net.URLDecoder.decode(x.group(1), "UTF-8"));
            }
        } catch (Exception ignored) {
            // egal
        }
        return "";
    }

    /** Dateien eines Torrents mit Fortschritt (fuer die Auswahl in der App). */
    public JSONObject torrentFiles(String id) throws Exception {
        Job j = find(id);
        JSONObject o = new JSONObject();
        JSONArray out = new JSONArray();
        if (j != null) {
            long[] fp = j.fprog;
            for (int i = 0; i < j.tfiles.length(); i++) {
                JSONObject f = j.tfiles.optJSONObject(i);
                if (f == null || f.optBoolean("pad", false)) {
                    continue;
                }
                JSONObject x = new JSONObject();
                x.put("i", i);
                x.put("p", f.optString("p", ""));
                x.put("s", f.optLong("s", 0));
                x.put("on", f.optBoolean("on", true));
                x.put("d", fp != null && i < fp.length ? fp[i] : -1);
                out.put(x);
            }
            o.put("state", j.state);
            o.put("magnet", j.url.startsWith("magnet:") ? j.url : "");
        }
        o.put("files", out);
        return o;
    }

    /** Dateiauswahl eines Torrents aendern (Liste der gewuenschten Datei-Nummern). */
    public String setTorrentFiles(String id, List<Integer> sel) {
        Job j = find(id);
        if (j == null) {
            return "Nicht gefunden";
        }
        if ("done".equals(j.state) || "merge".equals(j.state) || j.exporting) {
            return "Der Torrent ist schon fertig.";
        }
        int on = 0;
        long size = 0;
        synchronized (this) {
            for (int i = 0; i < j.tfiles.length(); i++) {
                JSONObject f = j.tfiles.optJSONObject(i);
                if (f == null || f.optBoolean("pad", false)) {
                    continue;
                }
                if (sel.contains(i)) {
                    on++;
                    size += f.optLong("s", 0);
                }
            }
            if (on == 0) {
                return "Wähle mindestens eine Datei.";
            }
            for (int i = 0; i < j.tfiles.length(); i++) {
                JSONObject f = j.tfiles.optJSONObject(i);
                if (f == null || f.optBoolean("pad", false)) {
                    continue;
                }
                try {
                    f.put("on", sel.contains(i));
                } catch (Exception ignored) {
                    // egal
                }
            }
            j.size = size;
        }
        TorrentHub.apply(j);
        changed(j);
        return "";
    }

    List<String> wantedFiles(Job j) {
        return TorrentHub.wanted(j.tfiles);
    }

    private synchronized Job find(String id) {
        for (Job j : jobs) {
            if (j.id.equals(id)) {
                return j;
            }
        }
        return null;
    }

    /** Laufenden Download anhalten: offene Verbindungen gleich schliessen, statt auf die naechsten Daten zu warten. */
    private void halt(Job j, String reason) {
        j.stopReason = reason;
        j.stop = true;
        final List<HttpURLConnection> l;
        synchronized (j.conns) {
            l = new ArrayList<>(j.conns);
        }
        if (!l.isEmpty()) {
            new Thread(() -> {
                for (HttpURLConnection c : l) {
                    try {
                        c.disconnect();
                    } catch (Throwable ignored) {
                        // war schon zu
                    }
                }
            }).start();
        }
    }

    /** Verbindung ist fertig. */
    private static void bye(Job j, HttpURLConnection c) {
        if (j != null) {
            j.conns.remove(c);
        }
        c.disconnect();
    }

    public void pause(String id) {
        Job j = find(id);
        if (j == null) {
            return;
        }
        synchronized (this) {
            if ("run".equals(j.state) || "merge".equals(j.state)) {
                if ("merge".equals(j.state)) {
                    return; // Zusammenfuegen laeuft nur kurz, nicht unterbrechen
                }
                halt(j, "pause");
            } else if ("wait".equals(j.state)) {
                j.state = "pause";
            } else {
                return;
            }
        }
        changed(j);
    }

    public void resume(String id) {
        resume(id, false);
    }

    public void resume(String id, boolean now) {
        Job j = find(id);
        if (j == null) {
            return;
        }
        synchronized (this) {
            if (j.runner != null && j.stop && "pause".equals(j.stopReason)) {
                // haelt gerade noch an: danach geht es gleich weiter
                j.stopReason = "wait";
                j.now = j.now || now;
                return;
            }
            if (!"pause".equals(j.state) && !"error".equals(j.state) && !(now && "wait".equals(j.state))) {
                return;
            }
            j.state = "wait";
            j.error = "";
            j.code = 0;
            j.note = "";
            if (now) {
                j.now = true;
            }
        }
        changed(j);
        schedule();
    }

    /** Frische Adresse fuer einen Download, dessen Link abgelaufen ist; macht an derselben Stelle weiter. */
    public boolean update(String id, String url, String audio, JSONObject headers) {
        Job j = find(id);
        if (j == null) {
            return false;
        }
        synchronized (this) {
            if (j.runner != null || "done".equals(j.state) || "removed".equals(j.state)) {
                return false;
            }
            if (url != null && !url.isEmpty()) {
                j.url = url;
            }
            if (audio != null) {
                j.audio = audio;
            }
            if (headers != null) {
                j.headers = headers;
            }
            j.recheck = j.inited;
            j.state = "pause";
        }
        resume(id, j.now);
        return true;
    }

    public void pauseAll() {
        List<String> ids = new ArrayList<>();
        synchronized (this) {
            for (Job j : jobs) {
                ids.add(j.id);
            }
        }
        for (String id : ids) {
            pause(id);
        }
    }

    public void resumeAll() {
        List<String> ids = new ArrayList<>();
        synchronized (this) {
            for (Job j : jobs) {
                if ("pause".equals(j.state)) {
                    ids.add(j.id);
                }
            }
        }
        for (String id : ids) {
            resume(id);
        }
    }

    /** Abbrechen: Download stoppen, angefangene Datei loeschen, aus der Liste nehmen. */
    public void cancel(String id) {
        Job j = find(id);
        if (j == null) {
            return;
        }
        boolean running;
        synchronized (this) {
            running = j.runner != null;
            if (running) {
                halt(j, "cancel");
            }
        }
        if (!running) {
            discard(j, true);
        }
    }

    public void cancelByTag(String tag) {
        if (tag == null || tag.isEmpty()) {
            return;
        }
        List<String> ids = new ArrayList<>();
        synchronized (this) {
            for (Job j : jobs) {
                if (tag.equals(j.tag) && !"done".equals(j.state)) {
                    ids.add(j.id);
                }
            }
        }
        for (String id : ids) {
            cancel(id);
        }
    }

    /** Aus der Liste nehmen (fertige behalten ihre Datei, wenn deleteFile=false). */
    public void remove(String id, boolean deleteFile) {
        Job j = find(id);
        if (j == null) {
            return;
        }
        if (j.runner != null) {
            cancel(id);
            return;
        }
        discard(j, deleteFile || !"done".equals(j.state));
    }

    private void discard(Job j, boolean deleteFile) {
        if (deleteFile) {
            deleteOutput(j);
        }
        deleteTemp(j);
        synchronized (this) {
            jobs.remove(j);
        }
        j.state = "removed";
        emit(j);
        save();
        updateService();
        schedule();
    }

    // ---------------- Warteschlange ----------------

    public synchronized int runningCount() {
        int n = 0;
        for (Job j : jobs) {
            if (j.runner != null) {
                n++;
            }
        }
        return n;
    }

    synchronized void schedule() {
        int running = runningCount();
        boolean netOk = !wifiOnly || !isMetered();
        boolean win = inWindow();
        for (Job j : jobs) {
            if (running >= maxActive) {
                break;
            }
            if ("wait".equals(j.state) && j.runner == null) {
                if (!win && !j.now) {
                    String n = "Wartet bis " + schedFrom + " Uhr (Zeitplan)";
                    if (!n.equals(j.note)) {
                        j.note = n;
                        emit(j);
                    }
                    continue;
                }
                if (!netOk) {
                    if (!"Wartet auf WLAN".equals(j.note)) {
                        j.note = "Wartet auf WLAN";
                        emit(j);
                    }
                    continue;
                }
                start(j);
                running++;
            }
        }
        updateService();
    }

    private void start(final Job j) {
        j.state = "run";
        j.error = "";
        j.code = 0;
        j.note = "";
        j.stop = false;
        j.stopReason = "";
        j.lastBytes = -1;
        j.speed = 0;
        Thread t = new Thread(() -> runJob(j), "fox-dm-" + j.id);
        j.runner = t;
        emit(j);
        t.start();
    }

    private void runJob(Job j) {
        try {
            if ("torrent".equals(j.type)) {
                TorrentHub.get().run(this, j);
            } else if ("hls".equals(j.type)) {
                runHls(j);
            } else if ("mux".equals(j.type)) {
                runMux(j);
            } else {
                runFile(j);
            }
            synchronized (this) {
                j.state = "done";
                j.finished = System.currentTimeMillis();
                j.runner = null;
                j.speed = 0;
                j.activeParts = 0;
            }
            changed(j);
            DownloadService.done(ctx, j);
        } catch (Throwable e) {
            boolean weg = false;
            synchronized (this) {
                String reason = j.stopReason;
                boolean stopped = j.stop || e instanceof StopEx;
                j.runner = null;
                j.speed = 0;
                j.activeParts = 0;
                if (stopped && "cancel".equals(reason)) {
                    weg = true;
                } else if (stopped && "wait".equals(reason)) {
                    j.state = "wait";
                    j.note = "";
                } else if (stopped) {
                    j.state = "pause";
                } else {
                    j.state = "error";
                    j.code = e instanceof HttpErr ? ((HttpErr) e).code : 0;
                    j.error = errText(e);
                }
            }
            if (weg) {
                discard(j, true);
                return;
            }
            changed(j);
        } finally {
            j.conns.clear();
            schedule();
        }
    }

    /** Fehlermeldungen, mit denen man etwas anfangen kann. */
    static String errText(Throwable e) {
        String m = e.getMessage() == null ? "" : e.getMessage();
        if (e instanceof java.net.UnknownHostException || m.contains("Unable to resolve host")) {
            return "Adresse nicht gefunden (kein Internet?)";
        }
        if (e instanceof java.net.SocketTimeoutException || m.contains("timeout") || m.contains("timed out")) {
            return "Zeitüberschreitung";
        }
        if (m.contains("ENOSPC") || m.contains("No space left")) {
            return "Der Speicher ist voll.";
        }
        if (m.contains("Connection reset") || m.contains("unexpected end of stream") || m.contains("Software caused connection abort")) {
            return "Verbindung abgebrochen";
        }
        return m.isEmpty() ? e.getClass().getSimpleName() : m;
    }

    // ---------------- Netz ----------------

    private boolean isMetered() {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            return cm != null && cm.isActiveNetworkMetered();
        } catch (Exception e) {
            return false;
        }
    }

    private void watchNetwork() {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null || Build.VERSION.SDK_INT < 24) {
                return;
            }
            cm.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    schedule();
                }

                @Override
                public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                    boolean metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
                    if (wifiOnly && metered) {
                        synchronized (DownloadEngine.this) {
                            for (Job j : jobs) {
                                if (j.runner != null && "run".equals(j.state)) {
                                    halt(j, "wait");
                                }
                            }
                        }
                    } else {
                        schedule();
                    }
                }
            });
        } catch (Exception ignored) {
            // egal
        }
    }

    private long lastWindow = 0;

    private void tick() {
        try {
            long now = System.currentTimeMillis();
            if (schedOn && now - lastWindow > 15000) {
                lastWindow = now;
                if (inWindow()) {
                    schedule();
                } else {
                    checkWindow();
                }
            }
            List<Job> run = new ArrayList<>();
            synchronized (this) {
                for (Job j : jobs) {
                    if (j.runner != null) {
                        run.add(j);
                    }
                }
            }
            for (Job j : run) {
                long b = j.doneBytes();
                if ("torrent".equals(j.type) && "run".equals(j.state)) {
                    j.speed = j.down;
                } else if (j.lastBytes >= 0 && now > j.lastT) {
                    double inst = (b - j.lastBytes) * 1000.0 / (now - j.lastT);
                    j.speed = j.speed <= 0 ? inst : j.speed * 0.6 + inst * 0.4;
                }
                j.lastBytes = b;
                j.lastT = now;
                emit(j);
            }
            if (!run.isEmpty() && (dirty || now - lastSave > 3000)) {
                save();
            }
            if (!run.isEmpty()) {
                updateService();
            }
        } catch (Throwable ignored) {
            // nie abstuerzen
        }
    }

    void updateService() {
        try {
            int running = 0;
            long done = 0;
            long total = 0;
            double speed = 0;
            boolean unknown = false;
            synchronized (this) {
                for (Job j : jobs) {
                    if (j.runner != null) {
                        running++;
                        done += j.doneBytes();
                        long t = j.totalBytes();
                        if (t > 0) {
                            total += t;
                        } else {
                            unknown = true;
                        }
                        speed += j.speed;
                    }
                }
            }
            DownloadService.update(ctx, running, done, unknown ? -1 : total, speed);
        } catch (Throwable ignored) {
            // egal
        }
    }

    // ---------------- Internet ----------------

    HttpURLConnection open(Job j, String url, String range, String method) throws Exception {
        String u = url;
        for (int i = 0; i < 8; i++) {
            HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
            c.setConnectTimeout(20000);
            c.setReadTimeout(30000);
            c.setInstanceFollowRedirects(false);
            c.setRequestMethod(method == null ? "GET" : method);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Accept-Language", "de-DE,de;q=0.9,en;q=0.8");
            c.setRequestProperty("Accept-Encoding", "identity");
            String extraCookie = "";
            if (j != null && j.headers != null) {
                Iterator<String> it = j.headers.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    String v = j.headers.optString(k, "");
                    if (v.isEmpty()) {
                        continue;
                    }
                    if ("Cookie".equalsIgnoreCase(k)) {
                        extraCookie = v;
                    } else {
                        c.setRequestProperty(k, v);
                    }
                }
            }
            String ck = "";
            if (j != null && j.cookies) {
                try {
                    String w = CookieManager.getInstance().getCookie(u);
                    ck = w == null ? "" : w;
                } catch (Exception ignored) {
                    ck = "";
                }
            }
            String all = (ck + (ck.isEmpty() || extraCookie.isEmpty() ? "" : "; ") + extraCookie).trim();
            if (!all.isEmpty()) {
                c.setRequestProperty("Cookie", all);
            }
            if (range != null) {
                c.setRequestProperty("Range", range);
            }
            int code;
            if (j != null) {
                j.conns.add(c);
            }
            try {
                code = c.getResponseCode();
            } catch (Exception e) {
                bye(j, c);
                throw e;
            }
            if (code >= 300 && code < 400 && code != 304) {
                String loc = c.getHeaderField("Location");
                bye(j, c);
                if (loc == null) {
                    throw new Exception("Weiterleitung ohne Ziel");
                }
                u = new URL(new URL(u), loc).toString();
                continue;
            }
            return c;
        }
        throw new Exception("Zu viele Weiterleitungen");
    }

    static long contentLength(HttpURLConnection c) {
        try {
            String v = c.getHeaderField("Content-Length");
            return v == null ? -1 : Long.parseLong(v.trim());
        } catch (Exception e) {
            return -1;
        }
    }

    static class NoRangeEx extends Exception {
        NoRangeEx() {
            super("Server kann nicht fortsetzen");
        }
    }

    static long totalFromRange(String cr) {
        if (cr == null) {
            return -1;
        }
        int s = cr.lastIndexOf('/');
        if (s < 0) {
            return -1;
        }
        String t = cr.substring(s + 1).trim();
        if (t.equals("*")) {
            return -1;
        }
        try {
            return Long.parseLong(t);
        } catch (Exception e) {
            return -1;
        }
    }

    private static final Pattern CD_STAR = Pattern.compile("(?i)filename\\*\\s*=\\s*\"?([\\w-]*)'[^']*'([^;\"]+)");
    private static final Pattern CD_NAME = Pattern.compile("(?i)filename\\s*=\\s*(?:\"((?:[^\"\\\\]|\\\\.)*)\"|([^;]+))");

    private static String percent(String s, String cs) {
        try {
            return java.net.URLDecoder.decode(s.replace("+", "%2B"), cs == null || cs.isEmpty() ? "UTF-8" : cs);
        } catch (Exception e) {
            return s;
        }
    }

    /** Dateiname wie im Browser: Kopfzeile (auch filename*=UTF-8''...), sonst letzter Teil der Adresse. Android selbst kennt die neue Schreibweise nicht. */
    static String fileName(String url, String cd, String mime) {
        String n = "";
        String d = cd == null ? "" : cd;
        Matcher m = CD_STAR.matcher(d);
        if (m.find()) {
            n = percent(m.group(2).trim(), m.group(1));
        }
        if (n.isEmpty()) {
            m = CD_NAME.matcher(d);
            if (m.find()) {
                n = (m.group(1) != null ? m.group(1).replaceAll("\\\\(.)", "$1") : m.group(2)).trim();
                // Kopfzeilen kommen als Latin-1 an, oft steckt UTF-8 darin
                try {
                    String u8 = new String(n.getBytes("ISO-8859-1"), "UTF-8");
                    if (n.matches("(?s).*[\\x80-\\xff].*") && n.matches("(?s)[\\x00-\\xff]*") && u8.indexOf('\ufffd') < 0) {
                        n = u8;
                    }
                } catch (Exception ignored) {
                    // so lassen
                }
                if (n.matches("(?s).*%[0-9A-Fa-f]{2}.*")) {
                    n = percent(n, "");
                }
            }
        }
        if (n.isEmpty()) {
            try {
                String p = new URL(url).getPath();
                while (p.endsWith("/")) {
                    p = p.substring(0, p.length() - 1);
                }
                n = percent(p.substring(p.lastIndexOf('/') + 1), "");
            } catch (Exception e) {
                n = "";
            }
        }
        n = n.replace('\\', '/');
        n = n.substring(n.lastIndexOf('/') + 1).trim();
        if (n.isEmpty()) {
            n = "download";
        }
        String t = mime == null ? "" : mime.split(";")[0].trim().toLowerCase(Locale.ROOT);
        String e = t.isEmpty() || t.equals("application/octet-stream") ? null : MimeTypeMap.getSingleton().getExtensionFromMimeType(t);
        int dot = n.lastIndexOf('.');
        if (dot <= 0 || !n.substring(dot + 1).matches("[A-Za-z0-9]{1,8}")) {
            return n + "." + (e == null || e.isEmpty() ? "bin" : e);
        }
        if (n.matches("(?i).*\\.(php|aspx?|jsp|cgi|do)") && e != null && !e.isEmpty() && !e.startsWith("htm")) {
            return n.substring(0, dot) + "." + e;
        }
        return n;
    }

    /** Prueft eine Adresse: Groesse, Typ, Dateiname, ob Teile/Fortsetzen moeglich sind. */
    JSONObject probe(Job j, String url) throws Exception {
        HttpURLConnection c = open(j, url, "bytes=0-0", "GET");
        try {
            int code = c.getResponseCode();
            JSONObject o = new JSONObject();
            o.put("status", code);
            o.put("url", c.getURL().toString());
            String ct = c.getContentType();
            o.put("type", ct == null ? "" : ct.split(";")[0].trim().toLowerCase(Locale.ROOT));
            String cd = c.getHeaderField("Content-Disposition");
            o.put("disposition", cd == null ? "" : cd);
            long size = -1;
            boolean res = false;
            if (code == 206) {
                size = totalFromRange(c.getHeaderField("Content-Range"));
                res = size > 0;
            } else if (code == 200) {
                size = contentLength(c);
            }
            o.put("size", size);
            o.put("resumable", res);
            o.put("filename", fileName(c.getURL().toString(), cd, ct));
            return o;
        } finally {
            try {
                c.getInputStream().close();
            } catch (Exception ignored) {
                // egal
            }
            bye(j, c);
        }
    }

    // ---------------- Datei-Jobs (mehrere Teile gleichzeitig) ----------------

    private void initFile(Job j) throws Exception {
        JSONObject p = probe(j, j.url);
        int code = p.optInt("status");
        if (code != 200 && code != 206) {
            throw new HttpErr(code, 0);
        }
        j.size = p.optLong("size", -1);
        j.resumable = p.optBoolean("resumable", false);
        String type = p.optString("type", "");
        if (j.mime.isEmpty() && !type.isEmpty() && !type.equals("application/octet-stream")) {
            j.mime = type;
        }
        if (j.name.isEmpty() || j.ext.isEmpty()) {
            String fn = p.optString("filename", "");
            String base = fn;
            String ext = "";
            int dot = fn.lastIndexOf('.');
            if (dot > 0 && dot < fn.length() - 1) {
                base = fn.substring(0, dot);
                ext = fn.substring(dot + 1);
            }
            if (j.name.isEmpty()) {
                j.name = clean(base.isEmpty() ? "download" : base);
            }
            if (j.ext.isEmpty()) {
                j.ext = ext.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
                if (j.ext.isEmpty() && !j.mime.isEmpty()) {
                    String e = MimeTypeMap.getSingleton().getExtensionFromMimeType(j.mime);
                    j.ext = e == null ? "bin" : e;
                }
                if (j.ext.isEmpty()) {
                    j.ext = "bin";
                }
            }
        }
        if (j.mime.isEmpty()) {
            j.mime = mimeOf(j.ext);
        }
        if ("auto".equals(j.kind)) {
            j.kind = kindOf(j.mime);
        }
        j.parts = split(j.size, j.resumable, j.nparts);
        j.inited = true;
        changed(j);
    }

    static List<Part> split(long size, boolean resumable, int n) {
        List<Part> list = new ArrayList<>();
        if (!resumable || size <= 0) {
            Part p = new Part();
            p.start = 0;
            p.end = size > 0 ? size - 1 : -1;
            list.add(p);
            return list;
        }
        int k = (int) Math.max(1, Math.min(n, size / MIN_PART));
        long each = size / k;
        for (int i = 0; i < k; i++) {
            Part p = new Part();
            p.start = i * each;
            p.end = i == k - 1 ? size - 1 : (i + 1) * each - 1;
            list.add(p);
        }
        return list;
    }

    /** Nach neuer Adresse: ist es noch dieselbe Datei (gleiche Groesse)? Sonst von vorn. */
    private List<Part> recheck(Job j, String url, long size, boolean res, List<Part> parts, int n, boolean audio) throws Exception {
        JSONObject p = probe(j, url);
        int code = p.optInt("status");
        if (code != 200 && code != 206) {
            throw new HttpErr(code, 0);
        }
        long ns = p.optLong("size", -1);
        boolean nr = p.optBoolean("resumable", false);
        if (ns == size && (nr || !res)) {
            return parts;
        }
        if (audio) {
            j.sizeA = ns;
            j.resumableA = nr;
        } else {
            j.size = ns;
            j.resumable = nr;
        }
        return split(ns, nr, n);
    }

    private static long endOf(List<Part> parts) {
        long e = 0;
        for (Part p : parts) {
            e = Math.max(e, p.start + p.done);
        }
        return e;
    }

    private void runFile(Job j) throws Exception {
        if (!j.inited || j.parts.isEmpty()) {
            initFile(j);
        } else if (j.recheck) {
            j.parts = recheck(j, j.url, j.size, j.resumable, j.parts, j.nparts, false);
        }
        j.recheck = false;
        Out out = openOut(j);
        try {
            try {
                runParts(j, j.url, j.parts, j.resumable, out.ch);
            } catch (NoRangeEx nr) {
                // Server laesst kein Laden in Teilen zu: in einem Stueck von vorn
                j.resumable = false;
                j.parts = split(j.size, false, 1);
                j.note = "Server erlaubt nur eine Verbindung";
                changed(j);
                runParts(j, j.url, j.parts, false, out.ch);
            }
            if (!j.stop) {
                checkComplete(j, j.parts, j.size);
                try {
                    if (out.ch.size() > endOf(j.parts)) {
                        out.ch.truncate(endOf(j.parts));
                    }
                } catch (Exception ignored) {
                    // manche Speicher koennen nicht kuerzen
                }
            }
        } finally {
            out.close();
        }
        if (j.stop) {
            throw new StopEx();
        }
        finishOut(j);
    }

    private void checkComplete(Job j, List<Part> parts, long size) throws Exception {
        long got = 0;
        for (Part p : parts) {
            got += p.done;
        }
        if (size > 0 && got < size) {
            throw new Exception("Download unvollständig (" + (got / 1048576) + " von " + (size / 1048576) + " MB)");
        }
        if (got == 0) {
            throw new Exception("Leere Datei");
        }
    }

    /** Laedt alle Teile (parallel), schreibt jeweils an die richtige Stelle der Datei. */
    private void runParts(final Job j, final String url, final List<Part> parts, final boolean resumable, final FileChannel ch) throws Exception {
        List<Part> open = new ArrayList<>();
        for (Part p : parts) {
            if (!p.complete()) {
                open.add(p);
            }
        }
        if (!resumable) {
            // ohne Fortsetzen: immer von vorn in einem Stueck
            Part p = parts.get(0);
            p.done = 0;
            j.activeParts = 1;
            runPart(j, url, p, false, ch);
            return;
        }
        if (open.isEmpty()) {
            return;
        }
        final Exception[] err = {null};
        final AtomicInteger active = new AtomicInteger(0);
        List<Thread> ts = new ArrayList<>();
        for (final Part p : open) {
            Thread t = new Thread(() -> {
                active.incrementAndGet();
                j.activeParts = active.get();
                try {
                    runPart(j, url, p, true, ch);
                } catch (Exception e) {
                    synchronized (err) {
                        if (err[0] == null) {
                            err[0] = e;
                        }
                    }
                    j.stopReason = j.stopReason.isEmpty() ? "error" : j.stopReason;
                    j.stop = true;   // ein Teil kaputt: andere anhalten, Fehler melden
                } finally {
                    j.activeParts = active.decrementAndGet();
                }
            });
            ts.add(t);
            t.start();
        }
        for (Thread t : ts) {
            t.join();
        }
        if (err[0] != null && !"pause".equals(j.stopReason) && !"cancel".equals(j.stopReason) && !"wait".equals(j.stopReason)) {
            j.stop = false;
            throw err[0];
        }
    }

    private void runPart(Job j, String url, Part p, boolean resumable, FileChannel ch) throws Exception {
        byte[] buf = new byte[65536];
        int fails = 0;
        while (!j.stop) {
            long from = p.start + p.done;
            if (p.end >= 0 && from > p.end) {
                return;
            }
            String range = null;
            if (resumable) {
                long to = from + CHUNK - 1;
                if (p.end >= 0) {
                    to = Math.min(p.end, to);
                }
                range = "bytes=" + from + "-" + to;
            }
            HttpURLConnection c = null;
            long got = 0;
            try {
                c = open(j, url, range, "GET");
                int code = c.getResponseCode();
                if (code == 416 && p.end < 0) {
                    return;
                }
                if (resumable && code == 200 && from > 0) {
                    throw new NoRangeEx();
                }
                if (code != 200 && code != 206) {
                    throw new HttpErr(code, j.doneBytes());
                }
                if (!resumable && p.end < 0) {
                    long cl = contentLength(c);
                    if (cl > 0) {
                        p.end = cl - 1;
                        if (j.size <= 0 && j.parts.size() == 1 && j.parts.get(0) == p) {
                            j.size = cl;
                        }
                    }
                }
                InputStream in = c.getInputStream();
                int n;
                while (!j.stop && (n = in.read(buf)) > 0) {
                    long pos = p.start + p.done;
                    int len = n;
                    if (p.end >= 0 && pos + len - 1 > p.end) {
                        len = (int) (p.end - pos + 1);
                    }
                    if (len <= 0) {
                        break;
                    }
                    throttle.take(len);
                    int w = 0;
                    while (w < len) {
                        w += ch.write(ByteBuffer.wrap(buf, w, len - w), pos + w);
                    }
                    p.done += len;
                    got += len;
                    if (p.end >= 0 && p.start + p.done > p.end) {
                        break;
                    }
                }
                try {
                    in.close();
                } catch (Exception ignored) {
                    // egal
                }
                if (j.stop) {
                    return;
                }
                if (resumable) {
                    fails = 0;
                }
                if (!resumable) {
                    if (p.end < 0) {
                        p.end = p.start + p.done - 1;
                    }
                    if (p.end >= 0 && p.start + p.done <= p.end) {
                        throw new Exception("Verbindung abgebrochen");
                    }
                    return;
                }
                if (got == 0) {
                    if (p.end < 0) {
                        p.end = p.start + p.done - 1;
                        return;
                    }
                    throw new Exception("Leere Antwort");
                }
                if (p.end < 0 && got < CHUNK) {
                    p.end = p.start + p.done - 1;
                    return;
                }
            } catch (Exception e) {
                if (j.stop) {
                    return;
                }
                if (e instanceof NoRangeEx) {
                    throw e;
                }
                if (e instanceof HttpErr) {
                    int code = ((HttpErr) e).code;
                    if (code == 401 || code == 403 || code == 404 || code == 410) {
                        throw e;
                    }
                }
                if (!resumable) {
                    p.done = 0;   // ohne Fortsetzen: neu von vorn
                } else if (got > 0) {
                    fails = 0;    // es kam etwas an: weiter versuchen
                }
                fails++;
                if (fails > 6) {
                    throw e;
                }
                long wait = Math.min(30000, 500L << fails);
                long until = System.currentTimeMillis() + wait;
                while (!j.stop && System.currentTimeMillis() < until) {
                    Thread.sleep(200);
                }
            } finally {
                if (c != null) {
                    bye(j, c);
                }
            }
        }
    }

    // ---------------- Bild + Ton getrennt (YouTube, Reddit) ----------------

    private void runMux(Job j) throws Exception {
        File dir = tempDir(j);
        File fv = new File(dir, "video.part");
        File fa = new File(dir, "audio.part");
        if (!j.inited) {
            JSONObject pv = probe(j, j.url);
            int cv = pv.optInt("status");
            if (cv != 200 && cv != 206) {
                throw new HttpErr(cv, 0);
            }
            j.size = pv.optLong("size", -1);
            j.resumable = pv.optBoolean("resumable", false);
            JSONObject pa = probe(j, j.audio);
            int ca = pa.optInt("status");
            if (ca != 200 && ca != 206) {
                throw new HttpErr(ca, 0);
            }
            j.sizeA = pa.optLong("size", -1);
            j.resumableA = pa.optBoolean("resumable", false);
            j.parts = split(j.size, j.resumable, Math.max(1, j.nparts / 2));
            j.partsA = split(j.sizeA, j.resumableA, Math.max(1, j.nparts / 2));
            if (j.ext.isEmpty()) {
                j.ext = "mp4";
            }
            if (j.mime.isEmpty()) {
                j.mime = "video/mp4";
            }
            if ("auto".equals(j.kind)) {
                j.kind = "video";
            }
            j.inited = true;
            changed(j);
        } else if (j.recheck) {
            int half = Math.max(1, j.nparts / 2);
            j.parts = recheck(j, j.url, j.size, j.resumable, j.parts, half, false);
            j.partsA = recheck(j, j.audio, j.sizeA, j.resumableA, j.partsA, half, true);
        }
        j.recheck = false;
        partsTo(j, fv, j.url, j.parts, j.resumable, j.size);
        partsTo(j, fa, j.audio, j.partsA, j.resumableA, j.sizeA);
        j.state = "merge";
        emit(j);
        File out = new File(dir, "out.mp4");
        LoaderPlugin.mux(fv, fa, out);
        copyToOut(j, out);
        deleteTemp(j);
    }

    private void partsTo(Job j, File f, String url, List<Part> parts, boolean resumable, long size) throws Exception {
        if (!f.exists()) {
            for (Part p : parts) {
                p.done = 0;
            }
        }
        RandomAccessFile r = new RandomAccessFile(f, "rw");
        try {
            runParts(j, url, parts, resumable, r.getChannel());
            if (!j.stop) {
                checkComplete(j, parts, size);
                if (r.length() > endOf(parts)) {
                    r.setLength(endOf(parts));
                }
            }
        } finally {
            r.close();
        }
        if (j.stop) {
            throw new StopEx();
        }
    }

    // ---------------- HLS-Streams (viele Stuecke) ----------------

    private String readText(Job j, String url) throws Exception {
        HttpURLConnection c = open(j, url, null, "GET");
        try {
            int code = c.getResponseCode();
            if (code != 200) {
                throw new HttpErr(code, 0);
            }
            InputStream in = c.getInputStream();
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[16384];
            int n;
            while ((n = in.read(b)) > 0 && bo.size() < 8000000) {
                bo.write(b, 0, n);
            }
            in.close();
            return bo.toString("UTF-8") + "\n#URL " + c.getURL().toString();
        } finally {
            bye(j, c);
        }
    }

    /** Eigenschaften einer Zeile wie #EXT-X-MEDIA:TYPE=AUDIO,URI="..." */
    static java.util.HashMap<String, String> attrs(String line) {
        java.util.HashMap<String, String> o = new java.util.HashMap<>();
        Matcher m = Pattern.compile("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)").matcher(line.substring(line.indexOf(':') + 1));
        while (m.find()) {
            String v = m.group(2);
            if (v.length() >= 2 && v.startsWith("\"")) {
                v = v.substring(1, v.length() - 1);
            }
            o.put(m.group(1), v);
        }
        return o;
    }

    /** Hauptliste: beste Stufe und dazu den getrennten Ton (falls es einen gibt). */
    static String[] pickMaster(String pl, String base) throws Exception {
        String[] ls = pl.split("\n");
        long best = -1;
        String pick = null;
        String group = "";
        for (int i = 0; i < ls.length; i++) {
            if (!ls[i].startsWith("#EXT-X-STREAM-INF")) {
                continue;
            }
            int k = i + 1;
            while (k < ls.length && (ls[k].trim().isEmpty() || ls[k].startsWith("#"))) {
                k++;
            }
            if (k >= ls.length) {
                continue;
            }
            java.util.HashMap<String, String> a = attrs(ls[i].trim());
            long bw = 0;
            try {
                bw = Long.parseLong(a.get("BANDWIDTH"));
            } catch (Exception ignored) {
                // ohne Angabe
            }
            if (bw > best) {
                best = bw;
                pick = ls[k].trim();
                group = a.get("AUDIO") == null ? "" : a.get("AUDIO");
            }
        }
        if (pick == null) {
            throw new Exception("Stream-Liste leer");
        }
        String audio = "";
        int rank = -1;
        if (!group.isEmpty()) {
            for (String l : ls) {
                if (!l.startsWith("#EXT-X-MEDIA:")) {
                    continue;
                }
                java.util.HashMap<String, String> a = attrs(l.trim());
                if (!"AUDIO".equals(a.get("TYPE")) || !group.equals(a.get("GROUP-ID")) || a.get("URI") == null) {
                    continue;
                }
                int r = "YES".equals(a.get("DEFAULT")) ? 2 : "YES".equals(a.get("AUTOSELECT")) ? 1 : 0;
                if (r > rank) {
                    rank = r;
                    audio = new URL(new URL(base), a.get("URI")).toString();
                }
            }
        }
        return new String[]{new URL(new URL(base), pick).toString(), audio};
    }

    private static String range(String v, String u, java.util.HashMap<String, Long> off) {
        Matcher m = Pattern.compile("^(\\d+)(?:@(\\d+))?").matcher(v.trim());
        if (!m.find()) {
            return "";
        }
        long n = Long.parseLong(m.group(1));
        Long last = off.get(u);
        long o = m.group(2) != null ? Long.parseLong(m.group(2)) : last == null ? 0 : last;
        off.put(u, o + n);
        return "\tbytes=" + o + "-" + (o + n - 1);
    }

    /** Stueckliste lesen; out[0] = Kopfstueck, segs = Stuecke. */
    static String parseMedia(String pl, String base, List<String> segs) throws Exception {
        if (pl.contains("#EXT-X-KEY") && Pattern.compile("METHOD=(?!NONE)").matcher(pl).find()) {
            throw new Exception("Der Stream ist verschlüsselt, das geht leider nicht.");
        }
        String init = "";
        String br = null;
        java.util.HashMap<String, Long> off = new java.util.HashMap<>();
        for (String line : pl.split("\n")) {
            String l = line.trim();
            if (l.startsWith("#EXT-X-MAP")) {
                java.util.HashMap<String, String> a = attrs(l);
                if (a.get("URI") != null && init.isEmpty()) {
                    String u = new URL(new URL(base), a.get("URI")).toString();
                    init = u + (a.get("BYTERANGE") == null ? "" : range(a.get("BYTERANGE"), u, off));
                }
            } else if (l.startsWith("#EXT-X-BYTERANGE:")) {
                br = l.substring(17);
            } else if (!l.isEmpty() && !l.startsWith("#")) {
                String u = new URL(new URL(base), l).toString();
                segs.add(u + (br == null ? "" : range(br, u, off)));
                br = null;
            }
        }
        return init;
    }

    private static String baseOf(String pl) {
        return pl.substring(pl.lastIndexOf("\n#URL ") + 6).trim();
    }

    private void initHls(Job j) throws Exception {
        String pl = readText(j, j.url);
        String audio = j.audio;
        if (!pl.contains("#EXTM3U")) {
            throw new Exception("Das ist keine Stream-Liste.");
        }
        if (pl.contains("#EXT-X-STREAM-INF")) {
            String[] m = pickMaster(pl, baseOf(pl));
            pl = readText(j, m[0]);
            if (audio.isEmpty()) {
                audio = m[1];
            }
        }
        List<String> v = new ArrayList<>();
        String init = parseMedia(pl, baseOf(pl), v);
        if (v.isEmpty()) {
            throw new Exception("Keine Stream-Stücke gefunden");
        }
        int nv = v.size();
        String initA = "";
        if (!audio.isEmpty()) {
            String pa = readText(j, audio);
            initA = parseMedia(pa, baseOf(pa), v);
        }
        // nach neuer Adresse: gleiche Stueckzahl -> Geladenes behalten
        boolean same = j.recheck && j.segs.size() == v.size() && j.nv == nv;
        synchronized (this) {
            j.segs = v;
            j.nv = nv;
            j.init = init;
            j.initA = initA;
            if (!same) {
                j.segDone = new boolean[v.size()];
                j.segBytes = 0;
            }
        }
        if (j.ext.isEmpty()) {
            j.ext = "mp4";
        }
        if (j.mime.isEmpty()) {
            j.mime = "video/mp4";
        }
        if ("auto".equals(j.kind)) {
            j.kind = "video";
        }
        j.inited = true;
        j.recheck = false;
        changed(j);
    }

    void fetchWhole(Job j, String seg, File f) throws Exception {
        int tab = seg.indexOf('\t');
        String url = tab > 0 ? seg.substring(0, tab) : seg;
        String range = tab > 0 ? seg.substring(tab + 1) : null;
        long from = 0;
        long want = -1;
        if (range != null) {
            String[] x = range.substring(range.indexOf('=') + 1).split("-");
            from = Long.parseLong(x[0]);
            want = Long.parseLong(x[1]) - from + 1;
        }
        int fails = 0;
        while (true) {
            if (j.stop) {
                throw new StopEx();
            }
            HttpURLConnection c = null;
            long got = 0;
            try {
                c = open(j, url, range, "GET");
                int code = c.getResponseCode();
                if (code != 200 && code != 206) {
                    throw new HttpErr(code, 0);
                }
                InputStream in = c.getInputStream();
                if (range != null && code == 200) {
                    // Server ignoriert den Bereich: bis zur richtigen Stelle ueberspringen
                    long sk = from;
                    byte[] d = new byte[65536];
                    int r;
                    while (sk > 0 && (r = in.read(d, 0, (int) Math.min(d.length, sk))) > 0) {
                        sk -= r;
                    }
                }
                File tmp = new File(f.getPath() + ".tmp");
                FileOutputStream fo = new FileOutputStream(tmp);
                byte[] b = new byte[65536];
                int n;
                while ((n = in.read(b)) > 0) {
                    if (j.stop) {
                        fo.close();
                        in.close();
                        tmp.delete();
                        throw new StopEx();
                    }
                    if (want >= 0 && got + n > want) {
                        n = (int) (want - got);
                    }
                    if (n <= 0) {
                        break;
                    }
                    throttle.take(n);
                    fo.write(b, 0, n);
                    got += n;
                    j.live.addAndGet(n);
                }
                fo.close();
                in.close();
                long cl = want >= 0 ? want : contentLength(c);
                if (cl > 0 && got < cl) {
                    tmp.delete();
                    throw new Exception("Stück unvollständig");
                }
                tmp.renameTo(f);
                j.live.addAndGet(-got);
                return;
            } catch (StopEx s) {
                j.live.addAndGet(-got);
                throw s;
            } catch (Exception e) {
                j.live.addAndGet(-got);
                if (j.stop) {
                    throw new StopEx();
                }
                if (e instanceof HttpErr) {
                    int code = ((HttpErr) e).code;
                    if (code == 401 || code == 403 || code == 404 || code == 410) {
                        throw e;
                    }
                }
                fails++;
                if (fails > 4) {
                    throw e;
                }
                Thread.sleep(700L * fails);
            } finally {
                if (c != null) {
                    bye(j, c);
                }
            }
        }
    }

    private void runHls(final Job j) throws Exception {
        if (!j.inited || j.segs.isEmpty() || j.recheck) {
            initHls(j);
        }
        final File dir = tempDir(j);
        final File initF = new File(dir, "init.seg");
        final File initFA = new File(dir, "initA.seg");
        if (!j.init.isEmpty() && !initF.exists()) {
            fetchWhole(j, j.init, initF);
        }
        if (!j.initA.isEmpty() && !initFA.exists()) {
            fetchWhole(j, j.initA, initFA);
        }
        final AtomicInteger next = new AtomicInteger(0);
        final Exception[] err = {null};
        int workers = Math.max(1, Math.min(6, j.nparts));
        List<Thread> ts = new ArrayList<>();
        final AtomicInteger active = new AtomicInteger(0);
        for (int w = 0; w < workers; w++) {
            Thread t = new Thread(() -> {
                active.incrementAndGet();
                j.activeParts = active.get();
                try {
                    while (!j.stop) {
                        int i = next.getAndIncrement();
                        if (i >= j.segs.size()) {
                            return;
                        }
                        if (j.segDone[i]) {
                            continue;
                        }
                        File f = new File(dir, String.format(Locale.ROOT, "s%06d.seg", i));
                        fetchWhole(j, j.segs.get(i), f);
                        synchronized (j) {
                            j.segDone[i] = true;
                            j.segBytes += f.length();
                        }
                        dirty = true;
                    }
                } catch (Exception e) {
                    if (!(e instanceof StopEx)) {
                        synchronized (err) {
                            if (err[0] == null) {
                                err[0] = e;
                            }
                        }
                        j.stopReason = j.stopReason.isEmpty() ? "error" : j.stopReason;
                        j.stop = true;
                    }
                } finally {
                    j.activeParts = active.decrementAndGet();
                }
            });
            ts.add(t);
            t.start();
        }
        for (Thread t : ts) {
            t.join();
        }
        if (err[0] != null && !"pause".equals(j.stopReason) && !"cancel".equals(j.stopReason) && !"wait".equals(j.stopReason)) {
            j.stop = false;
            throw err[0];
        }
        if (j.stop) {
            throw new StopEx();
        }
        for (boolean b : j.segDone) {
            if (!b) {
                throw new Exception("Nicht alle Stream-Stücke geladen");
            }
        }
        j.state = "merge";
        emit(j);
        // alles hintereinander in eine Datei, dann in MP4 umpacken
        File all = new File(dir, "all.ts");
        join(all, dir, initF, 0, j.nv, false);
        File out = new File(dir, "out.mp4");
        try {
            if (j.segs.size() > j.nv) {
                File allA = new File(dir, "all.aud");
                join(allA, dir, initFA, j.nv, j.segs.size(), true);
                LoaderPlugin.mux(all, allA, out);
            } else {
                LoaderPlugin.remuxAll(all, out);
            }
        } catch (Exception e) {
            throw new Exception("Stream ließ sich nicht in MP4 umpacken: " + e.getMessage());
        }
        copyToOut(j, out);
        deleteTemp(j);
    }

    private static void join(File to, File dir, File init, int from, int end, boolean audio) throws Exception {
        FileOutputStream fo = new FileOutputStream(to);
        byte[] b = new byte[65536];
        try {
            if (init.exists()) {
                appendFile(init, fo, b, false);
            }
            for (int i = from; i < end; i++) {
                appendFile(new File(dir, String.format(Locale.ROOT, "s%06d.seg", i)), fo, b, audio);
            }
        } finally {
            fo.close();
        }
    }

    /** Laenge der ID3-Kennzeichen am Anfang eines Ton-Stuecks (stoeren beim Zusammenhaengen). */
    static long id3Len(File f) {
        long p = 0;
        try {
            RandomAccessFile r = new RandomAccessFile(f, "r");
            try {
                byte[] h = new byte[10];
                while (p + 10 < r.length()) {
                    r.seek(p);
                    r.readFully(h);
                    if (h[0] != 'I' || h[1] != 'D' || h[2] != '3') {
                        break;
                    }
                    p += 10 + ((h[6] & 127) << 21 | (h[7] & 127) << 14 | (h[8] & 127) << 7 | (h[9] & 127)) + ((h[5] & 16) != 0 ? 10 : 0);
                }
            } finally {
                r.close();
            }
        } catch (Exception e) {
            return 0;
        }
        return p;
    }

    private static void appendFile(File f, OutputStream o, byte[] b, boolean noId3) throws Exception {
        long skip = noId3 ? id3Len(f) : 0;
        FileInputStream in = new FileInputStream(f);
        while (skip > 0) {
            long k = in.skip(skip);
            if (k <= 0) {
                break;
            }
            skip -= k;
        }
        int n;
        while ((n = in.read(b)) > 0) {
            o.write(b, 0, n);
        }
        in.close();
    }

    // ---------------- Ziel-Datei (Galerie / Download-Ordner) ----------------

    static class Out {
        FileChannel ch;
        ParcelFileDescriptor pfd;

        void close() {
            try {
                if (ch != null) {
                    ch.close();
                }
            } catch (Exception ignored) {
                // egal
            }
            try {
                if (pfd != null) {
                    pfd.close();
                }
            } catch (Exception ignored) {
                // egal
            }
        }
    }

    static String kindOf(String mime) {
        if (mime == null) {
            return "file";
        }
        if (mime.startsWith("video/")) {
            return "video";
        }
        if (mime.startsWith("image/")) {
            return "image";
        }
        if (mime.startsWith("audio/")) {
            return "audio";
        }
        return "file";
    }

    static String mimeOf(String ext) {
        String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext == null ? "" : ext.toLowerCase(Locale.ROOT));
        if (m != null) {
            return m;
        }
        if ("mkv".equals(ext)) {
            return "video/x-matroska";
        }
        if ("m4a".equals(ext)) {
            return "audio/mp4";
        }
        if ("apk".equals(ext)) {
            return "application/vnd.android.package-archive";
        }
        return "application/octet-stream";
    }

    static String clean(String s) {
        String t = s == null ? "" : s.replaceAll("[\\\\/:*?\"<>|\\n\\r\\t]+", " ").trim();
        if (t.length() > 90) {
            t = t.substring(0, 90).trim();
        }
        return t;
    }

    private static Store.Ref refOf(Job j) {
        Store.Ref r = new Store.Ref();
        r.uri = j.uri;
        r.path = j.path;
        r.kind = j.kind;
        return r;
    }

    /** Neue Zieldatei anlegen (ausstehend) oder die angefangene wieder oeffnen. */
    private Out openOut(Job j) throws Exception {
        Out o = new Out();
        if (!j.uri.isEmpty() || !j.path.isEmpty()) {
            o.pfd = Store.open(ctx, refOf(j), "rw");
            if (o.pfd == null) {
                j.uri = "";
                j.path = "";
            }
        }
        if (o.pfd == null) {
            for (Part p : j.parts) {
                p.done = 0;   // neue oder verschwundene Datei: von vorn
            }
            Store.Ref r = Store.create(ctx, j.kind, j.sub, j.name, j.ext, j.mime);
            j.uri = r.uri;
            j.path = r.path;
            j.kind = r.kind;
            changed(j);
            o.pfd = Store.open(ctx, r, "rw");
            if (o.pfd == null) {
                throw new Exception("Datei lässt sich nicht öffnen");
            }
        }
        o.ch = new FileOutputStream(o.pfd.getFileDescriptor()).getChannel();
        return o;
    }

    private void finishOut(Job j) {
        Store.Ref r = refOf(j);
        Store.finish(ctx, r, j.mime);
        j.uri = r.uri;
    }

    /** Fertige Datei (aus dem Zwischenordner) in die Galerie / den Download-Ordner kopieren. */
    private void copyToOut(Job j, File src) throws Exception {
        j.parts.clear();
        Part p = new Part();
        p.start = 0;
        p.end = src.length() - 1;
        j.parts.add(p);
        Out o = openOut(j);
        try {
            FileInputStream in = new FileInputStream(src);
            FileChannel ic = in.getChannel();
            long pos = 0;
            long len = ic.size();
            while (pos < len) {
                pos += ic.transferTo(pos, len - pos, o.ch);
            }
            in.close();
        } finally {
            o.close();
        }
        finishOut(j);
    }

    private static String cleanFile(String n) {
        String t = n == null ? "" : n.replaceAll("[\\\\/:*?\"<>|\\n\\r\\t]+", " ").trim();
        if (t.isEmpty()) {
            t = "datei";
        }
        if (t.length() > 120) {
            int dot = t.lastIndexOf('.');
            String ext = dot > 0 && t.length() - dot <= 10 ? t.substring(dot) : "";
            t = t.substring(0, 120 - ext.length()).trim() + ext;
        }
        return t;
    }

    private static String cleanDirs(String rel) {
        StringBuilder b = new StringBuilder();
        for (String seg : rel.split("/")) {
            String c = clean(seg);
            if (c.isEmpty() || ".".equals(c) || "..".equals(c)) {
                continue;
            }
            if (b.length() > 0) {
                b.append('/');
            }
            b.append(c);
        }
        return b.toString();
    }

    /** Fertigen Torrent aus dem App-Ordner in die Galerie bzw. den Download-Ordner kopieren. */
    void exportTorrent(Job j, File base, List<String> rel, String tname) throws Exception {
        java.util.HashSet<String> doneRel = new java.util.HashSet<>();
        for (int i = 0; i < j.outs.length(); i++) {
            JSONObject o = j.outs.optJSONObject(i);
            if (o != null) {
                doneRel.add(o.optString("r", ""));
            }
        }
        long total = 0;
        long already = 0;
        for (int i = 0; i < j.outs.length(); i++) {
            JSONObject o = j.outs.optJSONObject(i);
            if (o != null) {
                already += o.optLong("s", 0);
            }
        }
        for (String r : rel) {
            if (!doneRel.contains(r)) {
                total += new File(base, r).length();
            }
        }
        synchronized (this) {
            j.exporting = true;
            j.state = "merge";
            j.phase = "save";
            j.size = total + already;
            j.live.set(already);
        }
        changed(j);
        boolean multi = rel.size() > 1 || (rel.size() == 1 && rel.get(0).contains("/"));
        for (String r : rel) {
            if (doneRel.contains(r)) {
                continue;
            }
            if (j.stop && "cancel".equals(j.stopReason)) {
                throw new StopEx();
            }
            File src = new File(base, r);
            if (!src.exists()) {
                continue;
            }
            String fname = cleanFile(src.getName());
            int dot = fname.lastIndexOf('.');
            String ext = dot > 0 ? fname.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
            String mime = mimeOf(ext);
            String sub = "";
            if (multi) {
                int sl = r.lastIndexOf('/');
                sub = cleanDirs(sl > 0 ? r.substring(0, sl) : (tname == null ? "Torrent" : tname));
                if (sub.isEmpty()) {
                    sub = "Torrent";
                }
            }
            long len = src.length();
            String[] res = copyToStore(j, src, fname, mime, multi ? "file" : kindOf(mime), sub);
            JSONObject o = new JSONObject();
            o.put("r", r);
            o.put("u", res[0]);
            o.put("f", res[1]);
            o.put("s", len);
            o.put("m", mime);
            synchronized (this) {
                j.outs.put(o);
            }
            src.delete();
            changed(j);
        }
        if (j.outs.length() == 0) {
            throw new Exception("Keine Datei zum Speichern gefunden.");
        }
        // groesste Datei zum Oeffnen
        long best = -1;
        long sum = 0;
        for (int i = 0; i < j.outs.length(); i++) {
            JSONObject o = j.outs.optJSONObject(i);
            if (o == null) {
                continue;
            }
            sum += o.optLong("s", 0);
            if (o.optLong("s", 0) > best) {
                best = o.optLong("s", 0);
                j.uri = o.optString("u", "");
                j.mime = o.optString("m", "");
            }
        }
        synchronized (this) {
            j.size = sum;
            j.tdone = sum;
            j.live.set(sum);
            if (multi) {
                j.kind = "file";
                j.path = "";
                j.note = j.outs.length() + (j.outs.length() == 1 ? " Datei" : " Dateien");
            } else {
                j.kind = kindOf(j.mime);
                j.path = "";
                j.note = "";
            }
        }
    }

    private String[] copyToStore(Job j, File src, String fname, String mime, String kind, String sub) throws Exception {
        int dot = fname.lastIndexOf('.');
        String bn = dot > 0 ? fname.substring(0, dot) : fname;
        String ex = dot > 0 ? fname.substring(dot + 1) : "";
        String where = j.sub.isEmpty() ? sub : sub.isEmpty() ? j.sub : j.sub + "/" + sub;
        Store.Ref r = Store.create(ctx, kind, where, bn, ex, mime);
        ParcelFileDescriptor pfd = Store.open(ctx, r, "w");
        if (pfd == null) {
            throw new Exception("Datei lässt sich nicht anlegen: " + fname);
        }
        try {
            FileOutputStream out = new FileOutputStream(pfd.getFileDescriptor());
            copyChannel(j, src, out.getChannel());
            out.close();
        } catch (Exception e) {
            try {
                Store.delete(ctx, r.uri, r.path);
            } catch (Exception ignored) {
                // egal
            }
            throw e;
        } finally {
            try {
                pfd.close();
            } catch (Exception ignored) {
                // egal
            }
        }
        Store.finish(ctx, r, mime);
        return new String[]{r.uri, r.path};
    }

    private void copyChannel(Job j, File src, FileChannel oc) throws Exception {
        FileInputStream in = new FileInputStream(src);
        try {
            FileChannel ic = in.getChannel();
            long pos = 0;
            long len = ic.size();
            ByteBuffer buf = null;
            while (pos < len) {
                long n = ic.transferTo(pos, Math.min(8L * 1024 * 1024, len - pos), oc);
                if (n <= 0) {
                    // Ersatzweg, falls transferTo nichts uebertraegt
                    if (buf == null) {
                        buf = ByteBuffer.allocate(1024 * 1024);
                    }
                    buf.clear();
                    int r = ic.read(buf, pos);
                    if (r <= 0) {
                        throw new Exception("Lesefehler bei " + src.getName());
                    }
                    buf.flip();
                    while (buf.hasRemaining()) {
                        oc.write(buf);
                    }
                    n = r;
                }
                pos += n;
                j.live.addAndGet(n);
            }
        } finally {
            in.close();
        }
    }

    File tempDir(Job j) {
        File base = ctx.getExternalFilesDir(null);
        if (base == null) {
            base = ctx.getFilesDir();
        }
        File d = new File(base, "dm/" + j.id);
        d.mkdirs();
        return d;
    }

    private void deleteTemp(Job j) {
        try {
            File base = ctx.getExternalFilesDir(null);
            if (base == null) {
                base = ctx.getFilesDir();
            }
            deleteRec(new File(base, "dm/" + j.id));
        } catch (Exception ignored) {
            // egal
        }
    }

    private static void deleteRec(File f) {
        File[] fs = f.listFiles();
        if (fs != null) {
            for (File x : fs) {
                deleteRec(x);
            }
        }
        f.delete();
    }

    private void deleteOutput(Job j) {
        if (j.outs != null && j.outs.length() > 0) {
            for (int i = 0; i < j.outs.length(); i++) {
                JSONObject o = j.outs.optJSONObject(i);
                if (o == null) {
                    continue;
                }
                try {
                    Store.delete(ctx, o.optString("u", ""), o.optString("f", ""));
                } catch (Exception ignored) {
                    // egal
                }
            }
            return;
        }
        try {
            Store.delete(ctx, j.uri, j.path);
        } catch (Exception ignored) {
            // egal
        }
    }
}
