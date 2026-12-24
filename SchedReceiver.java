package de.foxloader.app;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import java.util.Calendar;

/** Weckt Fox Loader zur eingestellten Zeit, damit wartende Downloads nachts von selbst starten. */
public class SchedReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context c, Intent i) {
        try {
            DownloadEngine e = DownloadEngine.get(c);
            // auch nach einem Neustart des Handys: wer gerade laden darf, laedt weiter
            e.kick();
            plan(c, e);
        } catch (Throwable ignored) {
            // egal
        }
    }

    static void plan(Context c, DownloadEngine e) {
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am == null) {
                return;
            }
            PendingIntent pi = PendingIntent.getBroadcast(c, 77, new Intent(c, SchedReceiver.class).setAction("fox.dm.SCHED"),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            am.cancel(pi);
            if (!e.schedOn) {
                return;
            }
            int m = DownloadEngine.minutes(e.schedFrom);
            Calendar t = Calendar.getInstance();
            t.set(Calendar.HOUR_OF_DAY, m / 60);
            t.set(Calendar.MINUTE, m % 60);
            t.set(Calendar.SECOND, 5);
            if (t.getTimeInMillis() <= System.currentTimeMillis() + 2000) {
                t.add(Calendar.DAY_OF_YEAR, 1);
            }
            boolean exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms();
            try {
                if (exact) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t.getTimeInMillis(), pi);
                    return;
                }
            } catch (SecurityException ignored) {
                // genaue Uhrzeit nicht erlaubt: ungefaehr reicht auch
            }
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t.getTimeInMillis(), pi);
        } catch (Throwable ignored) {
            // egal
        }
    }
}
