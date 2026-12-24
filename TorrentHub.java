package de.foxloader.app;

import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;
import org.libtorrent4j.AddTorrentParams;
import org.libtorrent4j.AlertListener;
import org.libtorrent4j.ErrorCode;
import org.libtorrent4j.FileStorage;
import org.libtorrent4j.LibTorrent;
import org.libtorrent4j.Priority;
import org.libtorrent4j.SessionHandle;
import org.libtorrent4j.SessionManager;
import org.libtorrent4j.SessionParams;
import org.libtorrent4j.SettingsPack;
import org.libtorrent4j.Sha1Hash;
import org.libtorrent4j.TorrentFlags;
import org.libtorrent4j.TorrentHandle;
import org.libtorrent4j.TorrentInfo;
import org.libtorrent4j.TorrentStatus;
import org.libtorrent4j.Vectors;
import org.libtorrent4j.alerts.Alert;
import org.libtorrent4j.alerts.AlertType;
import org.libtorrent4j.alerts.SaveResumeDataAlert;
import org.libtorrent4j.alerts.SaveResumeDataFailedAlert;
import org.libtorrent4j.swig.add_torrent_params;
import org.libtorrent4j.swig.error_code;
import org.libtorrent4j.swig.libtorrent;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Torrents (Magnet-Links und .torrent-Dateien) mit libtorrent laden.
 * Die Daten landen zuerst im App-Ordner und werden am Ende in den Download-Ordner
 * bzw. die Galerie kopiert (wie bei den anderen Downloads). Nach dem Laden wird nicht weiter geteilt.
 */
class TorrentHub {

    private static TorrentHub inst;

    static synchronized TorrentHub get() {
        if (inst == null) {
            inst = new TorrentHub();
        }
        return inst;
    }

    private static Boolean libOk = null;
    private SessionManager sm;
    private SessionManager stopping;
    private int users = 0;
    private final Map<String, File> resumeFiles = new HashMap<>();
    private final Map<String, CountDownLatch> resumeWaits = new HashMap<>();

    /** Laedt die Torrent-Bibliothek; wirft eine verstaendliche Meldung, wenn das Handy sie nicht kann. */
    static synchronized void checkLib() throws Exception {
        if (libOk == null) {
            try {
                LibTorrent.version();
                libOk = Boolean.TRUE;
            } catch (Throwable e) {
                libOk = Boolean.FALSE;
            }
        }
        if (!libOk) {
            String abi = Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "?";
            throw new Exception(Build.VERSION.SDK_INT < 28
                    ? "Torrents brauchen Android 9 oder neuer."
                    : "Torrents gehen auf diesem Handy leider nicht (" + abi + ").");
        }
    }

    // ---------------- Sitzung ----------------

    private final AlertListener listener = new AlertListener() {
        @Override
        public int[] types() {
            return new int[]{AlertType.SAVE_RESUME_DATA.swig(), AlertType.SAVE_RESUME_DATA_FAILED.swig()};
        }

        @Override
        public void alert(Alert<?> a) {
            try {
                String key;
                byte[] data = null;
                if (a instanceof SaveResumeDataAlert) {
                    SaveResumeDataAlert s = (SaveResumeDataAlert) a;
                    key = hex(s.handle());
                    data = AddTorrentParams.writeResumeDataBuf(s.params());
                } else if (a instanceof SaveResumeDataFailedAlert) {
                    key = hex(((SaveResumeDataFailedAlert) a).handle());
                } else {
                    return;
                }
                File f;
                CountDownLatch l;
                synchronized (TorrentHub.this) {
                    f = resumeFiles.get(key);
                    l = resumeWaits.remove(key);
                }
                if (f != null && data != null && data.length > 0) {
                    writeFile(f, data);
                }
                if (l != null) {
                    l.countDown();
                }
            } catch (Throwable ignored) {
                // egal
            }
        }
    };

    private static volatile int rate = 0;   // Tempolimit in Bytes pro Sekunde, 0 = ohne

    /** Tempolimit auch fuer Torrents uebernehmen (sofort, falls gerade einer laeuft). */
    static void limit(long bytes) {
        rate = (int) Math.max(0, Math.min(Integer.MAX_VALUE, bytes));
        try {
            TorrentHub h = get();
            synchronized (h) {
                if (h.sm != null) {
                    h.sm.downloadRateLimit(rate);
                }
            }
        } catch (Throwable ignored) {
            // egal
        }
    }

    private synchronized SessionManager acquire() throws Exception {
        while (stopping != null) {
            wait(500);
        }
        if (sm == null) {
            SettingsPack sp = new SettingsPack();
            sp.activeDownloads(50);
            sp.activeSeeds(50);
            sp.activeLimit(100);
            sp.connectionsLimit(200);
            sp.downloadRateLimit(rate);
            SessionParams params = new SessionParams(sp);
            params.setPosixDiskIO(); // einfache Datei-Zugriffe: auf Handys am zuverlaessigsten
            SessionManager s = new SessionManager(false);
            s.addListener(listener);
            s.start(params);
            sm = s;
        }
        users++;
        return sm;
    }

    /** Sitzung 20 s nach dem letzten Torrent beenden (spart Akku und Daten). */
    private synchronized void release() {
        users = Math.max(0, users - 1);
        if (users > 0 || sm == null) {
            return;
        }
        final SessionManager s = sm;
        new Thread(() -> {
            try {
                Thread.sleep(20000);
            } catch (InterruptedException ignored) {
                // egal
            }
            synchronized (TorrentHub.this) {
                if (users > 0 || sm != s) {
                    return;
                }
                sm = null;
                stopping = s;
            }
            try {
                s.stop();
            } catch (Throwable ignored) {
                // egal
            }
            synchronized (TorrentHub.this) {
                stopping = null;
                TorrentHub.this.notifyAll();
            }
        }, "fox-torrent-stop").start();
    }

    // ---------------- Hilfen ----------------

    static String hex(TorrentHandle th) {
        try {
            return th.swig().info_hashes().get_best().to_hex();
        } catch (Throwable e) {
            return "";
        }
    }

    private static byte[] readFile(File f) throws Exception {
        byte[] b = new byte[(int) f.length()];
        FileInputStream in = new FileInputStream(f);
        try {
            int off = 0;
            int n;
            while (off < b.length && (n = in.read(b, off, b.length - off)) > 0) {
                off += n;
            }
        } finally {
            in.close();
        }
        return b;
    }

    private static void writeFile(File f, byte[] data) throws Exception {
        File tmp = new File(f.getPath() + ".tmp");
        FileOutputStream fo = new FileOutputStream(tmp);
        try {
            fo.write(data);
        } finally {
            fo.close();
        }
        if (!tmp.renameTo(f)) {
            f.delete();
            tmp.renameTo(f);
        }
    }

    private static boolean looksLikeTorrent(File f) {
        try {
            if (f.length() < 20 || f.length() > 30L * 1024 * 1024) {
                return false;
            }
            FileInputStream in = new FileInputStream(f);
            int c = in.read();
            in.close();
            return c == 'd';
        } catch (Exception e) {
            return false;
        }
    }

    private static AddTorrentParams readResume(File f) {
        try {
            byte[] b = readFile(f);
            if (b.length == 0) {
                return null;
            }
            error_code ec = new error_code();
            add_torrent_params p = libtorrent.read_resume_data_ex(Vectors.bytes2byte_vector(b), ec);
            if (ec.value() != 0 || p == null) {
                return null;
            }
            return new AddTorrentParams(p);
        } catch (Throwable e) {
            return null;
        }
    }

    private static Sha1Hash bestHash(AddTorrentParams p) {
        try {
            TorrentInfo ti = p.getTorrentInfo();
            if (ti != null && ti.isValid()) {
                return ti.infoHash();
            }
        } catch (Throwable ignored) {
            // weiter unten
        }
        try {
            return p.getInfoHashes().getBest();
        } catch (Throwable e) {
            return null;
        }
    }

    /** Fortsetzungsdaten anfordern; mit waitMs > 0 auf die Antwort warten (beim Pausieren). */
    private void saveResume(TorrentHandle th, String key, long waitMs) {
        CountDownLatch l = null;
        if (waitMs > 0) {
            l = new CountDownLatch(1);
            synchronized (this) {
                resumeWaits.put(key, l);
            }
        }
        try {
            th.saveResumeData(TorrentHandle.SAVE_INFO_DICT.or_(TorrentHandle.FLUSH_DISK_CACHE));
        } catch (Throwable e) {
            return;
        }
        if (l != null) {
            try {
                l.await(waitMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
                // egal
            }
            synchronized (this) {
                resumeWaits.remove(key);
            }
        }
    }

    static Priority[] priorities(DownloadEngine.Job j) {
        int n = j.tfiles.length();
        if (n == 0) {
            return null;
        }
        Priority[] p = new Priority[n];
        for (int i = 0; i < n; i++) {
            JSONObject f = j.tfiles.optJSONObject(i);
            p[i] = f != null && f.optBoolean("on", true) && !f.optBoolean("pad", false) ? Priority.DEFAULT : Priority.IGNORE;
        }
        return p;
    }

    /** Geaenderte Dateiauswahl an den laufenden Torrent geben. */
    static void apply(DownloadEngine.Job j) {
        try {
            Object o = j.th;
            if (!(o instanceof TorrentHandle)) {
                return;
            }
            TorrentHandle th = (TorrentHandle) o;
            Priority[] p = priorities(j);
            if (p != null && th.isValid()) {
                th.prioritizeFiles(p);
            }
        } catch (Throwable ignored) {
            // egal
        }
    }

    /** Torrent-Infos sind da: Name, Dateiliste, bei einer einzelnen Datei auch Art und Endung. */
    private void onMeta(DownloadEngine eng, DownloadEngine.Job j, TorrentHandle th) {
        try {
            TorrentInfo ti = th.torrentFile();
            if (ti == null) {
                return;
            }
            FileStorage fs = ti.files();
            int n = fs.numFiles();
            Priority[] cur = th.filePriorities();
            boolean had = j.tfiles.length() == n;
            JSONArray a = new JSONArray();
            int real = 0;
            int lastReal = -1;
            for (int i = 0; i < n; i++) {
                boolean pad = fs.padFileAt(i);
                JSONObject f = new JSONObject();
                f.put("p", fs.filePath(i));
                f.put("s", fs.fileSize(i));
                boolean on;
                if (had) {
                    JSONObject old = j.tfiles.optJSONObject(i);
                    on = old == null || old.optBoolean("on", true);
                } else {
                    on = cur == null || i >= cur.length || cur[i] != Priority.IGNORE;
                }
                f.put("on", on && !pad);
                if (pad) {
                    f.put("pad", true);
                } else {
                    real++;
                    lastReal = i;
                }
                a.put(f);
            }
            j.tfiles = a;
            String nm = ti.name();
            if (real == 1 && !fs.filePath(lastReal).contains("/")) {
                String fn = DownloadEngine.clean(fs.fileName(lastReal));
                int dot = fn.lastIndexOf('.');
                j.name = dot > 0 ? fn.substring(0, dot) : fn;
                j.ext = dot > 0 ? fn.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
                j.mime = DownloadEngine.mimeOf(j.ext);
                j.kind = DownloadEngine.kindOf(j.mime);
            } else {
                j.name = DownloadEngine.clean(nm == null || nm.isEmpty() ? "Torrent" : nm);
                j.ext = "";
                j.kind = "file";
            }
            eng.changedJob(j);
        } catch (Throwable ignored) {
            // egal
        }
    }

    // ---------------- Laden ----------------

    void run(DownloadEngine eng, DownloadEngine.Job j) throws Exception {
        File dir = eng.tempDir(j);
        File meta = new File(dir, "meta.torrent");
        File resume = new File(dir, "resume.dat");
        File data = new File(dir, "data");
        data.mkdirs();
        if (j.exporting) {
            // war schon fertig geladen, das Kopieren wurde unterbrochen
            eng.exportTorrent(j, data, eng.wantedFiles(j), j.name);
            return;
        }
        if (!meta.exists() && !resume.exists() && j.url.toLowerCase(Locale.ROOT).startsWith("http")) {
            j.phase = "file";
            eng.emitJob(j);
            eng.fetchWhole(j, j.url, meta);
            if (!looksLikeTorrent(meta)) {
                meta.delete();
                throw new Exception("Das ist keine Torrent-Datei.");
            }
        }
        checkLib();
        SessionManager s = acquire();
        TorrentHandle th = null;
        String key = "";
        boolean deleteData = false;
        try {
            AddTorrentParams p = resume.exists() ? readResume(resume) : null;
            if (p == null) {
                if (meta.exists()) {
                    TorrentInfo ti;
                    try {
                        ti = new TorrentInfo(meta);
                    } catch (Throwable e) {
                        throw new Exception("Die Torrent-Datei ist kaputt.");
                    }
                    p = new AddTorrentParams();
                    p.setTorrentInfo(ti);
                } else if (j.url.startsWith("magnet:")) {
                    try {
                        p = AddTorrentParams.parseMagnetUri(j.url);
                    } catch (Throwable e) {
                        throw new Exception("Der Magnet-Link ist ungültig.");
                    }
                } else {
                    throw new Exception("Keine Torrent-Daten gefunden.");
                }
            }
            p.setSavePath(data.getAbsolutePath());
            Priority[] pr = priorities(j);
            if (pr != null) {
                p.filePriorities(pr);
            }
            Sha1Hash bh = bestHash(p);
            if (bh != null) {
                TorrentHandle ex = s.find(bh);
                if (ex != null && ex.isValid()) {
                    throw new Exception("Dieser Torrent läuft schon.");
                }
            }
            ErrorCode ec = new ErrorCode(new error_code());
            th = new SessionHandle(s.swig()).addTorrent(p, ec);
            if (ec.isError() || th == null || !th.isValid()) {
                String m = ec.getMessage() == null ? "" : ec.getMessage();
                th = null;
                throw new Exception("Torrent lässt sich nicht starten: " + m);
            }
            key = hex(th);
            j.ih = key;
            synchronized (this) {
                resumeFiles.put(key, resume);
            }
            th.unsetFlags(TorrentFlags.AUTO_MANAGED);
            th.resume();
            j.th = th;
            long lastSave = System.currentTimeMillis();
            long lastPeer = System.currentTimeMillis();
            boolean metaDone = false;
            int round = 0;
            while (true) {
                if (j.stop) {
                    if ("cancel".equals(j.stopReason)) {
                        deleteData = true;
                    } else {
                        try {
                            th.pause();
                        } catch (Throwable ignored) {
                            // egal
                        }
                        saveResume(th, key, 10000);
                    }
                    throw new DownloadEngine.StopEx();
                }
                TorrentStatus st = th.status(true);
                ErrorCode err = st.errorCode();
                if (err != null && err.isError()) {
                    String m = err.getMessage() == null ? "" : err.getMessage();
                    throw new Exception(m.toLowerCase(Locale.ROOT).contains("space") ? "Speicher ist voll." : "Torrent-Fehler: " + m);
                }
                boolean hasMeta = st.hasMetadata();
                if (hasMeta && !metaDone) {
                    metaDone = true;
                    onMeta(eng, j, th);
                    saveResume(th, key, 0);
                    lastSave = System.currentTimeMillis();
                }
                TorrentStatus.State state = st.state();
                boolean checking = state == TorrentStatus.State.CHECKING_FILES || state == TorrentStatus.State.CHECKING_RESUME_DATA;
                j.phase = !hasMeta ? "meta" : checking ? "check" : "dl";
                j.peers = st.numPeers();
                j.seeds = st.numSeeds();
                j.up = st.uploadPayloadRate();
                j.down = st.downloadPayloadRate();
                long now = System.currentTimeMillis();
                if (j.peers > 0) {
                    lastPeer = now;
                }
                j.note = now - lastPeer > 120000 ? "Keine Quellen gefunden \u2013 vielleicht teilt gerade niemand diesen Torrent." : "";
                if (hasMeta) {
                    j.size = st.totalWanted();
                    long d = st.totalWantedDone();
                    j.live.set(d);
                    j.tdone = d;
                    if (!checking && st.isFinished()) {
                        break;
                    }
                    if (++round % 3 == 0) {
                        try {
                            j.fprog = th.fileProgress(TorrentHandle.PIECE_GRANULARITY);
                        } catch (Throwable ignored) {
                            // egal
                        }
                    }
                    if (now - lastSave > 60000) {
                        saveResume(th, key, 0);
                        lastSave = now;
                    }
                }
                for (int i = 0; i < 4 && !j.stop; i++) {
                    Thread.sleep(250);
                }
            }
            // Fertig geladen: aus libtorrent nehmen (Dateien bleiben), dann in den Speicher kopieren
            String tname = j.name;
            try {
                TorrentInfo ti = th.torrentFile();
                if (ti != null && ti.name() != null && !ti.name().isEmpty()) {
                    tname = ti.name();
                }
            } catch (Throwable ignored) {
                // egal
            }
            try {
                j.fprog = th.fileProgress(TorrentHandle.PIECE_GRANULARITY);
            } catch (Throwable ignored) {
                // egal
            }
            s.remove(th);
            th = null;
            j.th = null;
            eng.exportTorrent(j, data, eng.wantedFiles(j), tname);
        } finally {
            j.th = null;
            synchronized (this) {
                if (!key.isEmpty()) {
                    resumeFiles.remove(key);
                    resumeWaits.remove(key);
                }
            }
            if (th != null) {
                try {
                    if (deleteData) {
                        s.remove(th, SessionHandle.DELETE_FILES);
                    } else {
                        s.remove(th);
                    }
                } catch (Throwable ignored) {
                    // egal
                }
            }
            release();
        }
    }

    /** Liste der gewaehlten Dateien (relativ zum Datenordner). */
    static List<String> wanted(JSONArray tfiles) {
        List<String> r = new ArrayList<>();
        for (int i = 0; i < tfiles.length(); i++) {
            JSONObject f = tfiles.optJSONObject(i);
            if (f == null || f.optBoolean("pad", false) || !f.optBoolean("on", true)) {
                continue;
            }
            String p = f.optString("p", "");
            if (!p.isEmpty()) {
                r.add(p);
            }
        }
        return r;
    }
}
