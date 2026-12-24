package de.foxloader.app;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.annotation.NonNull;
import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Schaut in Ruhe nach, ob Lieblingsprofile neue Videos haben, auch wenn Fox Loader zu ist.
 * Dafuer laeuft dieselbe Oberflaeche unsichtbar (index.html?bg=1) mit den gemerkten Einstellungen;
 * sie prueft die Profile, meldet Neues und startet auf Wunsch die Downloads.
 */
public class WatchWorker extends Worker {

    private static final String NAME = "fox_watch";
    private static volatile boolean busy = false;

    private final CountDownLatch done = new CountDownLatch(1);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newFixedThreadPool(3);
    private WebView web;

    public WatchWorker(@NonNull Context c, @NonNull WorkerParameters p) {
        super(c, p);
    }

    /** Regelmaessig nachsehen (hours = 0 schaltet ab). */
    static void plan(Context c, int hours, boolean wifi) {
        WorkManager wm = WorkManager.getInstance(c);
        if (hours <= 0) {
            wm.cancelUniqueWork(NAME);
            return;
        }
        Constraints con = new Constraints.Builder().setRequiredNetworkType(wifi ? NetworkType.UNMETERED : NetworkType.CONNECTED).build();
        PeriodicWorkRequest r = new PeriodicWorkRequest.Builder(WatchWorker.class, hours, TimeUnit.HOURS)
                .setConstraints(con).setInitialDelay(hours, TimeUnit.HOURS).build();
        // UPDATE behaelt den bisherigen Takt, wenn sich nichts geaendert hat
        wm.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.UPDATE, r);
    }

    @NonNull
    @Override
    public Result doWork() {
        // Ist die App gerade offen, prueft sie selbst
        if (busy || LoaderPlugin.visible) {
            return Result.success();
        }
        busy = true;
        final Context c = getApplicationContext();
        try {
            main.post(() -> {
                try {
                    open(c);
                } catch (Throwable e) {
                    done.countDown();
                }
            });
            done.await(6, TimeUnit.MINUTES);
            main.post(this::close);
            // neue Downloads zu Ende laden lassen (Android gibt einem Hintergrund-Auftrag hoechstens 10 Minuten)
            DownloadEngine e = DownloadEngine.get(c);
            long end = System.currentTimeMillis() + 3L * 60 * 1000;
            Thread.sleep(1500);
            while (!isStopped() && e.runningCount() > 0 && System.currentTimeMillis() < end) {
                Thread.sleep(1000);
            }
        } catch (InterruptedException ignored) {
            main.post(this::close);
        } finally {
            busy = false;
            pool.shutdown();
        }
        return Result.success();
    }

    @Override
    public void onStopped() {
        done.countDown();
    }

    private void close() {
        try {
            if (web != null) {
                web.stopLoading();
                web.destroy();
            }
        } catch (Throwable ignored) {
            // egal
        }
        web = null;
    }

    private static String typeOf(String p) {
        return p.endsWith(".html") ? "text/html" : p.endsWith(".js") ? "text/javascript" : p.endsWith(".css") ? "text/css" : "application/octet-stream";
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private void open(final Context c) {
        web = new WebView(c);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setLoadsImagesAutomatically(false);
        web.addJavascriptInterface(new Bridge(), "FoxBg");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest q) {
                Uri u = q.getUrl();
                String p = u.getPath() == null ? "" : u.getPath();
                if (!"localhost".equals(u.getHost())) {
                    // Diese Seite holt nichts selbst aus dem Netz, alles geht ueber die Bruecke
                    return new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
                }
                try {
                    InputStream in = c.getAssets().open("public" + p);
                    return new WebResourceResponse(typeOf(p), "utf-8", in);
                } catch (Exception e) {
                    return new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest q) {
                return true;
            }

            @Override
            public void onPageStarted(WebView v, String u, Bitmap b) {
                // nichts
            }
        });
        // gleiche Adresse wie in der App: dadurch gleiche Einstellungen, Favoriten und Haekchen
        web.loadUrl("https://localhost/index.html?bg=1");
    }

    private void reply(final String id, final boolean ok, final String json) {
        main.post(() -> {
            try {
                if (web != null) {
                    web.evaluateJavascript("window.__foxBg&&__foxBg(" + JSONObject.quote(id) + "," + ok + "," + json + ")", null);
                }
            } catch (Throwable ignored) {
                // egal
            }
        });
    }

    public class Bridge {
        @JavascriptInterface
        public void call(final String id, final String method, final String json) {
            try {
                pool.execute(() -> {
                    Context c = getApplicationContext();
                    try {
                        JSONObject a = new JSONObject(json == null || json.isEmpty() ? "{}" : json);
                        JSONObject o = new JSONObject();
                        switch (method) {
                            case "get":
                                o = LoaderPlugin.fetch(a);
                                break;
                            case "cookie":
                                o.put("value", LoaderPlugin.cookieOf(a.optString("url", ""), a.optString("name", "")));
                                break;
                            case "logins":
                                o = LoaderPlugin.loginState();
                                break;
                            case "dmAdd":
                                o.put("id", DownloadEngine.get(c).add(a));
                                break;
                            case "notify":
                                DownloadService.note(c, a.optString("title", ""), a.optString("text", ""), a.optString("open", ""));
                                break;
                            default:
                                throw new Exception("Geht nur bei offener App");
                        }
                        reply(id, true, o.toString());
                    } catch (Throwable e) {
                        reply(id, false, JSONObject.quote(String.valueOf(e.getMessage())));
                    }
                });
            } catch (Throwable ignored) {
                // Auftrag ist schon zu Ende
            }
        }

        @JavascriptInterface
        public void finish() {
            done.countDown();
        }
    }
}
