package de.foxloader.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * Haelt Fox Loader waehrend Downloads im Hintergrund am Leben (Vordergrund-Dienst mit Benachrichtigung)
 * und meldet fertige Downloads.
 */
public class DownloadService extends Service {

    static final String CH_RUN = "fox_dm_run";
    static final String CH_DONE = "fox_dm_done";
    static final int NOTI_ID = 4242;
    static final String ACT_PAUSE_ALL = "fox.dm.PAUSE_ALL";

    private static volatile boolean running = false;
    private static volatile DownloadService inst = null;
    private volatile boolean foreground = false;
    private static volatile long lastUpdate = 0;
    private static volatile int lastCount = -1;
    private static int doneSeq = 5000;

    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;

    static void channels(Context c) {
        if (Build.VERSION.SDK_INT < 26) {
            return;
        }
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        if (nm.getNotificationChannel(CH_RUN) == null) {
            NotificationChannel ch = new NotificationChannel(CH_RUN, "Laufende Downloads", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        if (nm.getNotificationChannel(CH_DONE) == null) {
            nm.createNotificationChannel(new NotificationChannel(CH_DONE, "Fertige Downloads", NotificationManager.IMPORTANCE_DEFAULT));
        }
    }

    static String mb(long b) {
        if (b < 0) {
            return "?";
        }
        if (b < 1048576) {
            return Math.max(1, b / 1024) + " KB";
        }
        if (b < 1073741824L) {
            return String.format(java.util.Locale.GERMANY, "%.1f MB", b / 1048576.0);
        }
        return String.format(java.util.Locale.GERMANY, "%.2f GB", b / 1073741824.0);
    }

    private static PendingIntent openApp(Context c) {
        Intent i = c.getPackageManager().getLaunchIntentForPackage(c.getPackageName());
        if (i == null) {
            i = new Intent();
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(c, 1, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static Notification build(Context c, int count, long done, long total, double speed) {
        channels(c);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, CH_RUN) : new Notification.Builder(c);
        int pct = total > 0 ? (int) Math.min(100, done * 100 / total) : 0;
        String title = count == 1 ? "Fox Loader lädt 1 Download" : "Fox Loader lädt " + count + " Downloads";
        String text = (total > 0 ? pct + " % · " : "") + mb(done) + (total > 0 ? " von " + mb(total) : "") + (speed > 0 ? " · " + mb((long) speed) + "/s" : "");
        b.setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openApp(c))
                .setProgress(100, pct, total <= 0);
        Intent pi = new Intent(c, DownloadService.class).setAction(ACT_PAUSE_ALL);
        PendingIntent pp = Build.VERSION.SDK_INT >= 26
                ? PendingIntent.getForegroundService(c, 2, pi, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE)
                : PendingIntent.getService(c, 2, pi, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        b.addAction(new Notification.Action.Builder(0, "Alle pausieren", pp).build());
        return b.build();
    }

    /** Von der Engine aufgerufen: Dienst starten/aktualisieren/beenden. */
    static synchronized void update(Context c, int count, long done, long total, double speed) {
        try {
            if (count <= 0) {
                lastCount = 0;
                DownloadService s = inst;
                if (s != null && s.foreground) {
                    // erst beenden, wenn der Dienst wirklich im Vordergrund war (sonst stuerzt Android ab)
                    s.finishNow();
                }
                if (s == null) {
                    running = false;
                }
                return;
            }
            long now = System.currentTimeMillis();
            if (!running) {
                running = true;
                Intent i = new Intent(c, DownloadService.class);
                try {
                    if (Build.VERSION.SDK_INT >= 26) {
                        c.startForegroundService(i);
                    } else {
                        c.startService(i);
                    }
                } catch (Exception e) {
                    // im Hintergrund darf der Dienst nicht starten: Downloads laufen trotzdem, solange die App lebt
                    running = false;
                }
            }
            if (now - lastUpdate > 900 || count != lastCount) {
                lastUpdate = now;
                lastCount = count;
                NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) {
                    nm.notify(NOTI_ID, build(c, count, done, total, speed));
                }
            }
        } catch (Throwable ignored) {
            // egal
        }
    }

    /** Meldung fuer einen fertigen Download; Antippen oeffnet die Datei. */
    static void done(Context c, DownloadEngine.Job j) {
        try {
            channels(c);
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, CH_DONE) : new Notification.Builder(c);
            String name = (j.name.isEmpty() ? "Download" : j.name) + (j.ext.isEmpty() ? "" : "." + j.ext);
            PendingIntent tap = openApp(c);
            if (!j.uri.isEmpty()) {
                Intent v = new Intent(Intent.ACTION_VIEW);
                v.setDataAndType(Uri.parse(j.uri), j.mime.isEmpty() ? "*/*" : j.mime);
                v.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                tap = PendingIntent.getActivity(c, doneSeq, v, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            }
            b.setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("✓ " + name)
                    .setContentText(("torrent".equals(j.type) && j.outs != null && j.outs.length() > 1
                            ? j.outs.length() + " Dateien in " : "Gespeichert in ")
                            + Store.where(c, j.kind, j.sub) + " · " + mb(j.doneBytes()))
                    .setAutoCancel(true)
                    .setContentIntent(tap);
            nm.notify(doneSeq++, b.build());
        } catch (Throwable ignored) {
            // egal
        }
    }

    static final String CH_NEW = "fox_new";

    /** Meldung "neue Videos"; Antippen oeffnet das Profil in Fox Loader. */
    static void note(Context c, String title, String text, String open) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CH_NEW) == null) {
                nm.createNotificationChannel(new NotificationChannel(CH_NEW, "Neue Videos deiner Favoriten", NotificationManager.IMPORTANCE_DEFAULT));
            }
            Intent i = c.getPackageManager().getLaunchIntentForPackage(c.getPackageName());
            if (i == null) {
                return;
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            if (open != null && !open.isEmpty()) {
                i.putExtra("fox_open", open);
            }
            int id = 9000 + Math.abs((open == null || open.isEmpty() ? title : open).hashCode() % 900);
            PendingIntent tap = PendingIntent.getActivity(c, id, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, CH_NEW) : new Notification.Builder(c);
            b.setSmallIcon(android.R.drawable.stat_notify_sync_noanim).setContentTitle(title).setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text)).setAutoCancel(true).setContentIntent(tap);
            nm.notify(id, b.build());
        } catch (Throwable ignored) {
            // ohne Erlaubnis keine Meldung
        }
    }

    void finishNow() {
        try {
            foreground = false;
            running = false;
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(Service.STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
            stopSelf();
        } catch (Throwable ignored) {
            // egal
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        inst = this;
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FoxLoader:dm");
                wake.acquire(6L * 3600 * 1000);
            }
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "FoxLoader:dm");
                wifi.acquire();
            }
        } catch (Throwable ignored) {
            // egal
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Notification n = build(this, Math.max(1, lastCount), 0, -1, 0);
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTI_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTI_ID, n);
            }
            foreground = true;
            running = true;
        } catch (Throwable e) {
            running = false;
            stopSelf();
            return START_NOT_STICKY;
        }
        DownloadEngine eng = DownloadEngine.get(this);
        if (intent != null && ACT_PAUSE_ALL.equals(intent.getAction())) {
            eng.pauseAll();
        }
        if (eng.runningCount() <= 0) {
            finishNow();
        } else {
            eng.updateService();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        try {
            if (wake != null && wake.isHeld()) {
                wake.release();
            }
            if (wifi != null && wifi.isHeld()) {
                wifi.release();
            }
        } catch (Throwable ignored) {
            // egal
        }
        running = false;
        foreground = false;
        if (inst == this) {
            inst = null;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
