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
import android.webkit.URLUtil;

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
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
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
    static final String FOLDER = "Fox Loader";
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
        List<String> segs = new ArrayList<>();
        String init = "";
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
            o.put("state", state);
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
                j.stopReason = "pause";
                j.stop = true;
            } else if ("wait".equals(j.state)) {
                j.state = "pause";
            } else {
                return;
            }
        }
        changed(j);
    }

    public void resume(String id) {
        Job j = find(id);
        if (j == null) {
            return;
        }
        synchronized (this) {
            if (!"pause".equals(j.state) && !"error".equals(j.state)) {
                return;
            }
            j.state = "wait";
            j.error = "";
        }
        changed(j);
        schedule();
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
                j.stopReason = "cancel";
                j.stop = true;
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
        for (Job j : jobs) {
            if (running >= maxActive) {
                break;
            }
            if ("wait".equals(j.state) && j.runner == null) {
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
            String reason = j.stopReason;
            boolean stopped = j.stop || e instanceof StopEx;
            synchronized (this) {
                j.runner = null;
                j.speed = 0;
                j.activeParts = 0;
            }
            if (stopped && "cancel".equals(reason)) {
                discard(j, true);
                return;
            } else if (stopped && "wait".equals(reason)) {
                j.state = "wait";
                j.note = "Wartet auf WLAN";
            } else if (stopped) {
                j.state = "pause";
            } else {
                j.state = "error";
                String m = e.getMessage();
                j.error = m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
            }
            changed(j);
        } finally {
            schedule();
        }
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
                                    j.stopReason = "wait";
                                    j.stop = true;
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

    private void tick() {
        try {
            long now = System.currentTimeMillis();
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
            int code = c.getResponseCode();
            if (code >= 300 && code < 400 && code != 304) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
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
            String fn = URLUtil.guessFileName(c.getURL().toString(), cd, ct == null ? null : ct.split(";")[0].trim());
            o.put("filename", fn == null ? "" : fn);
            return o;
        } finally {
            try {
                c.getInputStream().close();
            } catch (Exception ignored) {
                // egal
            }
            c.disconnect();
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

    private void runFile(Job j) throws Exception {
        if (!j.inited || j.parts.isEmpty()) {
            initFile(j);
        }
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
        } finally {
            out.close();
        }
        if (j.stop) {
            throw new StopEx();
        }
        checkComplete(j, j.parts, j.size);
        finishOut(j);
    }

    private void checkComplete(Job j, List<Part> parts, long size) throws Exception {
        long got = 0;
        for (Part p : parts) {
            got += p.done;
        }
        if (size > 0 && got < size) {
            throw new Exception("Download unvollstaendig (" + (got / 1048576) + " von " + (size / 1048576) + " MB)");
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
                fails = 0;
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
                }
                fails++;
                if (fails > 6) {
                    throw e;
                }
                long wait = Math.min(30000, 1000L << fails);
                long until = System.currentTimeMillis() + wait;
                while (!j.stop && System.currentTimeMillis() < until) {
                    Thread.sleep(200);
                }
            } finally {
                if (c != null) {
                    c.disconnect();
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
        }
        RandomAccessFile rv = new RandomAccessFile(fv, "rw");
        try {
            runParts(j, j.url, j.parts, j.resumable, rv.getChannel());
        } finally {
            rv.close();
        }
        if (j.stop) {
            throw new StopEx();
        }
        checkComplete(j, j.parts, j.size);
        RandomAccessFile ra = new RandomAccessFile(fa, "rw");
        try {
            runParts(j, j.audio, j.partsA, j.resumableA, ra.getChannel());
        } finally {
            ra.close();
        }
        if (j.stop) {
            throw new StopEx();
        }
        checkComplete(j, j.partsA, j.sizeA);
        j.state = "merge";
        emit(j);
        File out = new File(dir, "out.mp4");
        LoaderPlugin.mux(fv, fa, out);
        copyToOut(j, out);
        deleteTemp(j);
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
            c.disconnect();
        }
    }

    private void initHls(Job j) throws Exception {
        String pl = readText(j, j.url);
        String base = pl.substring(pl.lastIndexOf("\n#URL ") + 6).trim();
        if (pl.contains("#EXT-X-STREAM-INF")) {
            String[] ls = pl.split("\n");
            long best = -1;
            String pick = null;
            for (int i = 0; i < ls.length - 1; i++) {
                if (ls[i].startsWith("#EXT-X-STREAM-INF")) {
                    Matcher m = Pattern.compile("BANDWIDTH=(\\d+)").matcher(ls[i]);
                    long bw = m.find() ? Long.parseLong(m.group(1)) : 0;
                    String u = ls[i + 1].trim();
                    if (!u.isEmpty() && !u.startsWith("#") && bw > best) {
                        best = bw;
                        pick = u;
                    }
                }
            }
            if (pick == null) {
                throw new Exception("Stream-Liste leer");
            }
            String u2 = new URL(new URL(base), pick).toString();
            pl = readText(j, u2);
            base = pl.substring(pl.lastIndexOf("\n#URL ") + 6).trim();
        }
        if (pl.contains("#EXT-X-KEY") && !pl.contains("METHOD=NONE")) {
            throw new Exception("Der Stream ist verschluesselt, das geht leider nicht.");
        }
        j.segs.clear();
        j.init = "";
        for (String line : pl.split("\n")) {
            String l = line.trim();
            if (l.startsWith("#EXT-X-MAP")) {
                Matcher m = Pattern.compile("URI=\"([^\"]+)\"").matcher(l);
                if (m.find()) {
                    j.init = new URL(new URL(base), m.group(1)).toString();
                }
            } else if (!l.isEmpty() && !l.startsWith("#")) {
                j.segs.add(new URL(new URL(base), l).toString());
            }
        }
        if (j.segs.isEmpty()) {
            throw new Exception("Keine Stream-Stuecke gefunden");
        }
        j.segDone = new boolean[j.segs.size()];
        j.segBytes = 0;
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
    }

    void fetchWhole(Job j, String url, File f) throws Exception {
        int fails = 0;
        while (true) {
            if (j.stop) {
                throw new StopEx();
            }
            HttpURLConnection c = null;
            long got = 0;
            try {
                c = open(j, url, null, "GET");
                int code = c.getResponseCode();
                if (code != 200 && code != 206) {
                    throw new HttpErr(code, 0);
                }
                InputStream in = c.getInputStream();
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
                    fo.write(b, 0, n);
                    got += n;
                    j.live.addAndGet(n);
                }
                fo.close();
                in.close();
                long cl = contentLength(c);
                if (cl > 0 && got < cl) {
                    tmp.delete();
                    throw new Exception("Stueck unvollstaendig");
                }
                tmp.renameTo(f);
                j.live.addAndGet(-got);
                return;
            } catch (StopEx s) {
                j.live.addAndGet(-got);
                throw s;
            } catch (Exception e) {
                j.live.addAndGet(-got);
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
                    c.disconnect();
                }
            }
        }
    }

    private void runHls(final Job j) throws Exception {
        if (!j.inited || j.segs.isEmpty()) {
            initHls(j);
        }
        final File dir = tempDir(j);
        final File initF = new File(dir, "init.seg");
        if (!j.init.isEmpty() && !initF.exists()) {
            fetchWhole(j, j.init, initF);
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
                throw new Exception("Nicht alle Stream-Stuecke geladen");
            }
        }
        j.state = "merge";
        emit(j);
        // alles hintereinander in eine Datei, dann in MP4 umpacken
        File all = new File(dir, "all.ts");
        FileOutputStream fo = new FileOutputStream(all);
        byte[] b = new byte[65536];
        try {
            if (initF.exists()) {
                appendFile(initF, fo, b);
            }
            for (int i = 0; i < j.segs.size(); i++) {
                appendFile(new File(dir, String.format(Locale.ROOT, "s%06d.seg", i)), fo, b);
            }
        } finally {
            fo.close();
        }
        File out = new File(dir, "out.mp4");
        try {
            LoaderPlugin.remuxAll(all, out);
        } catch (Exception e) {
            throw new Exception("Stream liess sich nicht in MP4 umpacken: " + e.getMessage());
        }
        copyToOut(j, out);
        deleteTemp(j);
    }

    private static void appendFile(File f, OutputStream o, byte[] b) throws Exception {
        FileInputStream in = new FileInputStream(f);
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
        RandomAccessFile raf;

        void close() {
            try {
                if (ch != null) {
                    ch.close();
                }
            } catch (Exception ignored) {
                // egal
            }
            try {
                if (raf != null) {
                    raf.close();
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

    private String dirFor(String kind) {
        if ("video".equals(kind)) {
            return Environment.DIRECTORY_MOVIES;
        }
        if ("image".equals(kind)) {
            return Environment.DIRECTORY_PICTURES;
        }
        if ("audio".equals(kind)) {
            return Environment.DIRECTORY_MUSIC;
        }
        return Environment.DIRECTORY_DOWNLOADS;
    }

    private Uri collectionFor(String kind) {
        if ("video".equals(kind)) {
            return MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        }
        if ("image".equals(kind)) {
            return MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        }
        if ("audio".equals(kind)) {
            return MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        }
        return MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
    }

    private String fileName(Job j) {
        String n = j.name.isEmpty() ? "download" : j.name;
        return j.ext.isEmpty() ? n : n + "." + j.ext;
    }

    /** Neue Zieldatei anlegen (ausstehend) oder die angefangene wieder oeffnen. */
    private Out openOut(Job j) throws Exception {
        Out o = new Out();
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver cr = ctx.getContentResolver();
            if (!j.uri.isEmpty()) {
                try {
                    o.pfd = cr.openFileDescriptor(Uri.parse(j.uri), "rw");
                } catch (Exception e) {
                    o.pfd = null;
                }
                if (o.pfd == null) {
                    // Datei verschwunden: neu anfangen
                    j.uri = "";
                    for (Part p : j.parts) {
                        p.done = 0;
                    }
                }
            }
            if (o.pfd == null) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName(j));
                v.put(MediaStore.MediaColumns.MIME_TYPE, j.mime.isEmpty() ? "application/octet-stream" : j.mime);
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, dirFor(j.kind) + "/" + FOLDER);
                v.put(MediaStore.MediaColumns.IS_PENDING, 1);
                Uri u = null;
                try {
                    u = cr.insert(collectionFor(j.kind), v);
                } catch (Exception e) {
                    u = null;
                }
                if (u == null && !"file".equals(j.kind)) {
                    // passt nicht in Galerie/Musik: in den Download-Ordner
                    j.kind = "file";
                    v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER);
                    u = cr.insert(collectionFor("file"), v);
                }
                if (u == null) {
                    throw new Exception("Speicher nimmt die Datei nicht an");
                }
                j.uri = u.toString();
                changed(j);
                o.pfd = cr.openFileDescriptor(u, "rw");
                if (o.pfd == null) {
                    throw new Exception("Datei laesst sich nicht oeffnen");
                }
            }
            o.ch = new FileOutputStream(o.pfd.getFileDescriptor()).getChannel();
        } else {
            File f;
            if (!j.path.isEmpty() && new File(j.path).exists()) {
                f = new File(j.path);
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(dirFor(j.kind)), FOLDER);
                dir.mkdirs();
                String fn = fileName(j);
                f = new File(dir, fn);
                int k = 1;
                while (f.exists()) {
                    f = new File(dir, (j.name.isEmpty() ? "download" : j.name) + " (" + (k++) + ")" + (j.ext.isEmpty() ? "" : "." + j.ext));
                }
                for (Part p : j.parts) {
                    p.done = 0;
                }
                j.path = f.getAbsolutePath();
                changed(j);
            }
            o.raf = new RandomAccessFile(f, "rw");
            o.ch = o.raf.getChannel();
        }
        return o;
    }

    private void finishOut(Job j) {
        if (Build.VERSION.SDK_INT >= 29 && !j.uri.isEmpty()) {
            try {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.IS_PENDING, 0);
                ctx.getContentResolver().update(Uri.parse(j.uri), v, null, null);
            } catch (Exception ignored) {
                // egal
            }
        } else if (!j.path.isEmpty()) {
            MediaScannerConnection.scanFile(ctx, new String[]{j.path}, new String[]{j.mime}, null);
            try {
                j.uri = FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".foxupdate", new File(j.path)).toString();
            } catch (Exception ignored) {
                j.uri = Uri.fromFile(new File(j.path)).toString();
            }
        }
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
                String top = cleanDirs(tname == null ? "" : tname);
                j.path = Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER + (top.isEmpty() ? "" : "/" + top);
                j.note = j.outs.length() + (j.outs.length() == 1 ? " Datei" : " Dateien");
            } else {
                j.kind = kindOf(j.mime);
                j.path = "";
                j.note = "";
            }
        }
    }

    private String[] copyToStore(Job j, File src, String fname, String mime, String kind, String sub) throws Exception {
        String rel = sub.isEmpty() ? dirFor(kind) + "/" + FOLDER : Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER + "/" + sub;
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver cr = ctx.getContentResolver();
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, fname);
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, rel);
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri u;
            try {
                u = cr.insert(sub.isEmpty() ? collectionFor(kind) : collectionFor("file"), v);
            } catch (Exception e) {
                u = null;
            }
            if (u == null && (sub.isEmpty() && !"file".equals(kind))) {
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER);
                u = cr.insert(collectionFor("file"), v);
            }
            if (u == null) {
                throw new Exception("Speicher nimmt die Datei nicht an: " + fname);
            }
            ParcelFileDescriptor pfd = cr.openFileDescriptor(u, "w");
            if (pfd == null) {
                throw new Exception("Datei laesst sich nicht anlegen: " + fname);
            }
            try {
                FileOutputStream out = new FileOutputStream(pfd.getFileDescriptor());
                copyChannel(j, src, out.getChannel());
                out.close();
            } finally {
                try {
                    pfd.close();
                } catch (Exception ignored) {
                    // egal
                }
            }
            ContentValues d = new ContentValues();
            d.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(u, d, null, null);
            return new String[]{u.toString(), ""};
        }
        File dir = new File(Environment.getExternalStorageDirectory(), rel);
        dir.mkdirs();
        int dot = fname.lastIndexOf('.');
        String bn = dot > 0 ? fname.substring(0, dot) : fname;
        String ex = dot > 0 ? fname.substring(dot) : "";
        File f = new File(dir, fname);
        int k = 1;
        while (f.exists()) {
            f = new File(dir, bn + " (" + (k++) + ")" + ex);
        }
        FileOutputStream out = new FileOutputStream(f);
        try {
            copyChannel(j, src, out.getChannel());
        } finally {
            out.close();
        }
        MediaScannerConnection.scanFile(ctx, new String[]{f.getAbsolutePath()}, new String[]{mime}, null);
        String uri;
        try {
            uri = FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".foxupdate", f).toString();
        } catch (Exception e) {
            uri = Uri.fromFile(f).toString();
        }
        return new String[]{uri, f.getAbsolutePath()};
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
                    String u = o.optString("u", "");
                    String f = o.optString("f", "");
                    if (Build.VERSION.SDK_INT >= 29 && u.startsWith("content://media")) {
                        ctx.getContentResolver().delete(Uri.parse(u), null, null);
                    } else if (!f.isEmpty()) {
                        new File(f).delete();
                    }
                } catch (Exception ignored) {
                    // egal
                }
            }
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= 29 && !j.uri.isEmpty() && j.uri.startsWith("content://media")) {
                ctx.getContentResolver().delete(Uri.parse(j.uri), null, null);
            } else if (!j.path.isEmpty()) {
                new File(j.path).delete();
            }
        } catch (Exception ignored) {
            // egal
        }
    }
}
