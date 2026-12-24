'use strict';
// Fox Loader fuer Windows – dieselbe Oberflaeche wie auf dem Handy (index.html), hier laeuft der Unterbau.
// Design by Mr.Fox
const { app, BrowserWindow, WebContentsView, Menu, Tray, Notification, ipcMain, session, protocol, net: enet, clipboard, shell, dialog, powerSaveBlocker } = require('electron');
const crypto = require('crypto');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { spawn, execFile } = require('child_process');

const SMOKE = process.env.FOX_SMOKE || '';
app.setName('Fox Loader');
if (process.platform === 'win32') app.setAppUserModelId('de.foxloader.app');
if (SMOKE) app.setPath('userData', fs.mkdtempSync(path.join(os.tmpdir(), 'foxsmoke-')));

const net = require('./net');
const { Engine, clean, magnetHash, PART_EXT, kindOf } = require('./engine');
const { Torrents } = require('./torrent');
const { Web, hostOf, openExternal } = require('./web');
const { Browser, START } = require('./browser');

const DATA = app.getPath('userData');
const BUILD = parseInt(String(app.getVersion()).split('.')[1], 10) || 0;
const ICON = path.join(__dirname, 'icon.png'), ICO = path.join(__dirname, process.platform === 'win32' ? 'icon.ico' : 'icon.png');
const FFMPEG = app.isPackaged ? path.join(process.resourcesPath, 'bin', 'ffmpeg.exe') : process.env.FOX_FFMPEG || path.join(__dirname, 'bin', process.platform === 'win32' ? 'ffmpeg.exe' : 'ffmpeg');
const SITES = [['X', 'https://x.com/'], ['TikTok', 'https://www.tiktok.com/'], ['Instagram', 'https://www.instagram.com/'], ['Facebook', 'https://www.facebook.com/'], ['Reddit', 'https://www.reddit.com/'], ['YouTube', 'https://www.youtube.com/'], ['Telegram', 'https://t.me/s/telegram'], ['Pinterest', 'https://www.pinterest.com/'], ['Vimeo', 'https://vimeo.com/watch'], ['Twitch', 'https://www.twitch.tv/'], ['XNXX', 'https://www.xnxx.com/'], ['XVideos', 'https://www.xvideos.com/']];
const NAME = { video: 'Videos', audio: 'Musik', image: 'Bilder', file: 'Dateien' };

let win = null, tray = null, engine = null, torrents = null, web = null, browser = null, quitting = false, ready = false, player = null, blocker = -1;
let shared = ''; const queue = [], logs = [];
function log(...a) { logs.push(new Date().toISOString().slice(11, 19) + ' ' + a.map(x => (x && x.stack) || String(x)).join(' ').slice(0, 600)); if (logs.length > 200) logs.shift(); }
process.on('uncaughtException', e => log('Fehler', e));
process.on('unhandledRejection', e => log('Fehler', e));

// ---------------- Einstellungen des Fensters ----------------
const cfgFile = path.join(DATA, 'fenster.json');
let cfg = {}; try { cfg = JSON.parse(fs.readFileSync(cfgFile, 'utf8')) || {}; } catch (e) { cfg = {}; }
let cfgT = null;
function saveCfg(now) { clearTimeout(cfgT); const f = () => { try { fs.writeFileSync(cfgFile, JSON.stringify(cfg)); } catch (e) {} }; if (now) f(); else cfgT = setTimeout(f, 400); }

// ---------------- Ordner ----------------
function sysDir(k) {
  const n = { video: ['videos', 'Videos'], audio: ['music', 'Music'], image: ['pictures', 'Pictures'], file: ['downloads', 'Downloads'] }[k];
  try { return app.getPath(n[0]); } catch (e) { return path.join(app.getPath('home'), n[1]); }
}
function dirFor(kind, sub) {
  const k = NAME[kind] ? kind : 'file';
  const base = SMOKE ? path.join(DATA, 'out', NAME[k]) : cfg.folder ? path.join(cfg.folder, NAME[k]) : path.join(sysDir(k), 'Fox Loader');
  return sub ? path.join(base, sub) : base;
}
/** Zwischenspeicher auf demselben Laufwerk wie das Ziel, dann ist das Verschieben am Ende sofort fertig. */
function tmpFor(j) {
  const target = dirFor(j.kind === 'auto' ? 'file' : j.kind, ''), local = path.join(process.env.LOCALAPPDATA || DATA, 'Fox Loader', 'temp');
  if (path.parse(target).root.toLowerCase() === path.parse(local).root.toLowerCase()) return SMOKE ? path.join(DATA, 'temp') : local;
  const d = path.join(cfg.folder || target, '.foxtemp');
  if (!fs.existsSync(d)) { try { fs.mkdirSync(d, { recursive: true }); if (process.platform === 'win32') execFile('attrib', ['+h', d], { windowsHide: true }, () => {}); } catch (e) {} }
  return d;
}

// ---------------- Meldungen an die Oberflaeche ----------------
function emit(name, data) {
  if (!win || win.isDestroyed()) return;
  if (!ready) { if (queue.length < 200) queue.push([name, data]); return; }
  win.webContents.send('fox-ev', name, data);
}
function show(tab) {
  if (!win || win.isDestroyed()) return;
  if (win.isMinimized()) win.restore(); win.show(); win.focus(); dropTray();
  if (tab) emit('goto', { tab });
}

// ---------------- Dateien aus der Oberflaeche (Telegram usw.) ----------------
const files = new Map();
const RISKY = /\.(exe|msi|msix|msixbundle|appx|bat|cmd|com|scr|pif|ps1|psm1|vbs|vbe|js|jse|ws|wsf|wsh|hta|lnk|url|reg|jar|cpl|dll|inf|msc|scf|xll|chm|iso|img|vhd|vhdx|gadget|application|appref-ms|library-ms|settingcontent-ms)$/i;

const api = {
  // ---- Download-Manager ----
  async dmAdd(a) {
    if (a.type === 'torrent') { const d = engine.findTorrent(magnetHash(a.url || '')); if (d) return { id: d, dup: true }; if (a.file && !/\.torrent$/i.test(a.file)) throw new Error('Das ist keine Torrent-Datei.'); }
    else if (!/^https?:\/\//i.test(a.url || '')) throw new Error('Ungültige Adresse');
    return { id: await engine.add(a) };
  },
  dmList: () => ({ jobs: engine.list() }),
  dmFiles: a => engine.files(a.id),
  dmSetFiles: a => { engine.setFiles(a.id, (a.sel || []).map(Number)); },
  dmPause: a => engine.pause(a.id),
  dmResume: a => engine.resume(a.id, !!a.now),
  dmCancel: a => engine.cancel(a.id),
  dmRemove: a => engine.remove(a.id, !!a.deleteFile),
  dmPauseAll: () => engine.pauseAll(),
  dmResumeAll: () => engine.resumeAll(),
  dmConfig: a => engine.config(a),
  dmUpdate: a => ({ ok: engine.update(a.id, a) }),
  cancel: a => engine.cancelByTag(a.id),
  probe: a => net.probe(String(a.url || ''), { headers: a.headers, cookies: a.cookies !== false }),

  // ---- Internet ----
  async get(a) {
    let r; try { r = await net.open(String(a.url || ''), { method: a.method || 'GET', body: a.body, headers: a.headers, cookies: !!a.cookies }); } catch (e) { throw new Error('Keine Verbindung: ' + e.message); }
    let b; try { if (a.method === 'HEAD') { b = Buffer.alloc(0); r.abort(); } else b = await net.readAll(r, 12000000); } catch (e) { throw new Error('Keine Verbindung: ' + net.germanNetError(e)); }
    const type = String(r.headers['content-type'] || ''), cs = (/charset=["']?([\w-]+)/i.exec(type) || /<meta[^>]+charset=["']?([\w-]+)/i.exec(b.subarray(0, 2048).toString('latin1')) || [])[1] || 'utf-8';
    let body; try { body = new TextDecoder(cs).decode(b); } catch (e) { body = b.toString('utf8'); }
    return { status: r.status, url: r.url, body, type, length: net.contentLength(r.headers), cookies: (r.headers['set-cookie'] || []).map(c => String(c).split(';')[0]).join('; ') };
  },
  async image(a) {
    const r = await net.open(String(a.url || ''), { headers: a.headers, cookies: !!a.cookies }), t = String(r.headers['content-type'] || 'image/jpeg').split(';')[0];
    if (r.status !== 200) { r.abort(); throw new Error('Bild: ' + r.status); }
    const b = await net.readAll(r, 4000001); if (b.length > 4000000) throw new Error('Bild zu groß');
    return { data: 'data:' + (/^image\//.test(t) ? t : 'image/jpeg') + ';base64,' + b.toString('base64') };
  },
  webFetch: a => web.webFetch(a), grabStart: a => web.grabStart(a), grabScroll: () => web.grabScroll(), grabStop: () => web.grabStop(), scanPage: a => web.scanPage(a),
  cookie: async a => ({ value: await web.cookie(String(a.url || 'https://x.com'), String(a.name || '')) }),
  logins: () => web.logins(), logout: a => web.logout(a.site), login: a => web.login(a.site, win, ICO),
  browse: a => browser.open(a),
  openUrl: a => { openExternal(a.url); },

  // ---- Dateien ----
  async fileOpen(a) {
    const dir = dirFor(a.kind || 'file', a.sub ? clean(a.sub) : ''); fs.mkdirSync(dir, { recursive: true });
    const ext = String(a.ext || '').toLowerCase().replace(/[^a-z0-9]/g, ''), f = engine.unique(dir, clean(a.name) || 'Datei', ext ? '.' + ext : '');
    files.set(a.id, { f, ext, size: 0, fh: await fs.promises.open(f + PART_EXT, 'w') });
  },
  async fileWrite(a) { const x = files.get(a.id); if (!x) throw new Error('Datei ist nicht offen'); const b = Buffer.from(String(a.data || ''), 'base64'); await x.fh.write(b); x.size += b.length; },
  async fileClose(a) { const x = files.get(a.id); if (!x) throw new Error('Datei ist nicht offen'); files.delete(a.id); await x.fh.close(); await fs.promises.rename(x.f + PART_EXT, x.f); finished(path.basename(x.f), x.f); return { uri: x.f, file: path.basename(x.f), mime: net.mimeOf(x.ext), size: x.size }; },
  async fileAbort(a) { const x = files.get(a.id); if (!x) return; files.delete(a.id); await x.fh.close().catch(() => {}); await fs.promises.unlink(x.f + PART_EXT).catch(() => {}); },
  exists: a => ({ ok: !!a.uri && fs.existsSync(a.uri) }),
  async remove(a) { if (!a.uri || !fs.existsSync(a.uri)) throw new Error('Datei nicht gefunden'); await shell.trashItem(path.resolve(a.uri)); },
  async play(a) {
    const f = String(a.uri || ''); if (!f || !fs.existsSync(f)) throw new Error('Datei nicht gefunden');
    if (RISKY.test(f)) { shell.showItemInFolder(path.resolve(f)); return { folder: true }; } // Programme nie von selbst starten
    const er = await shell.openPath(path.resolve(f)); if (er) throw new Error(er);
  },
  share: a => { if (!a.uri || !fs.existsSync(a.uri)) throw new Error('Datei nicht gefunden'); shell.showItemInFolder(path.resolve(a.uri)); },
  clip: () => ({ text: clipboard.readText().slice(0, 8000) }),
  copy: a => clipboard.writeText(String(a.text || '')),
  dirs: () => ({ video: dirFor('video'), audio: dirFor('audio'), image: dirFor('image'), file: dirFor('file'), folder: cfg.folder || '' }),
  async pickDir(a) {
    if (a.reset) { delete cfg.folder; saveCfg(true); return { folder: '' }; }
    const r = await dialog.showOpenDialog(win, { title: 'Ordner für Downloads wählen', properties: ['openDirectory', 'createDirectory'], defaultPath: cfg.folder || sysDir('video') });
    if (r.canceled || !r.filePaths[0]) return { canceled: true };
    const d = r.filePaths[0], t = path.join(d, '.fox-test'); try { fs.writeFileSync(t, 'x'); fs.unlinkSync(t); } catch (e) { throw new Error('In diesen Ordner darf Fox Loader nicht schreiben.'); }
    cfg.folder = d; saveCfg(true); return { folder: d };
  },
  async openDir(a) { const d = dirFor(a.kind || 'video'); fs.mkdirSync(d, { recursive: true }); const er = await shell.openPath(d); if (er) throw new Error(er); },

  // ---- Favoriten beobachten: die Oberflaeche prueft selbst, hier nur die Meldung ----
  watch: () => {},
  notify(a) {
    if (SMOKE) { api.notes = (api.notes || []).concat(a); return; }
    if (!Notification.isSupported()) return;
    const n = new Notification({ title: String(a.title || 'Fox Loader'), body: String(a.text || ''), icon: ICON });
    n.on('click', () => { show(); if (a.open) emit('shared', { text: String(a.open) }); }); n.show();
  },

  // ---- Windows-Extras ----
  winSet(a) {
    if (a.tray != null) { cfg.tray = !!a.tray; saveCfg(); }
    if (a.login != null) app.setLoginItemSettings({ openAtLogin: !!a.login, args: ['--hidden'] });
    if (a.magnet != null) { if (a.magnet) app.setAsDefaultProtocolClient('magnet'); else app.removeAsDefaultProtocolClient('magnet'); }
    return { tray: !!cfg.tray, login: app.getLoginItemSettings({ args: ['--hidden'] }).openAtLogin, magnet: app.isDefaultProtocolClient('magnet') };
  },
  sysInfo: () => ({ text: 'Windows ' + os.release() + ' · Electron ' + process.versions.electron + ' · Fox Loader ' + app.getVersion() + (fs.existsSync(FFMPEG) ? '' : ' · ffmpeg fehlt'), log: logs.slice(-60).join('\n') }),
  getShared() { ready = true; const t = shared; shared = ''; setTimeout(() => queue.splice(0).forEach(x => emit(x[0], x[1])), 0); return { text: t }; },
  preview: a => openPlayer(a),

  // ---- Update ----
  'upd-info': () => ({ versionCode: String(BUILD), versionName: app.getVersion() }),
  async 'upd-download'(a) {
    if (!/^https:\/\/github\.com\/Djlover007\/[\w.-]+\/releases\/download\//i.test(a.url || '')) throw new Error('Unbekannte Update-Adresse');
    const f = path.join(app.getPath('temp'), 'FoxLoader-Setup.exe'), r = await net.open(a.url, { identity: true, idle: 60000 });
    if (r.status !== 200) { r.abort(); throw new Error('Server antwortet mit ' + r.status); }
    const total = net.contentLength(r.headers), h = crypto.createHash('sha256'), fh = await fs.promises.open(f, 'w'); let got = 0, last = -1;
    try { for await (const c of r.stream) { await fh.write(c); h.update(c); got += c.length; const p = total > 0 ? Math.floor(got * 100 / total) : 0; if (p !== last) { last = p; emit('upd-progress', { percent: p }); } } } finally { await fh.close(); }
    if (total > 0 && got !== total) throw new Error('Download unvollständig');
    const want = (/^sha256:([0-9a-f]{64})$/i.exec(a.digest || '') || [])[1];
    if (want && want.toLowerCase() !== h.digest('hex')) { fs.unlinkSync(f); throw new Error('Die Datei ist beschädigt angekommen. Versuch es nochmal.'); }
    api.setup = f;
  },
  'upd-install'() {
    if (process.platform !== 'win32' || !api.setup) throw new Error('Kein Update geladen');
    spawn(api.setup, ['/S', '--force-run'], { detached: true, stdio: 'ignore' }).unref();
    quitting = true; setTimeout(() => app.quit(), 500);
  }
};

// ---------------- Browser -> Download-Manager ----------------
function grab(m, tab, kind, plain) {
  const title = String((tab && tab.title) || '').replace(/\s+/g, ' ').trim(), page = (tab && tab.url) || '';
  let fn = ''; try { fn = decodeURIComponent(new URL(m.url).pathname.split('/').filter(Boolean).pop() || ''); } catch (e) {}
  const dot = fn.lastIndexOf('.'), ext = dot > 0 && fn.length - dot <= 6 ? fn.slice(dot + 1).toLowerCase() : '', base = dot > 0 ? fn.slice(0, dot) : fn;
  const h = { 'User-Agent': web.ses.getUserAgent() }, ref = m.ref || page;
  if (/^https?:/.test(ref)) { h.Referer = ref; if (m.ref && !plain) try { h.Origin = new URL(ref).origin; } catch (e) {} }
  engine.add({ url: m.url, type: m.hls ? 'hls' : 'file', name: !plain && title ? title : base, ext: m.hls ? 'mp4' : ext, kind: m.hls ? 'video' : kind || 'auto', headers: h, cookies: true, meta: JSON.stringify({ src: 'browser', page, title }) }).catch(e => log('grab', e));
}
/** Dateien, die eine Seite zum Herunterladen anbietet (ZIP, PDF, APK …). */
const posts = new Map();
function onDownload(e, item, wc) {
  const u = item.getURL(), tab = browser.tabs.find(t => t.wc === wc), fn = item.getFilename() || 'download', dot = fn.lastIndexOf('.'), base = dot > 0 ? fn.slice(0, dot) : fn, ext = dot > 0 ? fn.slice(dot + 1).toLowerCase() : '';
  const own = !/^https?:/i.test(u) || item.getURLChain().some(x => posts.has(x)), mime = item.getMimeType(), kind = kindOf(mime || net.mimeOf(ext));
  if (tab && tab.url === START && browser.tabs.length > 1) browser.close(tab.id);
  if (!own) {
    e.preventDefault();
    if (/bittorrent/.test(mime) || ext === 'torrent') engine.add({ type: 'torrent', url: u, cookies: true, headers: tab ? { Referer: tab.url } : {}, name: base, meta: JSON.stringify({ src: 'torrent', p: 'torrent' }) }).catch(x => log('torrent', x));
    else engine.add({ url: u, name: base, ext, mime: /octet-stream/.test(mime) ? '' : mime, kind: 'auto', cookies: true, headers: Object.assign({ 'User-Agent': web.ses.getUserAgent() }, tab && /^https?:/.test(tab.url) ? { Referer: tab.url } : {}), meta: JSON.stringify({ src: 'browser', page: tab ? tab.url : '', title: tab ? tab.title : '' }) }).catch(x => log('download', x));
  } else {
    // von der Seite selbst erzeugt (blob:) oder nur mit Formulardaten zu bekommen: Chromium speichert direkt
    const dir = dirFor(kind); fs.mkdirSync(dir, { recursive: true });
    const f = engine.unique(dir, clean(base) || 'download', ext ? '.' + ext : ''); item.setSavePath(f);
    item.once('done', (x, st) => {
      if (st !== 'completed') { emit('note', { text: 'Download abgebrochen: ' + fn }); return; }
      const o = { id: 'b' + Date.now(), type: 'file', state: 'done', name: path.basename(f, path.extname(f)), ext, kind, mime: mime || net.mimeOf(ext), uri: f, path: f, done: item.getReceivedBytes(), total: item.getReceivedBytes(), created: Date.now(), segs: 0, segsDone: 0, partsN: 1, meta: JSON.stringify({ src: 'browser', page: tab ? tab.url : '' }) };
      emit('dm', o); finished(path.basename(f), f);
    });
  }
  if (browser.alive) browser.tell('⬇ ' + fn + ' wird geladen – siehe Downloads.', 'Anzeigen', () => show('list'), 6000);
}

// ---------------- Vorschau ueber der Oberflaeche ----------------
function openPlayer(a) {
  closePlayer();
  return new Promise(ok => {
    const items = (a.items || []).filter(x => /^https?:/i.test(x.url || '')); if (!items.length) { ok({ action: 'close', index: 0 }); return; }
    const v = new WebContentsView({ webPreferences: { partition: 'fox-player', preload: path.join(__dirname, 'player-preload.js'), sandbox: true, contextIsolation: true, webSecurity: false, autoplayPolicy: 'no-user-gesture-required' } });
    const p = player = { view: v, items, index: Math.max(0, Math.min(items.length - 1, +a.start || 0)), ok, full: false };
    v.setBackgroundColor('#000000'); win.contentView.addChildView(v); fitPlayer();
    const wc = v.webContents; wc.setWindowOpenHandler(() => ({ action: 'deny' })); wc.on('will-navigate', e => e.preventDefault());
    wc.on('enter-html-full-screen', () => fitPlayer()); wc.on('leave-html-full-screen', () => fitPlayer());
    wc.loadURL('fox://app/player.html').then(() => { if (player === p) wc.focus(); }).catch(() => {});
  });
}
function fitPlayer() { if (!player || !win || win.isDestroyed()) return; const [w, h] = win.getContentSize(); player.view.setBounds({ x: 0, y: 0, width: w, height: h }); }
function closePlayer() {
  const p = player; if (!p) return; player = null;
  try { win.contentView.removeChildView(p.view); } catch (e) {} try { p.view.webContents.close(); } catch (e) {}
  if (win && !win.isDestroyed()) { if (win.isFullScreen()) win.setFullScreen(false); win.webContents.focus(); }
  p.ok({ action: 'close', index: p.index });
}
function setupPlayerSession(ses) {
  serve(ses, ['player.html', 'hls.min.js']);
  // Manche Server liefern Videos nur mit passender Herkunft (Referer) und Anmeldung
  ses.webRequest.onBeforeSendHeaders((d, cb) => {
    const h = d.requestHeaders, it = player && player.items[player.index];
    if (!it || !/^https?:/i.test(d.url)) return cb({ requestHeaders: h });
    for (const k of Object.keys(it.headers || {})) { if (/^(host|range|content-length)$/i.test(k)) continue; for (const o of Object.keys(h)) if (o.toLowerCase() === k.toLowerCase()) delete h[o]; h[k] = String(it.headers[k]); }
    if (!(it.headers || {}).Origin) delete h.Origin;
    if (it.cookies) net.cookiesFor(d.url).then(c => { if (c) h.Cookie = [h.Cookie, c].filter(Boolean).join('; '); cb({ requestHeaders: h }); }); else cb({ requestHeaders: h });
  });
  ses.setPermissionRequestHandler((wc, perm, cb) => cb(perm === 'fullscreen')); ses.setPermissionCheckHandler((wc, perm) => perm === 'fullscreen');
}

// ---------------- Fertig-Meldungen, Fortschritt in der Taskleiste ----------------
let fin = [], finT = null;
function finished(name, file) {
  fin.push([name, file]); clearTimeout(finT);
  finT = setTimeout(() => {
    const l = fin; fin = []; if (SMOKE || !Notification.isSupported() || (win && win.isVisible() && win.isFocused())) return;
    const n = new Notification({ title: l.length > 1 ? l.length + ' Downloads fertig' : 'Download fertig', body: l.length > 1 ? l.slice(0, 3).map(x => x[0]).join(', ') : l[0][0], icon: ICON, silent: l.length < 1 });
    n.on('click', () => { if (l.length === 1 && l[0][1] && fs.existsSync(l[0][1])) shell.showItemInFolder(l[0][1]); else show('list'); }); n.show();
  }, 1200);
}
function onSum(s) {
  if (win && !win.isDestroyed()) win.setProgressBar(s.running ? (s.total > 0 ? Math.min(1, s.done / s.total) : 2) : -1, { mode: s.running && !(s.total > 0) ? 'indeterminate' : 'normal' });
  if (s.running && blocker < 0) blocker = powerSaveBlocker.start('prevent-app-suspension');
  else if (!s.running && blocker >= 0) { powerSaveBlocker.stop(blocker); blocker = -1; }
  if (tray) tray.setToolTip(s.running ? 'Fox Loader – ' + s.running + (s.running === 1 ? ' Download läuft' : ' Downloads laufen') : 'Fox Loader');
}

// ---------------- Fenster und Infobereich ----------------
function dropTray() { if (tray) { tray.destroy(); tray = null; } }
function toTray(quiet) {
  if (!tray) {
    tray = new Tray(ICO); tray.setToolTip('Fox Loader');
    tray.setContextMenu(Menu.buildFromTemplate([{ label: 'Fox Loader öffnen', click: () => show() }, { type: 'separator' }, { label: 'Alle pausieren', click: () => engine.pauseAll() }, { label: 'Alle weiter', click: () => engine.resumeAll() }, { type: 'separator' }, { label: 'Beenden', click: () => { quitting = true; app.quit(); } }]));
    tray.on('click', () => show()); tray.on('double-click', () => show());
  }
  win.hide();
  if (!quiet && !cfg.trayHint && Notification.isSupported()) { cfg.trayHint = 1; saveCfg(); new Notification({ title: 'Fox Loader läuft weiter', body: 'Du findest Fox Loader unten rechts neben der Uhr. Dort kannst du es auch beenden.', icon: ICON }).show(); }
}
const TYPES = { html: 'text/html; charset=utf-8', js: 'text/javascript; charset=utf-8' };
const FILES = { 'index.html': 'app/index.html', 'gram.js': 'app/gram.js', 'hls.min.js': 'app/hls.min.js', 'browser.html': 'browser.html', 'player.html': 'player.html' };
function serve(ses, names, start) {
  ses.protocol.handle('fox', async req => {
    const u = new URL(req.url), n = u.pathname.replace(/^\/+/, '');
    if (start && u.host === 'start') return new Response(start(), { headers: { 'Content-Type': TYPES.html } });
    if (u.host !== 'app' || !names.includes(n)) return new Response('', { status: 404 });
    return new Response(await fs.promises.readFile(path.join(__dirname, FILES[n])), { headers: { 'Content-Type': TYPES[n.split('.').pop()] } });
  });
}
function onScreen(b) {
  if (!b || !(b.width > 300)) return {};
  const { screen } = require('electron');
  return screen.getAllDisplays().some(d => b.x < d.bounds.x + d.bounds.width - 60 && b.x + b.width > d.bounds.x + 60 && b.y >= d.bounds.y - 10 && b.y < d.bounds.y + d.bounds.height - 60) ? b : { width: b.width, height: b.height };
}
function fromArgs(argv) {
  for (const a of argv.slice(1)) {
    if (/^(magnet:|https?:\/\/)/i.test(a)) return a;
    if (/\.torrent$/i.test(a) && fs.existsSync(a)) return 'foxtorrent:' + path.resolve(a);
  }
  return '';
}
function createWindow(hidden) {
  const b = onScreen(cfg.win);
  win = new BrowserWindow({
    width: b.width || 1120, height: b.height || 820, x: b.x, y: b.y, minWidth: 400, minHeight: 560, title: 'Fox Loader', icon: ICO, show: false, backgroundColor: '#0c0c0f', autoHideMenuBar: true,
    webPreferences: { preload: path.join(__dirname, 'preload.js'), sandbox: true, contextIsolation: true, nodeIntegration: false, backgroundThrottling: false, spellcheck: false }
  });
  win.setMenu(null);
  if (cfg.max) win.maximize();
  win.once('ready-to-show', () => { if (!hidden) win.show(); else toTray(true); });
  win.webContents.on('will-navigate', e => e.preventDefault());
  win.webContents.setWindowOpenHandler(d => { try { openExternal(d.url); } catch (e) {} return { action: 'deny' }; });
  win.webContents.on('before-input-event', (e, k) => { if (k.type === 'keyDown' && k.key === 'F12' && k.control) win.webContents.toggleDevTools(); });
  win.webContents.on('context-menu', (e, p) => {
    if (p.isEditable) Menu.buildFromTemplate([{ label: 'Ausschneiden', role: 'cut' }, { label: 'Kopieren', role: 'copy' }, { label: 'Einfügen', role: 'paste' }, { label: 'Alles auswählen', role: 'selectAll' }]).popup({ window: win });
    else if (p.selectionText) Menu.buildFromTemplate([{ label: 'Kopieren', role: 'copy' }]).popup({ window: win });
  });
  win.webContents.on('render-process-gone', (e, d) => { log('Oberflaeche weg', d.reason); ready = false; if (!quitting) setTimeout(() => { if (win && !win.isDestroyed()) win.reload(); }, 800); });
  win.on('resize', fitPlayer);
  win.on('close', e => {
    if (!win.isMinimized() && !win.isFullScreen()) { cfg.max = win.isMaximized(); if (!cfg.max) cfg.win = win.getBounds(); saveCfg(true); }
    const s = engine.sum();
    if (!quitting && !SMOKE && (cfg.tray || s.running || s.waiting)) { e.preventDefault(); toTray(); return; }
    quitting = true; closePlayer(); if (browser.alive) browser.win.close();
  });
  win.on('closed', () => { win = null; app.quit(); });
  win.loadURL('fox://app/index.html');
}

// ---------------- Start ----------------
protocol.registerSchemesAsPrivileged([{ scheme: 'fox', privileges: { standard: true, secure: true, supportFetchAPI: true, stream: true } }]);
app.userAgentFallback = app.userAgentFallback.replace(/\s(?:Electron|Fox\s?-?Loader)\/\S+/gi, '').replace(/Chrome\/(\d+)[\d.]+/, 'Chrome/$1.0.0.0');

if (!SMOKE && !app.requestSingleInstanceLock()) app.quit();
else {
  app.on('second-instance', (e, argv) => { const t = fromArgs(argv); show(); if (t) emit('shared', { text: t }); });
  app.on('web-contents-created', (e, wc) => wc.on('will-attach-webview', x => x.preventDefault()));
  app.on('window-all-closed', () => { if (quitting || !tray) app.quit(); });
  app.on('before-quit', () => { quitting = true; });
  app.on('will-quit', () => { if (engine) engine.close(); saveCfg(true); });
  app.whenReady().then(() => {
    Menu.setApplicationMenu(null);
    const ws = session.fromPartition('persist:fox'), def = session.defaultSession;
    net.init({ session: ws, net: enet });
    // Telegram erwartet die gleiche Herkunft wie in der Handy-App
    def.webRequest.onBeforeSendHeaders({ urls: ['wss://*.telegram.org/*'] }, (d, cb) => { d.requestHeaders.Origin = 'https://localhost'; cb({ requestHeaders: d.requestHeaders }); });
    def.setPermissionRequestHandler((wc, perm, cb) => cb(perm === 'clipboard-sanitized-write'));
    serve(def, ['index.html', 'gram.js', 'browser.html']);
    serve(ws, [], () => browser.startPage());
    setupPlayerSession(session.fromPartition('fox-player'));

    torrents = new Torrents(Object.assign({ lib: path.join(__dirname, 'app', 'torrent-lib.js') }, SMOKE ? global.foxTorrentOpts || {} : {}));
    engine = new Engine({ stateFile: path.join(DATA, 'downloads.json'), ffmpeg: FFMPEG, tmpFor, dirFor, torrents, done: j => finished(j.type === 'torrent' ? j.name : path.basename(j.path || j.name), j.path) });
    engine.on('job', j => emit('dm', j)); engine.on('sum', onSum);
    web = new Web({ session: ws, dataDir: DATA, emit });
    browser = new Browser({ web, icon: ICO, emit, grab, toMain: show, sites: SITES, bounds: onScreen(cfg.browser), saveBounds: b => { cfg.browser = b; saveCfg(); } });
    ws.on('will-download', onDownload);
    ws.webRequest.onCompleted({ urls: ['<all_urls>'], types: ['mainFrame', 'subFrame'] }, d => { if (d.method !== 'GET') { posts.set(d.url, 1); if (posts.size > 50) posts.delete(posts.keys().next().value); } });

    ipcMain.handle('fox', async (e, m, a) => {
      if (!win || e.sender !== win.webContents || !Object.prototype.hasOwnProperty.call(api, m) || typeof api[m] !== 'function') return { __err: 'Diese Funktion gibt es nicht' };
      try { return (await api[m](a || {})) || {}; } catch (x) { return { __err: String((x && x.message) || x) }; }
    });
    ipcMain.on('fox-bar', (e, c, a, b) => { if (browser.alive && e.sender === browser.win.webContents) browser.cmd(c, a, b); });
    ipcMain.on('fox-grab-match', e => { e.returnValue = web.grabMatch; });
    ipcMain.on('fox-grab', (e, t) => web.grabData(e.sender, t));
    ipcMain.handle('fox-player-init', e => { if (!player || e.sender !== player.view.webContents) return { items: [] }; return { start: player.index, items: player.items.map(x => ({ url: x.url, title: x.title, done: !!x.done, hls: !!x.hls, audio: x.audio || '' })) }; });
    ipcMain.on('fox-player', (e, c, i) => {
      if (!player || e.sender !== player.view.webContents) return;
      if (c === 'close') closePlayer(); else if (c === 'index') player.index = +i || 0; else if (c === 'load') emit('previewDownload', { index: +i || 0 });
    });
    shared = fromArgs(process.argv);
    createWindow(process.argv.includes('--hidden'));
    if (SMOKE) require('./smoke')({ app, api, engine, web, browser, torrents, dirFor, FFMPEG, toTray, show, get tray() { return tray; }, get win() { return win; }, get player() { return player; }, out: SMOKE, net });
  });
}
