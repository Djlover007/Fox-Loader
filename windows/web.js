'use strict';
// Alles, was echte Webseiten braucht: Werbeblocker, Video-Erkennung, unsichtbare Seiten, Anmeldungen.
const { BrowserWindow, shell } = require('electron');
const fs = require('fs');
const path = require('path');
const net = require('./net');

const MEDIA_EXT = /\.(mp4|m4v|webm|mkv|mov|flv|3gp|avi|wmv|m3u8|mp3|m4a|aac|ogg|oga|opus|wav|flac)$/i;
const SEGMENT = /(seg|segment|chunk|frag|fragment|part)[-_]?\d+|\/\d+\.(mp4|m4s)$|\/init[^/]*$|\.m4s$/i;
// eingebettete Video-Player (Bunny.net Stream), deren Video Fox Loader selbst aufloesen kann
const EMBED = /^https?:\/\/((iframe|player)\.mediadelivery\.net|video\.bunnycdn\.com)\/(embed|play)\/\d+\/[0-9a-f-]{36}/i;
const NEVER = /googlevideo\.com|doubleclick/i;

const SITES = {
  instagram: { url: 'https://www.instagram.com', login: 'https://www.instagram.com/accounts/login/', cookie: 'sessionid', domains: ['instagram.com'], name: 'Instagram' },
  facebook: { url: 'https://www.facebook.com', login: 'https://www.facebook.com/login/', cookie: 'c_user', domains: ['facebook.com'], name: 'Facebook' },
  x: { url: 'https://x.com', login: 'https://x.com/i/flow/login', cookie: 'auth_token', domains: ['x.com', 'twitter.com'], name: 'X' }
};

function hostOf(u) { try { return new URL(u).hostname.toLowerCase().replace(/^(www|m|mobile)\./, ''); } catch (e) { return ''; } }
function pathOf(u) { try { return new URL(u).pathname; } catch (e) { return ''; } }
const sleep = ms => new Promise(r => setTimeout(r, ms));

// sucht in einem Rahmen nach Video-Adressen und eingebetteten Playern
const FIND_JS = "(function(){try{var o={t:document.title||'',v:[],f:[]};var vs=document.querySelectorAll('video,audio,source');for(var i=0;i<vs.length;i++){var s=vs[i].currentSrc||vs[i].src||'';if(/^https?:/.test(s))o.v.push(s);}"
  + "var fr=document.querySelectorAll('iframe');for(var j=0;j<fr.length;j++){var q=fr[j].src||fr[j].getAttribute('data-src')||'';if(q)o.f.push(q);}return o;}catch(x){return {t:'',v:[],f:[]};}})()";
const HTML_JS = "(function(){var h=document.documentElement.outerHTML||'';return {u:location.href,h:h.length>1500000?h.slice(0,1500000):h};})()";
const HIDE_ADS = '[id^="ad-"],[id^="ads-"],[class*="advert"],[class*="ad-banner"],[class*="adsbox"],[class*="ad-container"],iframe[src*="ads"],ins.adsbygoogle,.exo-native-widget,.remove-ads,#video-ad,.video-ad{display:none!important}';

class Web {
  constructor(o) {
    this.ses = o.session; this.dir = o.dataDir; this.emit = o.emit; this.watch = new Map(); this.refs = new Map(); this.ads = new Set(require('./adhosts')); this.listed = false;
    this.fetchWin = null; this.fetchOrigin = ''; this.grabWin = null; this.grabMatch = '';
    const wr = this.ses.webRequest;
    wr.onBeforeRequest((d, cb) => {
      const w = this.watch.get(d.webContentsId);
      if (!w || !w.adblock || d.resourceType === 'mainFrame') return cb({});
      let h = ''; try { h = new URL(d.url).hostname.toLowerCase(); } catch (e) { return cb({}); }
      if (!this.isAd(h, w.host)) return cb({});
      if (w.onAd) w.onAd(d.url);
      cb({ cancel: true });
    });
    wr.onBeforeSendHeaders((d, cb) => {
      const w = this.watch.get(d.webContentsId);
      if (w && w.onMedia && d.resourceType !== 'mainFrame') {
        const ref = d.requestHeaders.Referer || d.requestHeaders.referer || d.referrer || '';
        if (this.refs.size > 2000) this.refs.clear();
        this.refs.set(d.id, ref);
        this.look(w, d.url, ref, '');
      }
      cb({ requestHeaders: d.requestHeaders });
    });
    // Streams und Videos ohne Dateiendung erkennt man erst am Inhaltstyp der Antwort
    wr.onHeadersReceived((d, cb) => {
      cb({});
      const w = this.watch.get(d.webContentsId); if (!w || !w.onMedia || d.resourceType === 'mainFrame' || d.statusCode >= 400) return;
      const h = {}; for (const k of Object.keys(d.responseHeaders || {})) h[k.toLowerCase()] = String([].concat(d.responseHeaders[k])[0] || '');
      const ct = (h['content-type'] || '').toLowerCase(), ref = this.refs.get(d.id) || ''; this.refs.delete(d.id);
      const size = net.totalFromRange(h['content-range']) > 0 ? net.totalFromRange(h['content-range']) : net.contentLength(h);
      if (/mpegurl/.test(ct)) this.look(w, d.url, ref, 'hls', size);
      else if (d.resourceType === 'media' && /^(video|audio)\//.test(ct) && !/mp2t/.test(ct)) this.look(w, d.url, ref, ct, size);
      else if (w.onSize && size > 0) w.onSize(d.url, size);
    });
    wr.onErrorOccurred(d => this.refs.delete(d.id));
    // Webseiten bekommen keine Rechte (Kamera, Standort, Benachrichtigungen …), nur Vollbild
    this.ses.setPermissionRequestHandler((wc, perm, cb, det) => {
      if (perm === 'openExternal') { cb(false); const u = String((det && det.externalURL) || ''); if (/^magnet:/i.test(u)) this.emit('magnet', { text: u }); return; }
      cb(perm === 'fullscreen' || perm === 'pointerLock' || perm === 'clipboard-sanitized-write');
    });
    this.ses.setPermissionCheckHandler((wc, perm) => perm === 'fullscreen' || perm === 'clipboard-sanitized-write');
  }

  // ---------------- Werbeblocker ----------------
  isAd(host, page) {
    let h = String(host || '').toLowerCase(); if (!h) return false;
    if (page && (h === page || h.endsWith('.' + page))) return false; // die Seite selbst nie blocken
    for (;;) {
      if (this.ads.has(h)) return true;
      const i = h.indexOf('.'); if (i < 0 || h.indexOf('.', i + 1) < 0) return false;
      h = h.slice(i + 1);
    }
  }
  async loadList() {
    if (this.listed) return; this.listed = true;
    const f = path.join(this.dir, 'adhosts.txt');
    try {
      let fresh = false; try { fresh = Date.now() - fs.statSync(f).mtimeMs < 7 * 864e5; } catch (e) {}
      if (!fresh) { const r = await net.text('https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts', {}, 20000000); if (r.status === 200 && r.body.length > 100000) fs.writeFileSync(f, r.body); }
    } catch (e) { this.listed = fs.existsSync(f); }
    try { for (const l of fs.readFileSync(f, 'utf8').split('\n')) if (l.startsWith('0.0.0.0 ')) { const h = l.slice(8).trim().split(/\s/)[0].toLowerCase(); if (h && h !== '0.0.0.0') this.ads.add(h); } } catch (e) {}
  }

  // ---------------- Video-Erkennung ----------------
  look(w, u, ref, type, size) {
    if (!/^https?:/i.test(u) || NEVER.test(u)) return;
    const p = pathOf(u), h = (() => { try { return new URL(u).hostname; } catch (e) { return ''; } })();
    if (this.isAd(h, w.host)) return;
    const player = EMBED.test(u), hls = type === 'hls' || /\.m3u8$/i.test(p);
    if (!player && !hls && (SEGMENT.test(p) || !(MEDIA_EXT.test(p) || type))) return;
    if (type && type !== 'hls' && size > 0 && size < 60000) return; // winzige Schnipsel
    w.onMedia({ url: u, ref: ref || '', player, hls, audio: !hls && (/^audio\//.test(type) || /\.(mp3|m4a|aac|ogg|oga|opus|wav|flac)$/i.test(p)), size: size > 0 && !hls ? size : 0 });
  }
  /** Alle Rahmen einer Seite nach Videos durchsuchen (auch fremde iframes). */
  async find(wc) {
    const out = { title: '', videos: [], frames: [], cfg: [] };
    let l = []; try { l = wc.mainFrame.framesInSubtree.slice(0, 25); } catch (e) { return out; }
    await Promise.all(l.map(async f => {
      try {
        const r = await Promise.race([f.executeJavaScript(FIND_JS), sleep(3000)]); if (!r) return;
        if (f === wc.mainFrame) out.title = r.t;
        const ref = f.url; r.v.forEach(u => out.videos.push({ url: u, ref })); r.f.forEach(u => { if (/^https?:/.test(u)) out.frames.push(u); });
        // eingebetteter Vimeo-Player: seine Angaben zu den Videodateien mitnehmen
        if (/^https:\/\/player\.vimeo\.com\//.test(ref)) { const c = await Promise.race([f.executeJavaScript('window.playerConfig?JSON.stringify(window.playerConfig):""'), sleep(2000)]); if (c) out.cfg.push(c); }
      } catch (e) {}
    }));
    return out;
  }

  // ---------------- unsichtbare Seiten ----------------
  hidden(preload) {
    const w = new BrowserWindow({
      show: false, width: 1280, height: 1000, skipTaskbar: true, focusable: false,
      webPreferences: { session: this.ses, offscreen: true, sandbox: true, contextIsolation: true, nodeIntegration: false, backgroundThrottling: false, images: false, preload: preload || undefined }
    });
    const wc = w.webContents;
    wc.setFrameRate(8); wc.setAudioMuted(true);
    wc.setWindowOpenHandler(() => ({ action: 'deny' }));
    wc.on('will-navigate', e => { if (!/^https?:/i.test(e.url)) e.preventDefault(); });
    wc.on('will-prevent-unload', e => e.preventDefault());
    return w;
  }
  /** Anfrage aus einer echten Seite heraus (gleiche Herkunft, Cookies), falls eine Seite fremde Abrufe blockt. */
  async webFetch(o) {
    const origin = String(o.origin || 'https://www.instagram.com'), url = String(o.url || '');
    if (!/^https?:\/\/[^/]+$/.test(origin) || !url.startsWith(origin + '/')) throw new Error('Adresse passt nicht');
    if (!this.fetchWin || this.fetchWin.isDestroyed() || this.fetchOrigin !== origin) {
      if (this.fetchWin && !this.fetchWin.isDestroyed()) this.fetchWin.destroy();
      this.fetchWin = this.hidden(); this.fetchOrigin = origin;
      this.fetchReady = this.fetchWin.loadURL(origin + '/robots.txt').catch(e => { this.fetchOrigin = ''; throw new Error('Seite nicht erreichbar: ' + net.germanNetError(e)); });
    }
    await this.fetchReady;
    clearTimeout(this.fetchOff); this.fetchOff = setTimeout(() => this.fetchStop(), 10 * 60000);
    const js = '(function(){var h=' + JSON.stringify(o.headers || {}) + ";try{var m=document.cookie.match(/(?:^|; )csrftoken=([^;]+)/);if(m&&!h['X-CSRFToken'])h['X-CSRFToken']=m[1];}catch(e){}"
      + 'return fetch(' + JSON.stringify(url) + ',{method:' + JSON.stringify(o.method || 'GET') + ",headers:h,credentials:'include'" + (o.body != null ? ',body:' + JSON.stringify(String(o.body)) : '')
      + '}).then(function(r){return r.text().then(function(t){return {status:r.status,body:t};});}).catch(function(e){return {status:0,body:String(e)};});})()';
    const r = await Promise.race([this.fetchWin.webContents.executeJavaScript(js, true), sleep(45000)]);
    if (!r) throw new Error('Zeitüberschreitung');
    return r;
  }
  fetchStop() { this.fetchOrigin = ''; if (this.fetchWin && !this.fetchWin.isDestroyed()) this.fetchWin.destroy(); this.fetchWin = null; }

  /** Seite unsichtbar oeffnen und Daten mitlesen, die sie selbst laedt (z. B. Profile). */
  grabStart(o) {
    if (!/^https?:\/\//i.test(o.url || '')) throw new Error('Ungültige Adresse');
    this.grabMatch = String(o.match || '');
    if (!this.grabWin || this.grabWin.isDestroyed()) {
      const w = this.grabWin = this.hidden(path.join(__dirname, 'preload-grab.js')), wc = w.webContents;
      const scan = async () => {
        if (w.isDestroyed()) return;
        this.emit('grabUrl', { url: wc.getURL() });
        try {
          const l = await wc.executeJavaScript('(function(){var M=' + JSON.stringify(this.grabMatch) + ',o=[],s=document.scripts;for(var i=0;i<s.length;i++){var t=s[i].textContent;if(t&&t.indexOf(M)>=0)o.push(t);}return o;})()');
          for (const t of l) this.emit('grab', { text: t });
        } catch (e) {}
      };
      wc.on('did-finish-load', () => { scan(); setTimeout(scan, 2500); });
      wc.on('did-navigate-in-page', (e, u, main) => { if (main) this.emit('grabUrl', { url: u }); });
    }
    this.grabWin.loadURL(o.url).catch(() => {});
    return {};
  }
  grabData(sender, text) { if (this.grabWin && !this.grabWin.isDestroyed() && sender === this.grabWin.webContents) this.emit('grab', { text: String(text) }); }
  async grabScroll() {
    if (!this.grabWin || this.grabWin.isDestroyed()) return {};
    await this.grabWin.webContents.executeJavaScript('window.scrollBy(0,-300);setTimeout(function(){window.scrollTo(0,document.documentElement.scrollHeight);},200);0').catch(() => {});
    return {};
  }
  grabStop() { if (this.grabWin && !this.grabWin.isDestroyed()) this.grabWin.destroy(); this.grabWin = null; return {}; }

  /** Seite unsichtbar oeffnen und nach Videos durchsuchen (fuer Seiten, die sich erst mit JavaScript aufbauen). */
  async scanPage(o) {
    const url = String(o.url || ''); if (!/^https?:\/\//i.test(url)) throw new Error('Ungültige Adresse');
    this.loadList();
    const w = this.hidden(), wc = w.webContents, id = wc.id, seen = new Set(), list = [];
    this.watch.set(id, { adblock: true, host: hostOf(url), onMedia: m => { if (!m.player && !seen.has(m.url) && list.length < 40) { seen.add(m.url); list.push({ url: m.url, ref: m.ref }); } } });
    try {
      const wait = Math.max(1500, Math.min(15000, +o.wait || 5000));
      await Promise.race([w.loadURL(url).catch(() => {}), sleep(18000)]);
      if (w.isDestroyed()) return {};
      await sleep(wait);
      const f = await this.find(wc);
      const h = await Promise.race([wc.executeJavaScript(HTML_JS).catch(() => null), sleep(5000)]) || { u: url, h: '' };
      return { url: h.u, title: f.title, html: h.h, frames: f.frames, cfg: f.cfg, videos: f.videos.map(v => v.url), net: list.concat(f.videos.filter(v => !seen.has(v.url)).map(v => ({ url: v.url, ref: v.ref }))) };
    } finally { this.watch.delete(id); if (!w.isDestroyed()) w.destroy(); }
  }

  // ---------------- Anmeldungen ----------------
  async cookie(url, name) { try { const l = await this.ses.cookies.get({ url, name }); return l.length ? l[0].value : ''; } catch (e) { return ''; } }
  async loggedIn(site) { const s = SITES[site]; return !!(s && await this.cookie(s.url, s.cookie)); }
  async logins() { return { instagram: await this.loggedIn('instagram'), facebook: await this.loggedIn('facebook'), x: await this.loggedIn('x') }; }
  async logout(site) {
    const s = SITES[site]; if (!s) return { ok: false };
    for (const d of s.domains) {
      for (const c of await this.ses.cookies.get({ domain: d })) {
        const u = (c.secure ? 'https' : 'http') + '://' + String(c.domain).replace(/^\./, '') + c.path;
        await this.ses.cookies.remove(u, c.name).catch(() => {});
      }
    }
    await this.ses.cookies.flushStore().catch(() => {}); this.fetchStop();
    return { ok: !(await this.loggedIn(site)) };
  }
  login(site, parent, icon) {
    const s = SITES[site]; if (!s) throw new Error('Unbekannte Seite');
    if (this.loginWin && !this.loginWin.isDestroyed()) this.loginWin.close();
    return new Promise(ok => {
      const wp = { session: this.ses, sandbox: true, contextIsolation: true };
      const w = this.loginWin = new BrowserWindow({ parent: parent || undefined, width: 560, height: 820, title: 'Bei ' + s.name + ' anmelden', icon, autoHideMenuBar: true, webPreferences: wp });
      w.setMenu(null); w.on('page-title-updated', e => e.preventDefault());
      w.webContents.setWindowOpenHandler(d => /^https:/i.test(d.url) || d.url === 'about:blank' ? { action: 'allow', overrideBrowserWindowOptions: { parent: w, autoHideMenuBar: true, icon, webPreferences: wp } } : { action: 'deny' });
      let done = false;
      const t = setInterval(async () => {
        if (done || !(await this.loggedIn(site))) return;
        done = true; clearInterval(t); await sleep(1800); // Seite noch kurz fertig speichern lassen
        if (!w.isDestroyed()) w.close();
      }, 800);
      w.on('closed', async () => { clearInterval(t); this.fetchStop(); await this.ses.cookies.flushStore().catch(() => {}); ok({ ok: await this.loggedIn(site) }); });
      w.loadURL(s.login).catch(() => {});
    });
  }
}

/** Nur Internet-Adressen nach draussen geben, nie Dateien oder fremde Protokolle. */
function openExternal(u) { if (!/^(https?|tg|mailto):/i.test(String(u || ''))) throw new Error('Link lässt sich nicht öffnen'); return shell.openExternal(u); }

module.exports = { Web, hostOf, pathOf, openExternal, HIDE_ADS, SITES };
