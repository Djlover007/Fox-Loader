'use strict';
// Internet-Zugriff der Windows-App: eigene Kopfzeilen, Weiterleitungen selbst verfolgen,
// Cookies der angemeldeten Seiten mitschicken. Zwei Wege:
//  - "node":   eigene HTTP/1.1-Verbindungen (mehrere gleichzeitig, wichtig fuer Turbo)
//  - "chrome": das Netz von Chromium (Windows-Proxy, Windows-Zertifikate, Virenscanner)
// Geht der erste Weg nicht, wird der zweite probiert.
const http = require('http');
const https = require('https');
const zlib = require('zlib');

const UA = 'Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36';
const agentS = new https.Agent({ keepAlive: true, maxSockets: 64, maxFreeSockets: 16, timeout: 60000 });
const agentH = new http.Agent({ keepAlive: true, maxSockets: 64, maxFreeSockets: 16, timeout: 60000 });

let ses = null;          // Electron-Sitzung mit den Anmeldungen
let enet = null;         // electron.net
const viaChrome = new Map(); // Host -> Zeitpunkt, bis zu dem gleich der Chromium-Weg genommen wird
const proxyCache = new Map();

function init(o) { ses = o.session || null; enet = o.net || null; }

class NetErr extends Error {}
class HttpErr extends Error {
  constructor(code, after) {
    super('Server antwortet mit ' + code + (after > 0 ? ' (nach ' + Math.floor(after / 1048576) + ' MB)' : ''));
    this.code = code;
  }
}

async function cookiesFor(url) {
  if (!ses) return '';
  try {
    const l = await ses.cookies.get({ url });
    return l.map(c => c.name + '=' + c.value).join('; ');
  } catch (e) { return ''; }
}

// Laeuft Windows ueber einen Proxy? Dann muss alles ueber Chromium gehen.
async function hasProxy(url) {
  if (!ses) return false;
  let host = '';
  try { host = new URL(url).host; } catch (e) { return false; }
  const c = proxyCache.get(host);
  if (c && Date.now() - c.t < 60000) return c.v;
  let v = false;
  try { v = !/^\s*DIRECT/i.test(await ses.resolveProxy(url)); } catch (e) { v = false; }
  if (proxyCache.size > 300) proxyCache.clear();
  proxyCache.set(host, { t: Date.now(), v });
  return v;
}

function germanNetError(e) {
  const m = String((e && (e.code || e.message)) || e);
  if (/ENOTFOUND|EAI_AGAIN|ERR_NAME_NOT_RESOLVED/.test(m)) return 'Adresse nicht gefunden (kein Internet?)';
  if (/ERR_INTERNET_DISCONNECTED/.test(m)) return 'Kein Internet';
  if (/ECONNREFUSED|ERR_CONNECTION_REFUSED/.test(m)) return 'Server nimmt keine Verbindung an';
  if (/ETIMEDOUT|ERR_TIMED_OUT|ERR_CONNECTION_TIMED_OUT|Zeit/.test(m)) return 'Zeitüberschreitung';
  if (/ECONNRESET|EPIPE|socket hang up|ERR_CONNECTION_RESET|ERR_CONNECTION_CLOSED|ERR_EMPTY_RESPONSE|aborted/.test(m)) return 'Verbindung abgebrochen';
  if (/CERT|certificate|SSL|TLS/i.test(m)) return 'Sichere Verbindung klappt nicht (Zertifikat)';
  return String((e && e.message) || e);
}
function isCertErr(e) { return /CERT|certificate|SELF_SIGNED|UNABLE_TO|ERR_TLS|EPROTO|wrong version number/i.test(String((e && (e.code || '')) + ' ' + (e && e.message))); }

function lowerHeaders(h) {
  const o = {};
  for (const k of Object.keys(h || {})) {
    const v = h[k], l = k.toLowerCase();
    o[l] = l === 'set-cookie' ? [].concat(v) : Array.isArray(v) ? v.join(', ') : String(v);
  }
  return o;
}

function once1(method, url, headers, body, opt) {
  return new Promise((ok, no) => {
    const u = new URL(url), s = u.protocol === 'https:';
    let done = false;
    const req = (s ? https : http).request(url, { method, headers, agent: s ? agentS : agentH }, res => {
      done = true;
      clearTimeout(ct);
      req.setTimeout(0);
      res.setTimeout(opt.idle, () => res.destroy(new NetErr('Zeitüberschreitung')));
      ok({
        status: res.statusCode, headers: lowerHeaders(res.headers), url,
        stream: res, abort: () => { try { res.destroy(); } catch (e) {} try { req.destroy(); } catch (e) {} }
      });
    });
    const ct = setTimeout(() => req.destroy(new NetErr('Zeitüberschreitung')), opt.connect);
    req.on('error', e => { clearTimeout(ct); if (!done) no(e); });
    if (opt.signal) {
      if (opt.signal.aborted) req.destroy(new NetErr('gestoppt'));
      else opt.signal.addEventListener('abort', () => req.destroy(new NetErr('gestoppt')), { once: true });
    }
    if (body != null && method !== 'GET' && method !== 'HEAD') req.end(body); else req.end();
  });
}

function once2(method, url, headers, body, opt) {
  return new Promise((ok, no) => {
    let done = false;
    const req = enet.request({ method, url, session: ses || undefined, useSessionCookies: false, redirect: 'manual', cache: 'no-store', referrerPolicy: 'unsafe-url' });
    for (const k of Object.keys(headers)) {
      if (/^(host|content-length|connection|transfer-encoding|keep-alive|te|trailer|upgrade)$/i.test(k)) continue;
      try { req.setHeader(k, headers[k]); } catch (e) {}
    }
    const fin = r => { if (done) return; done = true; clearTimeout(ct); ok(r); };
    const ct = setTimeout(() => { if (!done) { done = true; try { req.abort(); } catch (e) {} no(new NetErr('Zeitüberschreitung')); } }, opt.connect + 10000);
    req.on('redirect', (status, m, to, h) => {
      const hd = lowerHeaders(h); if (!hd.location) hd.location = to;
      fin({ status, headers: hd, url, stream: null, abort: () => {} });
      try { req.abort(); } catch (e) {}
    });
    req.on('response', res => fin({
      status: res.statusCode, headers: lowerHeaders(res.headers), url, stream: res,
      abort: () => { try { req.abort(); } catch (e) {} }
    }));
    req.on('error', e => { clearTimeout(ct); if (!done) { done = true; no(e); } });
    if (opt.signal) {
      const st = () => { try { req.abort(); } catch (e) {} if (!done) { done = true; clearTimeout(ct); no(new NetErr('gestoppt')); } };
      if (opt.signal.aborted) st(); else opt.signal.addEventListener('abort', st, { once: true });
    }
    if (body != null && method !== 'GET' && method !== 'HEAD') req.write(body);
    req.end();
  });
}

/**
 * Anfrage mit Weiterleitungen. o: {method, headers, body, cookies, range, identity, signal, connect, idle, way}
 * Antwort: {status, headers (klein geschrieben), url (Endadresse), stream, abort()}
 */
async function open(url, o) {
  o = o || {};
  let u = url, method = o.method || 'GET', body = o.body;
  const opt = { connect: o.connect || 20000, idle: o.idle || 40000, signal: o.signal };
  for (let hop = 0; hop < 9; hop++) {
    if (!/^https?:\/\//i.test(u)) throw new NetErr('Ungültige Adresse');
    const h = { 'User-Agent': UA, 'Accept-Language': 'de-DE,de;q=0.9,en;q=0.8', 'Accept': '*/*' };
    let extra = '';
    for (const k of Object.keys(o.headers || {})) {
      const v = o.headers[k]; if (v == null || v === '') continue;
      if (/^cookie$/i.test(k)) { extra = String(v); continue; }
      const same = Object.keys(h).find(x => x.toLowerCase() === k.toLowerCase());
      if (same) delete h[same];
      h[k] = String(v);
    }
    const ck = o.cookies ? await cookiesFor(u) : '';
    const all = [ck, extra].filter(Boolean).join('; ');
    if (all) h.Cookie = all;
    if (o.range) h.Range = o.range;
    if (o.identity) h['Accept-Encoding'] = 'identity';
    else if (!Object.keys(h).some(k => /^accept-encoding$/i.test(k))) h['Accept-Encoding'] = 'gzip, deflate, br';
    if (body != null && method !== 'GET' && method !== 'HEAD') h['Content-Length'] = Buffer.byteLength(body);

    const host = new URL(u).host;
    const canChrome = !!enet && o.way !== 'node';
    let way = o.way === 'chrome' && canChrome ? 'chrome' : 'node';
    if (way === 'node' && canChrome && ((viaChrome.get(host) || 0) > Date.now() || await hasProxy(u))) way = 'chrome';
    let r;
    try {
      r = await (way === 'chrome' ? once2 : once1)(method, u, h, body, opt);
    } catch (e) {
      if (opt.signal && opt.signal.aborted) throw e;
      if (way === 'node' && canChrome && !/ENOTFOUND/.test(String(e.code))) {
        try { r = await once2(method, u, h, body, opt); }
        catch (e2) { throw new NetErr(germanNetError(e2)); }
        if (isCertErr(e)) viaChrome.set(host, Date.now() + 3600e3);
      } else throw new NetErr(germanNetError(e));
    }
    // Manche Seiten lassen nur echte Browser-Verbindungen durch
    if (way === 'node' && canChrome && r.stream && (r.status === 403 || r.status === 503 || (r.status === 429 && /vimeo|tiktok|pinterest/.test(host))) && (method === 'GET' || method === 'HEAD') && !o.noRetry) {
      let r2 = null;
      try { r2 = await once2(method, u, h, body, opt); } catch (e) { r2 = null; }
      if (r2 && r2.status < 400) { r.abort(); r = r2; viaChrome.set(host, Date.now() + 1800e3); }
      else if (r2) r2.abort();
    }
    if (r.status >= 300 && r.status < 400 && r.status !== 304) {
      const loc = r.headers.location;
      if (r.stream) r.abort();
      if (!loc) throw new NetErr('Weiterleitung ohne Ziel');
      u = new URL(loc, u).toString();
      if (r.status === 303 || ((r.status === 301 || r.status === 302) && method === 'POST')) { method = 'GET'; body = null; }
      continue;
    }
    r.url = u;
    return r;
  }
  throw new NetErr('Zu viele Weiterleitungen');
}

function decoded(r) {
  const enc = String(r.headers['content-encoding'] || '').toLowerCase();
  const s = r.stream;
  // Chromium entpackt selbst; Node nicht
  if (!s || !(s instanceof http.IncomingMessage)) return s;
  const z = /br/.test(enc) ? zlib.createBrotliDecompress() : /gzip/.test(enc) ? zlib.createGunzip() : /deflate/.test(enc) ? zlib.createInflate() : null;
  if (!z) return s;
  s.on('error', e => z.destroy(e));
  return s.pipe(z);
}

async function readAll(r, max) {
  const out = []; let n = 0;
  if (!r.stream) return Buffer.alloc(0);
  for await (const c of decoded(r)) {
    const b = Buffer.isBuffer(c) ? c : Buffer.from(c);
    out.push(b); n += b.length;
    if (max && n >= max) { r.abort(); break; }
  }
  return Buffer.concat(out);
}

async function text(url, o, max) {
  const r = await open(url, o);
  const b = await readAll(r, max || 12000000);
  return { status: r.status, headers: r.headers, url: r.url, body: b.toString('utf8') };
}

function contentLength(h) { const n = parseInt(h['content-length'], 10); return n >= 0 ? n : -1; }
function totalFromRange(cr) { const m = /\/(\d+)\s*$/.exec(cr || ''); return m ? parseInt(m[1], 10) : -1; }

const EXT = {
  mp4: 'video/mp4', m4v: 'video/x-m4v', mov: 'video/quicktime', webm: 'video/webm', mkv: 'video/x-matroska', avi: 'video/x-msvideo', wmv: 'video/x-ms-wmv', flv: 'video/x-flv', '3gp': 'video/3gpp', ts: 'video/mp2t', mpg: 'video/mpeg',
  jpg: 'image/jpeg', jpeg: 'image/jpeg', png: 'image/png', gif: 'image/gif', webp: 'image/webp', avif: 'image/avif', svg: 'image/svg+xml', bmp: 'image/bmp', heic: 'image/heic',
  mp3: 'audio/mpeg', m4a: 'audio/mp4', aac: 'audio/aac', ogg: 'audio/ogg', opus: 'audio/ogg', wav: 'audio/x-wav', flac: 'audio/flac',
  zip: 'application/zip', rar: 'application/vnd.rar', '7z': 'application/x-7z-compressed', pdf: 'application/pdf', apk: 'application/vnd.android.package-archive', exe: 'application/x-msdownload', msi: 'application/x-msi', iso: 'application/x-iso9660-image',
  txt: 'text/plain', srt: 'application/x-subrip', vtt: 'text/vtt', json: 'application/json', torrent: 'application/x-bittorrent', epub: 'application/epub+zip',
  doc: 'application/msword', docx: 'application/vnd.openxmlformats-officedocument.wordprocessingml.document', xls: 'application/vnd.ms-excel', xlsx: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet', ppt: 'application/vnd.ms-powerpoint', pptx: 'application/vnd.openxmlformats-officedocument.presentationml.presentation'
};
function mimeOf(ext) { return EXT[String(ext || '').toLowerCase()] || 'application/octet-stream'; }
function extOf(mime) {
  const m = String(mime || '').split(';')[0].trim().toLowerCase();
  if (!m) return '';
  const alias = { 'image/jpg': 'jpg', 'audio/mp3': 'mp3', 'audio/x-m4a': 'm4a', 'application/x-zip-compressed': 'zip', 'application/x-rar-compressed': 'rar', 'application/x-msdos-program': 'exe', 'application/x-iso9660-image': 'iso', 'audio/wav': 'wav', 'text/html': 'html' };
  if (alias[m]) return alias[m];
  for (const k of Object.keys(EXT)) if (EXT[k] === m) return k;
  return '';
}

/** Dateiname wie im Browser: Content-Disposition, sonst letzter Teil der Adresse, sonst "download". */
function guessName(url, disposition, mime) {
  let n = '';
  const d = String(disposition || '');
  let m = /filename\*\s*=\s*([\w-]+)?''([^;]+)/i.exec(d);
  if (m) { try { n = decodeURIComponent(m[2].trim().replace(/^"|"$/g, '')); } catch (e) { n = m[2]; } }
  if (!n) {
    m = /filename\s*=\s*"((?:[^"\\]|\\.)*)"/i.exec(d) || /filename\s*=\s*([^;]+)/i.exec(d);
    if (m) {
      n = m[1].trim().replace(/\\(.)/g, '$1');
      // Kopfzeilen kommen als Latin-1 an, oft steckt UTF-8 darin
      if (/[\u0080-\u00ff]/.test(n)) { const u8 = Buffer.from(n, 'latin1').toString('utf8'); if (!u8.includes('\ufffd')) n = u8; }
      if (/%[0-9a-f]{2}/i.test(n)) { try { n = decodeURIComponent(n); } catch (e) {} }
    }
  }
  if (!n) {
    try { n = decodeURIComponent(new URL(url).pathname.split('/').filter(Boolean).pop() || ''); } catch (e) { n = ''; }
  }
  n = n.split(/[\\/]/).pop().trim() || 'download';
  const ext = extOf(mime), dot = n.lastIndexOf('.');
  const has = dot > 0 && /^[a-z0-9]{1,8}$/i.test(n.slice(dot + 1));
  if (!has) n = n + '.' + (ext || 'bin');
  else if (/\.(php|aspx?|jsp|cgi|do)$/i.test(n) && ext && ext !== 'html') n = n.slice(0, dot) + '.' + ext;
  return n;
}

/** Adresse pruefen: Groesse, Typ, Dateiname, Laden in Teilen moeglich? */
async function probe(url, o) {
  const r = await open(url, Object.assign({}, o, { method: 'GET', range: 'bytes=0-0', identity: true }));
  r.abort();
  const ct = String(r.headers['content-type'] || '').split(';')[0].trim().toLowerCase();
  let size = -1, res = false;
  if (r.status === 206) { size = totalFromRange(r.headers['content-range']); res = size > 0; }
  else if (r.status === 200) size = contentLength(r.headers);
  const cd = r.headers['content-disposition'] || '';
  return { status: r.status, url: r.url, type: ct, disposition: cd, size, resumable: res, filename: guessName(r.url, cd, ct) };
}

module.exports = { init, open, text, readAll, probe, cookiesFor, contentLength, totalFromRange, mimeOf, extOf, guessName, germanNetError, HttpErr, NetErr, UA };
