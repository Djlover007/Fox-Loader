'use strict';
// Browser-Fenster von Fox Loader: Tabs, Adresszeile, Lesezeichen, Werbeblocker,
// Video-Erkennung und der Knopf "Laden", der die offene Seite an Fox Loader gibt.
const { BrowserWindow, WebContentsView, Menu, clipboard } = require('electron');
const path = require('path');
const { hostOf, HIDE_ADS } = require('./web');

const BAR = 88, INFO = 44, START = 'fox://start/';
const short = (s, n) => { s = String(s || '').replace(/\s+/g, ' ').trim(); return s.length > n ? s.slice(0, n - 1) + '…' : s; };
const amp = s => String(s).replace(/&/g, '&&'); // "&" ist in Windows-Menues ein Sonderzeichen
function fileOf(u) { try { return decodeURIComponent(new URL(u).pathname.split('/').filter(Boolean).pop() || '') || 'Datei'; } catch (e) { return 'Datei'; } }
function siteOf(h) { const p = String(h).split('.'); return p.length > 2 && /^(co|com|org|net|gov|ac)$/.test(p[p.length - 2]) ? p.slice(-3).join('.') : p.slice(-2).join('.'); }

class Browser {
  /** o: {web, icon, emit, grab(media, tab, kind), toMain(), sites} */
  constructor(o) { this.o = o; this.tabs = []; this.active = null; this.seq = 0; this.marks = []; this.adblock = true; this.win = null; this.info = null; this.full = false; }

  get alive() { return this.win && !this.win.isDestroyed(); }

  open(o) {
    if (Array.isArray(o.marks)) this.marks = o.marks.filter(m => m && m.u);
    this.setAdblock(o.adblock !== false);
    this.o.web.loadList();
    this.ensure();
    const u = String(o.url || ''), h = hostOf(u);
    if (u) {
      const t = this.tabs.find(x => h && hostOf(x.url) === h);
      if (t && !o.exact) this.pick(t.id); else if (this.active && this.active.url === START) this.active.wc.loadURL(u).catch(() => {}); else this.add(u);
    } else if (!this.tabs.length) this.add(START);
    if (this.win.isMinimized()) this.win.restore();
    this.win.show(); this.win.focus();
    return { action: 'open' };
  }
  ensure() {
    if (this.alive) return;
    const b = this.o.bounds || {};
    const w = this.win = new BrowserWindow({
      width: b.width || 1180, height: b.height || 820, x: b.x, y: b.y, minWidth: 560, minHeight: 420, title: 'Fox Loader Browser', icon: this.o.icon, backgroundColor: '#111114', autoHideMenuBar: true,
      webPreferences: { preload: path.join(__dirname, 'browser-preload.js'), sandbox: true, contextIsolation: true }
    });
    w.setMenu(null); w.on('page-title-updated', e => e.preventDefault());
    w.loadURL('fox://app/browser.html');
    w.webContents.on('will-navigate', e => e.preventDefault());
    w.webContents.on('before-input-event', (e, k) => { if (this.keys(k)) e.preventDefault(); });
    w.webContents.on('did-finish-load', () => this.push());
    w.on('resize', () => this.layout());
    w.on('enter-html-full-screen', () => { this.full = true; this.layout(); });
    w.on('leave-html-full-screen', () => { this.full = false; this.layout(); });
    w.on('close', () => { if (!w.isMaximized() && !w.isFullScreen()) this.o.bounds = w.getBounds(); if (this.o.saveBounds) this.o.saveBounds(this.o.bounds); });
    w.on('closed', () => { for (const t of this.tabs.slice()) this.drop(t); this.tabs = []; this.active = null; this.win = null; clearInterval(this.timer); });
    this.timer = setInterval(() => { if (this.active && this.alive && w.isVisible() && !w.isMinimized()) this.scan(this.active); }, 2500);
  }

  // ---------------- Tabs ----------------
  add(url, back) {
    const v = new WebContentsView({ webPreferences: { session: this.o.web.ses, sandbox: true, contextIsolation: true, nodeIntegration: false } });
    v.setBackgroundColor('#ffffff');
    const t = { id: ++this.seq, view: v, wc: v.webContents, url: url || START, title: url && url !== START ? hostOf(url) : 'Neuer Tab', icon: '', loading: false, media: new Map(), ads: 0, err: '' };
    this.tabs.push(t); this.wire(t);
    this.win.contentView.addChildView(v);
    if (!back || !this.active) this.pick(t.id); else { v.setVisible(false); this.push(); }
    t.wc.loadURL(t.url).catch(() => {});
    return t;
  }
  pick(id) {
    const t = this.tabs.find(x => x.id === id); if (!t) return;
    this.active = t; this.info = null;
    for (const x of this.tabs) x.view.setVisible(x === t);
    this.layout(); this.push(); if (this.alive) this.win.setTitle(short(t.title, 80) + ' – Fox Loader');
    if (t.url === START) this.send('focus'); else t.wc.focus();
  }
  close(id) {
    const i = this.tabs.findIndex(x => x.id === id); if (i < 0) return;
    const t = this.tabs[i]; this.tabs.splice(i, 1);
    if (this.active === t) { this.active = null; const n = this.tabs[Math.min(i, this.tabs.length - 1)]; if (n) this.pick(n.id); }
    this.drop(t);
    if (!this.tabs.length) this.win.close(); else this.push();
  }
  drop(t) {
    this.o.web.watch.delete(t.wcid);
    try { if (this.alive) this.win.contentView.removeChildView(t.view); } catch (e) {}
    try { if (t.wc && !t.wc.isDestroyed()) t.wc.close(); } catch (e) {}
  }
  layout() {
    if (!this.alive) return;
    const [w, h] = this.win.getContentSize(), top = this.full ? 0 : BAR + (this.info ? INFO : 0);
    if (this.active) this.active.view.setBounds({ x: 0, y: top, width: Math.max(1, w), height: Math.max(1, h - top) });
  }
  setAdblock(on) { this.adblock = on; for (const t of this.tabs) { const w = this.o.web.watch.get(t.wcid); if (w) w.adblock = on; } }

  wire(t) {
    const wc = t.wc, web = this.o.web; t.wcid = wc.id;
    const watch = { adblock: this.adblock, host: hostOf(t.url), onAd: () => { t.ads++; this.soon(); }, onMedia: m => this.found(t, m), onSize: (u, s) => { const m = t.media.get(u); if (m && !m.hls && !m.size) m.size = s; } };
    web.watch.set(t.wcid, watch);
    wc.on('did-start-navigation', e => {
      if (!e.isMainFrame || e.isSameDocument) return;
      watch.host = hostOf(e.url); t.media.clear(); t.ads = 0; t.err = ''; t.icon = '';
      if (t === this.active && this.info) { this.info = null; this.layout(); }
      this.soon();
    });
    const nav = u => { t.url = u; this.push(); };
    wc.on('did-navigate', (e, u) => { nav(u); });
    wc.on('did-navigate-in-page', (e, u, main) => { if (main) nav(u); });
    wc.on('page-title-updated', (e, title) => { t.title = title; if (t === this.active && this.alive) this.win.setTitle(short(title, 80) + ' – Fox Loader'); this.soon(); });
    wc.on('page-favicon-updated', (e, l) => { const u = l.find(x => /^(https:|data:)/.test(x)); t.icon = u || ''; this.soon(); });
    wc.on('did-start-loading', () => { t.loading = true; this.soon(); });
    wc.on('did-stop-loading', () => { t.loading = false; this.scan(t); this.soon(); });
    wc.on('dom-ready', () => { if (this.adblock && t.url !== START) wc.insertCSS(HIDE_ADS).catch(() => {}); });
    wc.on('did-fail-load', (e, code, desc, u, main) => {
      if (!main || code === -3) return;
      const m = code === -105 ? 'Diese Adresse gibt es nicht (oder kein Internet).' : code === -106 ? 'Kein Internet.' : code === -118 || code === -7 ? 'Die Seite antwortet nicht.' : code <= -200 && code > -300 ? 'Die Verbindung zu dieser Seite ist nicht sicher (Zertifikat).' : 'Die Seite lässt sich nicht öffnen (' + desc + ').';
      t.err = m; if (t === this.active) this.tell(m, 'Neu laden', () => wc.loadURL(u).catch(() => {}), 0);
    });
    wc.on('render-process-gone', () => { if (t === this.active) this.tell('Die Seite ist abgestürzt.', 'Neu laden', () => wc.reload(), 0); });
    const guard = e => {
      if (/^magnet:/i.test(e.url)) { e.preventDefault(); this.magnet(e.url); return; }
      if (!/^(https?|about|blob|data):/i.test(e.url) && e.url !== START) e.preventDefault(); // keine fremden Programme starten
    };
    wc.on('will-navigate', guard); wc.on('will-frame-navigate', guard); wc.on('will-redirect', guard);
    wc.setWindowOpenHandler(d => {
      const u = d.url || '';
      if (/^magnet:/i.test(u)) { this.magnet(u); return { action: 'deny' }; }
      if (!/^https?:/i.test(u)) return { action: 'deny' };
      const same = siteOf(hostOf(u)) === siteOf(hostOf(t.url)), ad = web.isAd(new URL(u).hostname, watch.host);
      if (!this.adblock || same || d.disposition === 'background-tab') { if (!(this.adblock && ad)) this.add(u, d.disposition === 'background-tab'); }
      else if (ad) { t.ads++; this.soon(); }
      else this.tell('Pop-up blockiert: ' + short(hostOf(u), 50), 'Öffnen', () => this.add(u), 8000);
      return { action: 'deny' };
    });
    wc.on('context-menu', (e, p) => this.context(t, p));
    wc.on('before-input-event', (e, k) => { if (this.keys(k)) e.preventDefault(); });
    wc.on('zoom-changed', (e, dir) => this.zoom(dir === 'in' ? 1 : -1));
    wc.on('enter-html-full-screen', () => { this.full = true; this.layout(); });
    wc.on('leave-html-full-screen', () => { this.full = false; this.layout(); });
    wc.on('will-prevent-unload', e => e.preventDefault());
  }
  magnet(u) { if (Date.now() - (this.lastMag || 0) < 1500 && this.lastMagU === u) return; this.lastMag = Date.now(); this.lastMagU = u; this.o.emit('magnet', { text: u }); this.tell('🧲 Torrent erkannt – er steht jetzt unter Downloads.', 'Anzeigen', () => this.o.toMain(), 7000); }

  // ---------------- gefundene Medien ----------------
  found(t, m) {
    const old = t.media.get(m.url);
    if (old) { if (m.size && !old.size) old.size = m.size; if (m.ref && !old.ref) old.ref = m.ref; return; }
    if (t.media.size >= 60) return;
    t.media.set(m.url, m); this.soon();
  }
  async scan(t) {
    if (t.busy || t.url === START || t.wc.isDestroyed()) return; t.busy = true;
    try {
      const r = await this.o.web.find(t.wc), w = this.o.web.watch.get(t.wcid);
      if (w) { for (const v of r.videos) this.o.web.look(w, v.url, v.ref, 'video/mp4', 0); for (const f of r.frames) this.o.web.look(w, f, t.url, ''); }
    } catch (e) {} finally { t.busy = false; }
  }
  mediaMenu(x, y) {
    const t = this.active; if (!t || !t.media.size) return;
    const mb = n => n > 1073741824 ? (n / 1073741824).toFixed(2).replace('.', ',') + ' GB' : n > 1048576 ? (n / 1048576).toFixed(1).replace('.', ',') + ' MB' : Math.max(1, Math.round(n / 1024)) + ' KB';
    const items = Array.from(t.media.values()).sort((a, b) => (b.player - a.player) || (b.hls - a.hls) || (b.size - a.size));
    const tpl = [{ label: 'Gefundene Videos und Töne – anklicken zum Laden', enabled: false }, { type: 'separator' }];
    for (const m of items.slice(0, 40)) {
      tpl.push({
        label: amp((m.player ? '▶ Eingebetteter Video-Player' : m.hls ? '📺 Stream (beste Qualität)' : (m.audio ? '🎵 ' : '🎬 ') + short(fileOf(m.url), 60)) + (m.size ? ' · ' + mb(m.size) : '') + '  ·  ' + short(hostOf(m.url), 40)),
        click: () => {
          if (m.player) { this.o.emit('browse', { url: m.url, ref: t.url }); this.o.toMain(); return; }
          this.o.grab(m, t, m.audio ? 'audio' : 'auto'); this.tell('⬇ Wird geladen – siehe Downloads.', 'Anzeigen', () => this.o.toMain('list'), 5000);
        }
      });
    }
    Menu.buildFromTemplate(tpl).popup({ window: this.win, x: Math.round(x), y: Math.round(y) });
  }

  // ---------------- Rechtsklick ----------------
  context(t, p) {
    const tpl = [], l = /^(https?|magnet):/i.test(p.linkURL) ? p.linkURL : '', s = /^https?:/i.test(p.srcURL) ? p.srcURL : '';
    const add = (label, click) => tpl.push({ label, click }), sep = () => { if (tpl.length && tpl[tpl.length - 1].type !== 'separator') tpl.push({ type: 'separator' }); };
    const fox = (u, ref) => { this.o.emit('browse', { url: u, ref: ref || '' }); this.o.toMain(); };
    const load = (u, kind) => { this.o.grab({ url: u, ref: p.frameURL || t.url, hls: /\.m3u8(\?|$)/i.test(u) }, t, kind, true); this.tell('⬇ Wird geladen – siehe Downloads.', 'Anzeigen', () => this.o.toMain('list'), 5000); };
    if (/^magnet:/i.test(l)) { add('Torrent laden', () => this.magnet(l)); add('Magnet-Link kopieren', () => clipboard.writeText(l)); }
    else if (l) {
      add('In Fox Loader öffnen (Video suchen)', () => fox(l, t.url)); add('Als Datei laden', () => load(l, 'auto')); add('In neuem Tab öffnen', () => this.add(l, true)); add('Link kopieren', () => clipboard.writeText(l));
    }
    if (p.mediaType === 'image' && (s || /^data:image/.test(p.srcURL))) { sep(); if (s) { add('Bild speichern', () => load(s, 'image')); add('Bildadresse kopieren', () => clipboard.writeText(s)); } add('Bild kopieren', () => t.wc.copyImageAt(p.x, p.y)); }
    if ((p.mediaType === 'video' || p.mediaType === 'audio') && s) { sep(); add(p.mediaType === 'video' ? 'Video laden' : 'Ton laden', () => load(s, p.mediaType)); add('Adresse kopieren', () => clipboard.writeText(s)); }
    if (p.isEditable) { sep(); tpl.push({ label: 'Ausschneiden', role: 'cut' }, { label: 'Kopieren', role: 'copy' }, { label: 'Einfügen', role: 'paste' }, { label: 'Alles auswählen', role: 'selectAll' }); }
    else if (p.selectionText) { sep(); tpl.push({ label: 'Kopieren', role: 'copy' }); }
    sep(); add('Zurück', () => this.back()); add('Neu laden', () => t.wc.reload()); add('↓ Diese Seite in Fox Loader laden', () => this.load());
    Menu.buildFromTemplate(tpl).popup({ window: this.win });
  }

  // ---------------- Leiste oben ----------------
  back() { const t = this.active; if (t && t.wc.navigationHistory.canGoBack()) t.wc.navigationHistory.goBack(); }
  fwd() { const t = this.active; if (t && t.wc.navigationHistory.canGoForward()) t.wc.navigationHistory.goForward(); }
  zoom(d) { const t = this.active; if (!t) return; const z = Math.max(-4, Math.min(5, d === 0 ? 0 : t.wc.getZoomLevel() + d * 0.5)); t.wc.setZoomLevel(z); }
  load() { const t = this.active; if (!t || t.url === START) return; this.o.emit('browse', { url: t.url, ref: '' }); this.o.toMain(); }
  go(text) {
    const s = String(text || '').trim(), t = this.active; if (!s || !t) return;
    if (/^magnet:/i.test(s)) return this.magnet(s);
    let u = s;
    if (!/^https?:\/\//i.test(s)) u = !/\s/.test(s) && /^[^\s/]+\.[a-z]{2,}([/:?#]|$)/i.test(s) ? 'https://' + s : /^[a-z][a-z0-9+.-]*:/i.test(s) && !/^localhost/i.test(s) ? '' : 'https://www.google.com/search?q=' + encodeURIComponent(s);
    if (!u) return this.tell('Diese Adresse kann der Browser nicht öffnen.', '', null, 4000);
    t.wc.loadURL(u).catch(() => {}); t.wc.focus();
  }
  mark() {
    const t = this.active; if (!t || t.url === START) return;
    const i = this.marks.findIndex(m => m.u === t.url);
    if (i >= 0) { this.marks.splice(i, 1); this.tell('Lesezeichen entfernt.', '', null, 2500); } else { this.marks.unshift({ t: short(t.title || hostOf(t.url), 80), u: t.url }); this.tell('Lesezeichen gespeichert.', '', null, 2500); }
    this.o.emit('marks', { list: this.marks }); this.push();
  }
  menu(x, y) {
    const t = this.active, tpl = this.marks.slice(0, 40).map(m => ({ label: '★ ' + amp(short(m.t, 60)), click: () => (this.active ? this.active.wc.loadURL(m.u).catch(() => {}) : this.add(m.u)) }));
    if (!tpl.length) tpl.push({ label: 'Noch keine Lesezeichen (Stern antippen)', enabled: false });
    tpl.push({ type: 'separator' }, { label: 'Seiten', submenu: this.o.sites.map(s => ({ label: s[0], click: () => this.open({ url: s[1], adblock: this.adblock }) })) }, { type: 'separator' },
      { label: 'Werbeblocker', type: 'checkbox', checked: this.adblock, click: m => { this.setAdblock(m.checked); this.o.emit('adblock', { on: m.checked }); if (t) t.wc.reload(); this.push(); } },
      { label: 'Größer', accelerator: 'Ctrl+Plus', registerAccelerator: false, click: () => this.zoom(1) }, { label: 'Kleiner', accelerator: 'Ctrl+-', registerAccelerator: false, click: () => this.zoom(-1) }, { label: 'Normale Größe', accelerator: 'Ctrl+0', registerAccelerator: false, click: () => this.zoom(0) });
    Menu.buildFromTemplate(tpl).popup({ window: this.win, x: Math.round(x), y: Math.round(y) });
  }
  tell(text, action, fn, ms) {
    clearTimeout(this.infoT); this.info = { text, action: action || '', fn }; this.layout(); this.push();
    if (ms) this.infoT = setTimeout(() => { this.info = null; this.layout(); this.push(); }, ms);
  }
  keys(k) {
    if (k.type !== 'keyDown') return false; const c = k.control || k.meta, key = String(k.key).toLowerCase();
    if (c && key === 't') this.add(START); else if (c && key === 'w') { if (this.active) this.close(this.active.id); }
    else if (c && key === 'l' || key === 'f6') { this.win.webContents.focus(); this.send('focus'); }
    else if (key === 'f5' || (c && key === 'r')) { if (this.active) this.active.wc.reload(); }
    else if (k.alt && key === 'arrowleft') this.back(); else if (k.alt && key === 'arrowright') this.fwd();
    else if (c && key === 'tab') { const i = this.tabs.indexOf(this.active), n = this.tabs.length; if (n > 1) this.pick(this.tabs[(i + (k.shift ? n - 1 : 1)) % n].id); }
    else if (c && key === 'd') this.mark(); else if (c && key === 's') this.load();
    else if (c && (key === '+' || key === '=')) this.zoom(1); else if (c && key === '-') this.zoom(-1); else if (c && key === '0') this.zoom(0);
    else if (key === 'f11') this.win.setFullScreen(!this.win.isFullScreen()); else return false;
    return true;
  }
  cmd(c, a, b) {
    const t = this.active;
    switch (c) {
      case 'new': this.add(START); break;
      case 'close': this.close(+a); break;
      case 'pick': this.pick(+a); break;
      case 'back': this.back(); break;
      case 'fwd': this.fwd(); break;
      case 'reload': if (t) { if (t.loading) t.wc.stop(); else if (t.err) t.wc.loadURL(t.url).catch(() => {}); else t.wc.reload(); } break;
      case 'go': this.go(a); break;
      case 'load': this.load(); break;
      case 'media': this.mediaMenu(+a, +b); break;
      case 'mark': this.mark(); break;
      case 'menu': this.menu(+a, +b); break;
      case 'info': { const i = this.info; this.info = null; this.layout(); this.push(); if (i && i.fn) i.fn(); break; }
      case 'infox': this.info = null; this.layout(); this.push(); break;
      case 'page': if (t) t.wc.focus(); break;
    }
  }
  soon() { if (this.soonT) return; this.soonT = setTimeout(() => { this.soonT = null; this.push(); }, 120); }
  send(ch, d) { if (this.alive && !this.win.webContents.isDestroyed()) this.win.webContents.send('fox-bar', ch, d); }
  push() {
    if (!this.alive) return; const t = this.active;
    this.send('state', {
      tabs: this.tabs.map(x => ({ id: x.id, title: short(x.title || hostOf(x.url) || 'Tab', 60), icon: x.icon, on: x === t, loading: x.loading })),
      url: t && t.url !== START ? t.url : '', loading: !!(t && t.loading), back: !!(t && !t.wc.isDestroyed() && t.wc.navigationHistory.canGoBack()), fwd: !!(t && !t.wc.isDestroyed() && t.wc.navigationHistory.canGoForward()),
      media: t ? t.media.size : 0, ads: t ? t.ads : 0, adblock: this.adblock, marked: !!(t && this.marks.some(m => m.u === t.url)), info: this.info ? { text: this.info.text, action: this.info.action } : null
    });
  }
  /** Startseite fuer neue Tabs. */
  startPage() {
    const esc = s => String(s).replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
    const tile = (n, u) => '<a href="' + esc(u) + '"><i>' + esc(n.charAt(0).toUpperCase()) + '</i><span>' + esc(n) + '</span></a>';
    return '<!doctype html><html lang="de"><meta charset="utf-8"><title>Neuer Tab</title><style>:root{color-scheme:light dark;--bg:#f7f5f2;--s:#fff;--f:#17130f;--m:#6f685f;--l:#e6e0d9}@media(prefers-color-scheme:dark){:root{--bg:#0c0c0f;--s:#18181d;--f:#f4f4f6;--m:#a4a4ae;--l:#2b2b32}}'
      + 'body{margin:0;background:var(--bg);color:var(--f);font:400 16px/1.45 Figtree,"Segoe UI",system-ui,sans-serif;display:flex;justify-content:center;padding:48px 24px}main{width:100%;max-width:860px}h1{font-size:24px;margin:0 0 18px}h2{font-size:13px;color:var(--m);margin:30px 0 10px}'
      + 'div{display:grid;grid-template-columns:repeat(auto-fill,minmax(150px,1fr));gap:12px}a{display:flex;align-items:center;gap:12px;background:var(--s);border:1px solid var(--l);border-radius:16px;padding:12px 14px;color:inherit;text-decoration:none;font-weight:600;min-width:0}a:hover,a:focus-visible{border-color:#ff7a1a;outline:0}i{flex:none;width:34px;height:34px;border-radius:10px;background:#ff7a1a;color:#1b0c02;display:grid;place-items:center;font-style:normal;font-weight:800}span{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}</style>'
      + '<main><h1>Wohin?</h1><div>' + this.o.sites.map(s => tile(s[0], s[1])).join('') + '</div>' + (this.marks.length ? '<h2>Lesezeichen</h2><div>' + this.marks.slice(0, 40).map(m => tile(m.t, m.u)).join('') + '</div>' : '') + '</main></html>';
  }
}
module.exports = { Browser, START };
