package de.foxloader.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Browser in der App: Adresse eintippen, Tabs, Lesezeichen, Werbeblocker, Video-Erkennung
 * (auch in eingebetteten Seiten) und der Knopf "Laden", der die offene Seite an Fox Loader gibt.
 */
final class FoxBrowser {

    /** Was der Browser vom Rest der App braucht. */
    interface Host {
        boolean isAd(String host, String page);

        /** Datei an den Download-Manager geben; false = ging nicht (z. B. Speicher nicht erlaubt). */
        boolean grab(JSONObject spec);

        void event(String name, JSONObject data);

        /** Von der Seite selbst erzeugte Datei speichern. */
        String save(String name, String mime, byte[] data) throws Exception;
    }

    static final Pattern MEDIA_EXT = Pattern.compile("(?i)\\.(mp4|m4v|webm|mkv|mov|flv|3gp|avi|wmv|m3u8|mp3|m4a|aac|ogg|oga|opus|wav|flac)$");
    static final Pattern SEGMENT = Pattern.compile("(?i)(seg|segment|chunk|frag|fragment|part)[-_]?\\d+|/\\d+\\.(mp4|m4s)$|/init[^/]*$|\\.m4s$");
    // eingebettete Video-Player (Bunny.net Stream), deren Video Fox Loader selbst aufloesen kann
    static final Pattern EMBED = Pattern.compile("(?i)^https?://((iframe|player)\\.mediadelivery\\.net|video\\.bunnycdn\\.com)/(embed|play)/\\d+/[0-9a-f-]{36}");
    private static final Pattern AUDIO = Pattern.compile("(?i)\\.(mp3|m4a|aac|ogg|oga|opus|wav|flac)$");
    private static final String START = "https://start.foxloader/";

    // Laeuft in jeder Seite und in allen eingebetteten Seiten: meldet Videos, Player und Streams ohne Dateiendung
    private static final String SNIFF_JS = "(function(){if(window.__foxSniff)return;window.__foxSniff=1;var seen={};"
            + "function out(u,t){try{if(u&&!seen[u]&&/^https?:/.test(u)){seen[u]=1;FoxSniff.found(u,window===window.top?(document.title||''):'',t||'',location.href);}}catch(x){}}"
            + "function chk(){try{var els=document.querySelectorAll('video,audio,source');for(var i=0;i<els.length;i++)out(els[i].currentSrc||els[i].src||'',els[i].tagName==='AUDIO'?'audio':'video');"
            + "var fr=document.querySelectorAll('iframe');for(var k=0;k<fr.length;k++){var s=fr[k].src||fr[k].getAttribute('data-src')||'';if(/mediadelivery\\.net\\/(embed|play)\\/|video\\.bunnycdn\\.com\\/(embed|play)\\//.test(s))out(s,'');}"
            + "if(window===window.top&&document.title)FoxSniff.title(document.title);}catch(x){}}"
            + "try{var of=window.fetch;window.fetch=function(){return of.apply(this,arguments).then(function(r){try{if(/mpegurl/i.test(r.headers.get('content-type')||''))out(r.url,'hls');}catch(x){}return r;});};}catch(x){}"
            + "try{var os=XMLHttpRequest.prototype.send;XMLHttpRequest.prototype.send=function(){var x=this;x.addEventListener('load',function(){try{if(/mpegurl/i.test(x.getResponseHeader('content-type')||''))out(x.responseURL,'hls');}catch(e){}});return os.apply(this,arguments);};}catch(x){}"
            + "document.addEventListener('DOMContentLoaded',chk);setInterval(chk,2500);})();";
    private static final String HIDE_ADS_JS = "(function(){if(document.getElementById('foxab'))return;var s=document.createElement('style');s.id='foxab';"
            + "s.textContent='[id^=\"ad-\"],[id^=\"ads-\"],[class*=\"advert\"],[class*=\"ad-banner\"],[class*=\"adsbox\"],[class*=\"ad-container\"],"
            + "[class*=\"sponsor\"],iframe[src*=\"ads\"],ins.adsbygoogle,.exo-native-widget,.remove-ads,#video-ad,.video-ad{display:none!important}';"
            + "(document.head||document.documentElement).appendChild(s);})();";

    static class Media {
        String url;
        String ref = "";
        boolean player;
        boolean hls;
        boolean audio;
    }

    class Tab {
        WebView web;
        String pending = "";              // noch nicht geladene Adresse (Tab aus der letzten Sitzung)
        volatile String page = "";
        volatile String title = "";
        volatile String host = "";
        final LinkedHashMap<String, Media> media = new LinkedHashMap<>();
        volatile int ads = 0;
        volatile boolean cleared = false;

        /** Neue Seite: Funde und Zaehler der alten vergessen. */
        void clear() {
            ads = 0;
            synchronized (media) {
                media.clear();
            }
        }

        String url() {
            return page.isEmpty() ? pending : page;
        }
    }

    private final Host host;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Tab> tabs = new ArrayList<>();
    private Tab active;
    private boolean restored = false;
    private boolean adblock = true;
    private JSONArray marks = new JSONArray();
    private JSONArray sites = new JSONArray();

    // Ansicht (nur solange der Browser offen ist)
    private Activity act;
    private Dialog dlg;
    private FrameLayout frame;
    private EditText addr;
    private TextView star;
    private TextView count;
    private TextView shield;
    private TextView reload;
    private TextView fab;
    private View bar;
    private LinearLayout tools;
    private View custom;
    private WebChromeClient.CustomViewCallback customCb;
    private String outUrl;
    private String outRef = "";
    private String action = "close";

    interface Done {
        void on(String action, String url, String ref);
    }

    FoxBrowser(Host h) {
        host = h;
    }

    // ---------------- Hilfen ----------------

    private int dp(int v) {
        return (int) (v * act.getResources().getDisplayMetrics().density + 0.5f);
    }

    static String hostOf(String u) {
        try {
            String h = Uri.parse(u).getHost();
            return h == null ? "" : h.toLowerCase(Locale.ROOT).replaceFirst("^(www|m|mobile)\\.", "");
        } catch (Exception e) {
            return "";
        }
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

    private void toast(final String m) {
        main.post(() -> {
            if (act != null) {
                Toast.makeText(act, m, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private TextView button(String t, int sp, View.OnClickListener l) {
        TextView b = new TextView(act);
        b.setText(t);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        b.setGravity(Gravity.CENTER);
        TypedValue v = new TypedValue();
        if (act.getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, v, true)) {
            b.setBackgroundResource(v.resourceId);
        }
        b.setOnClickListener(l);
        return b;
    }

    /** Knopf mit Zeichen statt Text: Name fuer die Sprachausgabe. */
    private static TextView named(TextView b, String name) {
        b.setContentDescription(name);
        return b;
    }

    private static GradientDrawable round(int color, float r) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(r);
        return g;
    }

    // ---------------- Tabs ----------------

    private SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("foxbrowser", Context.MODE_PRIVATE);
    }

    private void restore() {
        if (restored) {
            return;
        }
        restored = true;
        try {
            JSONArray a = new JSONArray(prefs(act).getString("tabs", "[]"));
            for (int i = 0; i < a.length() && tabs.size() < 12; i++) {
                JSONObject o = a.getJSONObject(i);
                Tab t = new Tab();
                t.pending = o.optString("u", "");
                t.title = o.optString("t", "");
                t.host = hostOf(t.pending);
                if (t.pending.startsWith("https://") && !t.pending.equals(START)) {
                    tabs.add(t);
                }
            }
        } catch (Exception ignored) {
            // ohne alte Tabs
        }
    }

    private void remember() {
        try {
            JSONArray a = new JSONArray();
            for (Tab t : tabs) {
                if (t.url().startsWith("https://") && !t.url().startsWith(START)) {
                    a.put(new JSONObject().put("u", t.url()).put("t", t.title));
                }
            }
            prefs(act).edit().putString("tabs", a.toString()).apply();
        } catch (Exception ignored) {
            // egal
        }
    }

    private Tab add(String url) {
        Tab t = new Tab();
        t.pending = url;
        t.host = hostOf(url);
        tabs.add(t);
        pick(t);
        return t;
    }

    private void pick(Tab t) {
        if (active != null && active != t && active.web != null) {
            active.web.onPause();
        }
        active = t;
        if (t.web == null) {
            t.web = create(t);
            if (t.pending.startsWith(START)) {
                startPage(t);
            } else {
                t.web.loadUrl(t.pending);
            }
        }
        attach();
        t.web.onResume();
        t.web.requestFocus();
        refresh();
    }

    private void attach() {
        if (frame == null || active == null || active.web == null) {
            return;
        }
        for (int i = frame.getChildCount() - 1; i >= 0; i--) {
            if (frame.getChildAt(i) instanceof WebView) {
                frame.removeViewAt(i);
            }
        }
        if (active.web.getParent() != null) {
            ((ViewGroup) active.web.getParent()).removeView(active.web);
        }
        frame.addView(active.web, 0, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void closeTab(Tab t) {
        int i = tabs.indexOf(t);
        if (i < 0) {
            return;
        }
        tabs.remove(i);
        if (t.web != null) {
            if (t.web.getParent() != null) {
                ((ViewGroup) t.web.getParent()).removeView(t.web);
            }
            t.web.destroy();
            t.web = null;
        }
        if (active == t) {
            active = null;
            if (tabs.isEmpty()) {
                dlg.dismiss();
                return;
            }
            pick(tabs.get(Math.min(i, tabs.size() - 1)));
        }
        refresh();
    }

    // ---------------- WebView eines Tabs ----------------

    public class Sniff {
        final Tab t;

        Sniff(Tab t) {
            this.t = t;
        }

        @JavascriptInterface
        public void found(String u, String title, String type, String page) {
            if (title != null && !title.isEmpty()) {
                t.title = title;
            }
            look(t, u, page, type);
        }

        @JavascriptInterface
        public void title(String s) {
            if (s != null && !s.isEmpty()) {
                t.title = s;
            }
        }

        @JavascriptInterface
        public void blob(String name, String mime, String data) {
            try {
                int k = data.indexOf(',');
                byte[] b = android.util.Base64.decode(k >= 0 ? data.substring(k + 1) : data, android.util.Base64.DEFAULT);
                toast("\u2B07 " + host.save(name, mime, b) + " gespeichert \u2013 siehe Downloads");
            } catch (Exception e) {
                toast("Datei lie\u00DF sich nicht speichern");
            }
        }
    }

    private void look(Tab t, String u, String ref, String type) {
        try {
            if (u == null || !(u.startsWith("https://") || u.startsWith("http://"))) {
                return;
            }
            Uri x = Uri.parse(u);
            String path = x.getPath() == null ? "" : x.getPath();
            String h = x.getHost() == null ? "" : x.getHost().toLowerCase(Locale.ROOT);
            if (h.contains("googlevideo.com") || h.contains("doubleclick") || host.isAd(h, t.host)) {
                return;
            }
            boolean player = EMBED.matcher(u).find();
            boolean hls = "hls".equals(type) || path.toLowerCase(Locale.ROOT).endsWith(".m3u8");
            boolean tag = "video".equals(type) || "audio".equals(type);
            if (!player && !hls && (SEGMENT.matcher(path).find() || !(tag || MEDIA_EXT.matcher(path).find()))) {
                return;
            }
            synchronized (t.media) {
                Media old = t.media.get(u);
                if (old != null) {
                    if (old.ref.isEmpty() && ref != null) {
                        old.ref = ref;
                    }
                    return;
                }
                if (t.media.size() >= 50) {
                    return;
                }
                Media m = new Media();
                m.url = u;
                m.ref = ref == null ? "" : ref;
                m.player = player;
                m.hls = hls;
                m.audio = !hls && ("audio".equals(type) || AUDIO.matcher(path).find());
                t.media.put(u, m);
            }
            main.post(this::refresh);
        } catch (Exception ignored) {
            // egal
        }
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface", "RequiresFeature"})
    private WebView create(final Tab t) {
        final WebView w = new WebView(act);
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setUserAgentString(LoaderPlugin.UA);
        s.setSupportMultipleWindows(false);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setMediaPlaybackRequiresUserGesture(true);
        s.setSupportZoom(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true);
        w.addJavascriptInterface(new Sniff(t), "FoxSniff");
        boolean early = false;
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                HashSet<String> all = new HashSet<>();
                all.add("*");
                WebViewCompat.addDocumentStartJavaScript(w, SNIFF_JS, all);
                early = true;
            }
        } catch (Throwable ignored) {
            // aeltere WebView: Erkennung startet dann nach dem Laden
        }
        final boolean injected = early;
        w.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView v, String u, Bitmap icon) {
                t.page = u;
                t.host = hostOf(u);
                t.title = "";
                if (!t.cleared) {
                    t.clear();
                }
                t.cleared = false;
                refresh();
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest q) {
                if (q.isForMainFrame()) {
                    t.clear();
                    t.cleared = true;
                    return null;
                }
                if (adblock && host.isAd(q.getUrl().getHost(), t.host)) {
                    t.ads++;
                    main.post(FoxBrowser.this::refresh);
                    return new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
                }
                look(t, q.getUrl().toString(), header(q, "Referer"), "");
                return null;
            }

            @Override
            public void onPageFinished(WebView v, String u) {
                if (!injected) {
                    v.evaluateJavascript(SNIFF_JS, null);
                }
                if (adblock) {
                    v.evaluateJavascript(HIDE_ADS_JS, null);
                }
                refresh();
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest q) {
                String x = q.getUrl().toString();
                if (x.startsWith("magnet:")) {
                    magnet(x);
                    return true;
                }
                // keine fremden Apps oder Werbe-Weiterleitungen starten
                return !(x.startsWith("https://") || x.startsWith("http://"));
            }

            @Override
            public void doUpdateVisitedHistory(WebView v, String u, boolean r) {
                t.page = u;
                t.host = hostOf(u);
                refresh();
            }
        });
        w.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onReceivedTitle(WebView v, String s) {
                if (s != null && !s.startsWith("http")) {
                    t.title = s;
                }
            }

            @Override
            public void onProgressChanged(WebView v, int p) {
                if (t == active && reload != null) {
                    reload.setText(p < 100 ? "\u2715" : "\u21BB");
                }
            }

            @Override
            public void onShowCustomView(View v, CustomViewCallback cb) {
                if (dlg == null || custom != null) {
                    cb.onCustomViewHidden();
                    return;
                }
                custom = v;
                customCb = cb;
                v.setBackgroundColor(Color.BLACK);
                frame.addView(v, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                bar.setVisibility(View.GONE);
                tools.setVisibility(View.GONE);
                fab.setVisibility(View.GONE);
                systemBars(false);
            }

            @Override
            public void onHideCustomView() {
                leaveFull();
            }
        });
        w.setDownloadListener((u, ua, cd, mime, len) -> download(t, u, ua, cd, mime));
        w.setOnLongClickListener(v -> longPress(t));
        return w;
    }

    private void leaveFull() {
        if (custom == null) {
            return;
        }
        frame.removeView(custom);
        custom = null;
        if (customCb != null) {
            customCb.onCustomViewHidden();
            customCb = null;
        }
        bar.setVisibility(View.VISIBLE);
        tools.setVisibility(View.VISIBLE);
        systemBars(true);
        refresh();
    }

    /** Statusleiste und Navigationsleiste fuer Vollbild-Videos aus- und wieder einblenden. */
    private void systemBars(boolean show) {
        if (dlg != null && dlg.getWindow() != null) {
            dlg.getWindow().getDecorView().setSystemUiVisibility(show ? 0
                    : View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }
    }

    static String header(WebResourceRequest q, String name) {
        try {
            Map<String, String> h = q.getRequestHeaders();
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

    // ---------------- Laden aus dem Browser ----------------

    private boolean grab(Tab t, String u, String name, String ext, String mime, String kind, boolean hls, String ref, boolean own) {
        try {
            JSONObject o = new JSONObject();
            o.put("url", u);
            o.put("type", hls ? "hls" : "file");
            o.put("name", name == null ? "" : name);
            o.put("ext", hls ? "mp4" : ext == null ? "" : ext);
            if (mime != null && !mime.isEmpty() && !mime.contains("octet-stream")) {
                o.put("mime", mime);
            }
            o.put("kind", hls ? "video" : kind);
            JSONObject h = new JSONObject();
            h.put("User-Agent", LoaderPlugin.UA);
            String r = ref == null || ref.isEmpty() ? t.page : ref;
            if (r.startsWith("http")) {
                h.put("Referer", r);
                if (own) {
                    // so, wie der Player der Seite die Adresse selbst abgefragt hat
                    Uri p = Uri.parse(r);
                    h.put("Origin", p.getScheme() + "://" + p.getHost() + (p.getPort() > 0 ? ":" + p.getPort() : ""));
                }
            }
            o.put("headers", h);
            o.put("cookies", true);
            o.put("meta", new JSONObject().put("src", "browser").put("page", t.page).put("title", t.title).toString());
            return host.grab(o);
        } catch (Exception e) {
            return false;
        }
    }

    private void fromPage(Tab t, Media m, String kind) {
        String fn = "";
        try {
            fn = Uri.parse(m.url).getLastPathSegment();
        } catch (Exception ignored) {
            // ohne Namen
        }
        fn = fn == null ? "" : fn;
        int dot = fn.lastIndexOf('.');
        String base = dot > 0 ? fn.substring(0, dot) : fn;
        String ext = dot > 0 && fn.length() - dot <= 6 ? fn.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
        String title = t.title == null ? "" : t.title.replaceAll("\\s+", " ").trim();
        boolean ok = grab(t, m.url, title.isEmpty() || "file".equals(kind) ? base : title, ext, "", m.audio ? "audio" : kind, m.hls, m.ref, !m.ref.isEmpty());
        toast(ok ? "\u2B07 Wird geladen \u2013 siehe Downloads" : "Download konnte nicht starten");
    }

    private void download(Tab t, String u, String ua, String cd, String mime) {
        if (u == null) {
            return;
        }
        String fn = u.startsWith("blob:") || u.startsWith("data:") ? URLUtil.guessFileName(u, cd, mime) : DownloadEngine.fileName(u, cd, mime);
        int dot = fn.lastIndexOf('.');
        String base = dot > 0 ? fn.substring(0, dot) : fn;
        String ext = dot > 0 ? fn.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
        if (u.startsWith("blob:") || u.startsWith("data:")) {
            // von der Seite selbst erzeugte Datei: aus der Seite holen
            toast("Datei wird geholt \u2026");
            t.web.evaluateJavascript("(function(){fetch(" + JSONObject.quote(u) + ").then(function(r){return r.blob();}).then(function(b){"
                    + "if(b.size>62914560)throw 0;var a=document.querySelector('a[href=" + JSONObject.quote(u).replace("'", "\\'") + "]'),n=(a&&a.download)||'';"
                    + "var f=new FileReader();f.onload=function(){FoxSniff.blob(n||" + JSONObject.quote(fn) + ",b.type||'',String(f.result));};f.readAsDataURL(b);}).catch(function(){});})();", null);
            return;
        }
        if (!(u.startsWith("https://") || u.startsWith("http://"))) {
            toast("Diese Datei kann ich nicht laden.");
            return;
        }
        boolean ok;
        if ("torrent".equals(ext) || (mime != null && mime.contains("bittorrent"))) {
            try {
                ok = host.grab(new JSONObject().put("type", "torrent").put("url", u).put("cookies", true).put("name", base)
                        .put("headers", new JSONObject().put("Referer", t.page)).put("meta", "{\"src\":\"torrent\",\"p\":\"torrent\"}"));
            } catch (Exception e) {
                ok = false;
            }
        } else {
            ok = grab(t, u, base, ext, mime, "auto", false, t.page, false);
        }
        toast(ok ? "\u2B07 " + fn + " wird geladen \u2013 siehe Downloads" : "Download konnte nicht starten");
        if (t.page.isEmpty() && tabs.size() > 1) {
            closeTab(t);
        }
    }

    private void magnet(String m) {
        try {
            host.event("magnet", new JSONObject().put("text", m));
        } catch (Exception ignored) {
            // egal
        }
        toast("Torrent erkannt \u2013 siehe Downloads");
    }

    private void leave(String url, String ref) {
        outUrl = url;
        outRef = ref;
        action = "load";
        dlg.dismiss();
    }

    private void showMedia() {
        final Tab t = active;
        final List<Media> l;
        synchronized (t.media) {
            l = new ArrayList<>(t.media.values());
        }
        if (l.isEmpty()) {
            return;
        }
        l.sort((a, b) -> (b.player ? 2 : b.hls ? 1 : 0) - (a.player ? 2 : a.hls ? 1 : 0));
        final LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        final Dialog d = sheet("Gefundene Videos (" + l.size() + ")", box);
        for (final Media m : l) {
            String n = m.player ? "\u25B6  Eingebetteter Video-Player" : m.hls ? "\uD83D\uDCFA  Stream (beste Qualit\u00E4t)" : (m.audio ? "\uD83C\uDFB5  " : "\uD83C\uDFAC  ") + shortName(m.url);
            box.addView(line(n, "Antippen zum Laden \u00B7 " + hostOf(m.url), false, v -> {
                d.dismiss();
                if (m.player) {
                    leave(m.url, t.page);
                } else {
                    fromPage(t, m, "auto");
                }
            }, null));
        }
        d.show();
    }

    private boolean longPress(final Tab t) {
        WebView.HitTestResult hr = t.web.getHitTestResult();
        if (hr == null) {
            return false;
        }
        final String ex = hr.getExtra();
        int ty = hr.getType();
        final boolean img = ty == WebView.HitTestResult.IMAGE_TYPE || ty == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE;
        if (ex == null || !(img || ty == WebView.HitTestResult.SRC_ANCHOR_TYPE)) {
            return false;
        }
        if (ex.startsWith("magnet:")) {
            magnet(ex);
            return true;
        }
        if (!(ex.startsWith("https://") || ex.startsWith("http://"))) {
            return false;
        }
        final Media m = new Media();
        m.url = ex;
        final LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        final Dialog d = sheet(shortName(ex), box);
        if (img) {
            box.addView(pickLine(d, "Bild speichern", () -> fromPage(t, m, "image")));
            box.addView(pickLine(d, "Bild in Fox Loader \u00F6ffnen", () -> leave(ex, t.page)));
            box.addView(pickLine(d, "Bildadresse kopieren", () -> copy(ex)));
        } else {
            box.addView(pickLine(d, "In Fox Loader \u00F6ffnen (Video suchen)", () -> leave(ex, t.page)));
            box.addView(pickLine(d, "In neuem Tab \u00F6ffnen", () -> add(ex)));
            box.addView(pickLine(d, "Als Datei laden", () -> fromPage(t, m, "auto")));
            box.addView(pickLine(d, "Link kopieren", () -> copy(ex)));
        }
        d.show();
        return true;
    }

    private LinearLayout pickLine(final Dialog d, String text, final Runnable r) {
        return line(text, "", false, v -> {
            d.dismiss();
            r.run();
        }, null);
    }

    private void copy(String s) {
        ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Link", s));
            toast("Kopiert");
        }
    }

    // ---------------- Lesezeichen, Startseite, Adresse ----------------

    private int markIndex(String u) {
        for (int i = 0; i < marks.length(); i++) {
            JSONObject m = marks.optJSONObject(i);
            if (m != null && m.optString("u").equals(u)) {
                return i;
            }
        }
        return -1;
    }

    private void saveMarks() {
        try {
            host.event("marks", new JSONObject().put("list", marks));
        } catch (Exception ignored) {
            // egal
        }
        refresh();
    }

    private void toggleMark() {
        Tab t = active;
        if (t == null || !t.page.startsWith("http") || t.page.startsWith(START)) {
            return;
        }
        int i = markIndex(t.page);
        try {
            if (i >= 0) {
                marks.remove(i);
                toast("Lesezeichen entfernt");
            } else {
                JSONArray n = new JSONArray();
                n.put(new JSONObject().put("t", t.title.isEmpty() ? hostOf(t.page) : t.title).put("u", t.page));
                for (int k = 0; k < marks.length(); k++) {
                    n.put(marks.get(k));
                }
                marks = n;
                toast("Lesezeichen gespeichert");
            }
        } catch (Exception ignored) {
            // egal
        }
        saveMarks();
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private void tiles(StringBuilder b, JSONArray l, String kt, String ku) {
        for (int i = 0; i < l.length() && i < 60; i++) {
            JSONObject m = l.optJSONObject(i);
            if (m == null || !m.optString(ku).startsWith("http")) {
                continue;
            }
            String t = m.optString(kt);
            b.append("<a href=\"").append(esc(m.optString(ku))).append("\"><i>").append(esc(t.isEmpty() ? "?" : t.substring(0, 1).toUpperCase(Locale.GERMANY)))
                    .append("</i><span>").append(esc(t)).append("</span></a>");
        }
    }

    private void startPage(Tab t) {
        StringBuilder b = new StringBuilder("<!doctype html><html lang=\"de\"><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>Neuer Tab</title><style>"
                + ":root{color-scheme:light dark;--b:#f7f5f2;--s:#fff;--f:#17130f;--m:#6f685f;--l:#e6e0d9}@media(prefers-color-scheme:dark){:root{--b:#0c0c0f;--s:#18181d;--f:#f4f4f6;--m:#a4a4ae;--l:#2b2b32}}"
                + "body{margin:0;background:var(--b);color:var(--f);font:400 16px/1.4 sans-serif;padding:22px 16px}h1{font-size:22px;margin:0 0 14px}h2{font-size:13px;color:var(--m);margin:24px 0 10px}"
                + "div{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:10px}a{display:flex;align-items:center;gap:10px;background:var(--s);border:1px solid var(--l);border-radius:16px;padding:11px;color:inherit;text-decoration:none;font-weight:600;min-width:0}"
                + "i{flex:none;width:32px;height:32px;border-radius:10px;background:#ff7a1a;color:#1b0c02;display:grid;place-items:center;font-style:normal;font-weight:800}span{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}</style>"
                + "<h1>Wohin?</h1><div>");
        tiles(b, sites, "t", "u");
        b.append("</div>");
        if (marks.length() > 0) {
            b.append("<h2>Lesezeichen</h2><div>");
            tiles(b, marks, "t", "u");
            b.append("</div>");
        }
        t.web.loadDataWithBaseURL(START, b.append("</html>").toString(), "text/html", "utf-8", START);
    }

    /** Eingabe der Adresszeile: Adresse oeffnen oder danach suchen. */
    static String toUrl(String text) {
        String s = text == null ? "" : text.trim();
        if (s.isEmpty()) {
            return "";
        }
        if (s.matches("(?i)^https?://.*")) {
            return s;
        }
        if (s.matches("(?i)^[^\\s/]+\\.[a-z]{2,}([/:?#].*)?$")) {
            return "https://" + s;
        }
        return "https://www.google.com/search?q=" + Uri.encode(s);
    }

    private void goTo(String text) {
        if (text != null && text.trim().startsWith("magnet:")) {
            magnet(text.trim());
            return;
        }
        String u = toUrl(text);
        if (!u.isEmpty() && active != null) {
            active.web.loadUrl(u);
        }
    }

    private void hideKeys() {
        InputMethodManager im = (InputMethodManager) act.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (im != null && addr != null) {
            im.hideSoftInputFromWindow(addr.getWindowToken(), 0);
        }
        if (addr != null) {
            addr.clearFocus();
        }
        if (active != null && active.web != null) {
            active.web.requestFocus();
        }
    }

    // ---------------- Listen: Tabs und Menue ----------------

    private Dialog sheet(String title, LinearLayout list) {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(16), dp(18), dp(10));
        box.setBackground(round(Color.rgb(29, 29, 35), dp(22)));
        TextView h = new TextView(act);
        h.setText(title);
        h.setTextColor(Color.WHITE);
        h.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        h.setTypeface(null, android.graphics.Typeface.BOLD);
        h.setPadding(0, 0, 0, dp(8));
        box.addView(h);
        ScrollView sv = new ScrollView(act);
        sv.addView(list);
        box.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        Dialog d = new Dialog(act, android.R.style.Theme_Material_Dialog_NoActionBar);
        d.setContentView(box);
        if (d.getWindow() != null) {
            d.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
            d.getWindow().setLayout((int) (act.getResources().getDisplayMetrics().widthPixels * 0.94), ViewGroup.LayoutParams.WRAP_CONTENT);
            d.getWindow().setGravity(Gravity.BOTTOM);
        }
        return d;
    }

    private LinearLayout line(String text, String sub, boolean on, View.OnClickListener tap, View.OnClickListener del) {
        LinearLayout r = new LinearLayout(act);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(12), dp(4), dp(2), dp(4));
        r.setBackground(round(on ? Color.rgb(70, 48, 31) : Color.rgb(42, 42, 50), dp(14)));
        LinearLayout c = new LinearLayout(act);
        c.setOrientation(LinearLayout.VERTICAL);
        TextView a = new TextView(act);
        a.setText(text);
        a.setTextColor(Color.WHITE);
        a.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        a.setSingleLine(true);
        a.setEllipsize(TextUtils.TruncateAt.END);
        c.addView(a);
        if (!sub.isEmpty()) {
            TextView b = new TextView(act);
            b.setText(sub);
            b.setTextColor(Color.rgb(164, 164, 174));
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            b.setSingleLine(true);
            b.setEllipsize(TextUtils.TruncateAt.END);
            c.addView(b);
        }
        r.addView(c, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (del != null) {
            r.addView(named(button("\u2715", 17, del), "Entfernen"), new LinearLayout.LayoutParams(dp(46), dp(44)));
        } else {
            r.setMinimumHeight(dp(50));
        }
        r.setOnClickListener(tap);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(6));
        r.setLayoutParams(lp);
        return r;
    }

    private void showTabs() {
        final LinearLayout l = new LinearLayout(act);
        l.setOrientation(LinearLayout.VERTICAL);
        final Dialog d = sheet("Tabs", l);
        l.addView(line("\uFF0B  Neuer Tab", "", false, v -> {
            d.dismiss();
            add(START);
        }, null));
        for (final Tab t : new ArrayList<>(tabs)) {
            final LinearLayout[] row = new LinearLayout[1];
            row[0] = line(t.title.isEmpty() ? (t.url().startsWith(START) ? "Neuer Tab" : hostOf(t.url())) : t.title, t.url().startsWith(START) ? "" : hostOf(t.url()), t == active, v -> {
                d.dismiss();
                pick(t);
            }, v -> {
                l.removeView(row[0]);
                boolean last = tabs.size() == 1;
                if (last) {
                    d.dismiss();
                }
                closeTab(t);
            });
            l.addView(row[0]);
        }
        d.show();
    }

    private void showMenu() {
        final LinearLayout l = new LinearLayout(act);
        l.setOrientation(LinearLayout.VERTICAL);
        final Dialog d = sheet("Lesezeichen und Seiten", l);
        l.addView(line("\uD83D\uDEE1  Werbeblocker ist " + (adblock ? "an" : "aus"), "Antippen zum " + (adblock ? "Ausschalten" : "Einschalten"), adblock, v -> {
            d.dismiss();
            adblock = !adblock;
            try {
                host.event("adblock", new JSONObject().put("on", adblock));
            } catch (Exception ignored) {
                // egal
            }
            active.web.reload();
            refresh();
        }, null));
        for (int i = 0; i < marks.length(); i++) {
            final JSONObject m = marks.optJSONObject(i);
            if (m == null) {
                continue;
            }
            final LinearLayout[] row = new LinearLayout[1];
            row[0] = line("\u2605  " + m.optString("t"), hostOf(m.optString("u")), false, v -> {
                d.dismiss();
                active.web.loadUrl(m.optString("u"));
            }, v -> {
                int k = markIndex(m.optString("u"));
                if (k >= 0) {
                    marks.remove(k);
                    saveMarks();
                }
                l.removeView(row[0]);
            });
            l.addView(row[0]);
        }
        for (int i = 0; i < sites.length(); i++) {
            final JSONObject m = sites.optJSONObject(i);
            if (m != null) {
                l.addView(line(m.optString("t"), "", false, v -> {
                    d.dismiss();
                    active.web.loadUrl(m.optString("u"));
                }, null));
            }
        }
        d.show();
    }

    /** Leisten auf den Stand des aktiven Tabs bringen. */
    private void refresh() {
        if (dlg == null || active == null || custom != null) {
            return;
        }
        String u = active.url();
        boolean st = u.startsWith(START) || u.startsWith("about:");
        if (!addr.hasFocus()) {
            addr.setText(st ? "" : u.replaceFirst("^https://(www\\.)?", "").replaceFirst("^([^/]+)/$", "$1"));
        }
        boolean m = markIndex(u) >= 0;
        star.setText(m ? "\u2605" : "\u2606");
        star.setTextColor(m ? Color.rgb(255, 122, 26) : Color.WHITE);
        count.setText(String.valueOf(tabs.size()));
        shield.setText(adblock ? "\uD83D\uDEE1 " + active.ads : "\uD83D\uDEE1 aus");
        int n;
        synchronized (active.media) {
            n = active.media.size();
        }
        fab.setText("\uD83C\uDFAC " + n);
        fab.setVisibility(n > 0 ? View.VISIBLE : View.GONE);
    }

    // ---------------- Oeffnen ----------------

    void open(Activity a, String url, boolean block, JSONArray mk, JSONArray st, final Done done) {
        act = a;
        adblock = block;
        if (mk != null) {
            marks = mk;
        }
        if (st != null) {
            sites = st;
        }
        outUrl = null;
        outRef = "";
        action = "close";
        restore();

        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(17, 17, 20));
        // Wechselt der Tab, soll nicht die Adresszeile den Fokus bekommen
        root.setFocusableInTouchMode(true);
        root.setDescendantFocusability(ViewGroup.FOCUS_BEFORE_DESCENDANTS);
        if (Build.VERSION.SDK_INT >= 26) {
            root.setDefaultFocusHighlightEnabled(false);
        }

        LinearLayout top = new LinearLayout(act);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(4), dp(6), dp(6), dp(6));
        bar = top;
        top.addView(named(button("\u2715", 19, v -> dlg.dismiss()), "Browser schlie\u00DFen"), new LinearLayout.LayoutParams(dp(44), dp(44)));
        addr = new EditText(act);
        addr.setSingleLine(true);
        addr.setTextColor(Color.WHITE);
        addr.setHintTextColor(Color.rgb(150, 150, 160));
        addr.setHint("Adresse oder Suche");
        addr.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        addr.setPadding(dp(14), 0, dp(14), 0);
        addr.setBackground(round(Color.rgb(42, 42, 50), dp(21)));
        addr.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        addr.setImeOptions(EditorInfo.IME_ACTION_GO | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        addr.setSelectAllOnFocus(true);
        addr.setOnFocusChangeListener((v, on) -> {
            if (on && active != null && active.url().startsWith("http") && !active.url().startsWith(START)) {
                addr.setText(active.url());
                addr.post(() -> addr.selectAll());
            } else if (!on) {
                refresh();
            }
        });
        addr.setOnEditorActionListener((v, id, ev) -> {
            if (id == EditorInfo.IME_ACTION_GO || (ev != null && ev.getKeyCode() == KeyEvent.KEYCODE_ENTER && ev.getAction() == KeyEvent.ACTION_DOWN)) {
                String s = addr.getText().toString();
                hideKeys();
                goTo(s);
                return true;
            }
            return false;
        });
        top.addView(addr, new LinearLayout.LayoutParams(0, dp(42), 1f));
        star = named(button("\u2606", 23, v -> toggleMark()), "Lesezeichen");
        top.addView(star, new LinearLayout.LayoutParams(dp(44), dp(44)));
        root.addView(top, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        frame = new FrameLayout(act);
        frame.setBackgroundColor(Color.WHITE);
        fab = named(button("", 17, v -> showMedia()), "Gefundene Videos");
        fab.setBackground(round(Color.rgb(232, 100, 12), dp(28)));
        fab.setPadding(dp(18), dp(12), dp(18), dp(12));
        fab.setElevation(dp(6));
        fab.setVisibility(View.GONE);
        FrameLayout.LayoutParams fl = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.END);
        fl.setMargins(0, 0, dp(16), dp(20));
        frame.addView(fab, fl);
        root.addView(frame, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        tools = new LinearLayout(act);
        tools.setGravity(Gravity.CENTER_VERTICAL);
        tools.setPadding(dp(4), dp(5), dp(8), dp(5));
        LinearLayout.LayoutParams one = new LinearLayout.LayoutParams(0, dp(44), 1f);
        tools.addView(named(button("\u2039", 27, v -> {
            if (active != null && active.web.canGoBack()) {
                active.web.goBack();
            }
        }), "Zur\u00FCck"), one);
        tools.addView(named(button("\u203A", 27, v -> {
            if (active != null && active.web.canGoForward()) {
                active.web.goForward();
            }
        }), "Vor"), one);
        reload = button("\u21BB", 20, v -> {
            if (active == null) {
                return;
            }
            if (active.web.getProgress() < 100) {
                active.web.stopLoading();
            } else {
                active.web.reload();
            }
        });
        tools.addView(named(reload, "Neu laden"), one);
        count = named(button("1", 14, v -> showTabs()), "Tabs");
        GradientDrawable cg = round(Color.TRANSPARENT, dp(6));
        cg.setStroke(dp(2), Color.WHITE);
        FrameLayout cf = new FrameLayout(act);
        count.setBackground(cg);
        count.setTypeface(null, android.graphics.Typeface.BOLD);
        cf.addView(count, new FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER));
        cf.setOnClickListener(v -> showTabs());
        tools.addView(cf, one);
        shield = named(button("", 12, v -> showMenu()), "Werbeblocker");
        shield.setTextColor(Color.rgb(120, 220, 160));
        tools.addView(shield, one);
        tools.addView(named(button("\u2630", 19, v -> showMenu()), "Men\u00FC"), one);
        TextView load = button("\u2193 Laden", 16, v -> {
            if (active != null && active.url().startsWith("http") && !active.url().startsWith(START)) {
                leave(active.url(), "");
            }
        });
        load.setTypeface(null, android.graphics.Typeface.BOLD);
        load.setBackground(round(Color.rgb(232, 100, 12), dp(14)));
        load.setPadding(dp(16), 0, dp(16), 0);
        tools.addView(load, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)));
        root.addView(tools, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        dlg = new Dialog(act, android.R.style.Theme_Black_NoTitleBar);
        dlg.setContentView(root);
        android.view.Window win = dlg.getWindow();
        if (win != null) {
            // Tastatur schiebt die Seite hoch, statt Eingabefelder zu verdecken
            win.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            win.addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            win.setStatusBarColor(Color.rgb(17, 17, 20));
            win.setNavigationBarColor(Color.rgb(17, 17, 20));
        }
        dlg.setOnKeyListener((di, code, ev) -> {
            if (code != KeyEvent.KEYCODE_BACK) {
                return false;
            }
            if (ev.getAction() == KeyEvent.ACTION_UP) {
                if (custom != null) {
                    leaveFull();
                } else if (addr.hasFocus()) {
                    hideKeys();
                } else if (active != null && active.web.canGoBack()) {
                    active.web.goBack();
                } else {
                    dlg.dismiss();
                }
            }
            return true;
        });
        dlg.setOnDismissListener(di -> {
            leaveFull();
            remember();
            for (Tab t : tabs) {
                if (t.web == null) {
                    continue;
                }
                try {
                    t.web.evaluateJavascript("document.querySelectorAll('video,audio').forEach(function(m){try{m.pause()}catch(e){}})", null);
                    t.web.onPause();
                    if (t.web.getParent() != null) {
                        ((ViewGroup) t.web.getParent()).removeView(t.web);
                    }
                } catch (Exception ignored) {
                    // egal
                }
            }
            dlg = null;
            frame = null;
            done.on(action, outUrl == null ? "" : outUrl, outRef);
        });
        dlg.show();

        // Seite oeffnen: gibt es schon einen Tab mit derselben Seite, geht es dort weiter
        String h = hostOf(url);
        Tab hit = null;
        for (Tab t : tabs) {
            if (!h.isEmpty() && h.equals(hostOf(t.url()))) {
                hit = t;
            }
        }
        if (hit != null) {
            pick(hit);
        } else if (active != null && active.url().startsWith(START) && tabs.contains(active)) {
            active.web.loadUrl(url);
            pick(active);
        } else {
            add(url);
        }
    }
}
