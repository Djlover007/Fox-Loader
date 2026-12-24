'use strict';
// Fox Loader Download-Manager fuer Windows (gleiche Regeln wie DownloadEngine.java auf Android):
// Dateien in mehreren Teilen gleichzeitig, Pause/Fortsetzen auch nach Neustart, Warteschlange,
// HLS-Streams (auch mit getrenntem Ton), Bild+Ton zusammenfuegen, Tempolimit, Zeitplan, Torrents.
const EventEmitter = require('events');
const fs = require('fs');
const fsp = fs.promises;
const path = require('path');
const { spawn, execFile } = require('child_process');
const net = require('./net');

const CHUNK = 8 * 1024 * 1024;   // hoechstens 8 MB pro Anfrage (manche Server drosseln sonst)
const MIN_PART = 1024 * 1024;    // Teile nicht kleiner als 1 MB
const FATAL = new Set([401, 403, 404, 410]);
const PART_EXT = '.foxpart';

class Stop extends Error { constructor() { super('gestoppt'); } }
class NoRange extends Error { constructor() { super('Server kann nicht fortsetzen'); } }
const sleep = ms => new Promise(r => setTimeout(r, ms));

function clean(s) {
  let t = String(s == null ? '' : s).replace(/[\\/:*?"<>|\u0000-\u001f]+/g, ' ').replace(/\s+/g, ' ').trim();
  if (t.length > 90) t = t.slice(0, 90).trim();
  t = t.replace(/[. ]+$/, '');
  if (/^(con|prn|aux|nul|com\d|lpt\d)(\..*)?$/i.test(t)) t = '_' + t;
  return t;
}
function cleanFile(n) {
  const e = path.extname(String(n || '')), okExt = e.length > 1 && e.length <= 10;
  let b = clean(okExt ? n.slice(0, -e.length) : n) || 'datei';
  return b + (okExt ? '.' + e.slice(1).replace(/[^\w-]/g, '') : '');
}
function kindOf(mime) { const m = String(mime || ''); return /^video\//.test(m) ? 'video' : /^image\//.test(m) ? 'image' : /^audio\//.test(m) ? 'audio' : 'file'; }

function base32ToHex(s) {
  const al = 'abcdefghijklmnopqrstuvwxyz234567'; let bits = '', hex = '';
  for (const c of s) { const v = al.indexOf(c); if (v < 0) return ''; bits += v.toString(2).padStart(5, '0'); }
  for (let i = 0; i + 4 <= bits.length; i += 4) hex += parseInt(bits.slice(i, i + 4), 2).toString(16);
  return hex;
}
function magnetHash(m) {
  const x = /xt=urn:btih:([0-9a-z]+)/i.exec(m || ''); if (!x) return '';
  let h = x[1].toLowerCase(); if (h.length === 32) h = base32ToHex(h);
  return h.length === 40 ? h : '';
}
function magnetName(m) { const x = /[?&]dn=([^&]+)/.exec(m || ''); if (!x) return ''; try { return clean(decodeURIComponent(x[1].replace(/\+/g, ' '))); } catch (e) { return ''; } }

function split(size, resumable, n) {
  if (!resumable || !(size > 0)) return [{ s: 0, e: size > 0 ? size - 1 : -1, d: 0 }];
  const k = Math.max(1, Math.min(n, Math.floor(size / MIN_PART))), each = Math.floor(size / k), l = [];
  for (let i = 0; i < k; i++) l.push({ s: i * each, e: i === k - 1 ? size - 1 : (i + 1) * each - 1, d: 0 });
  return l;
}
const partDone = p => p.e >= 0 && p.s + p.d > p.e;

// ---- HLS-Listen lesen ----
function attrs(line) {
  const o = {}, re = /([A-Z0-9-]+)=("[^"]*"|[^,]*)/g; let m;
  const t = line.slice(line.indexOf(':') + 1);
  while ((m = re.exec(t))) o[m[1]] = m[2].replace(/^"|"$/g, '');
  return o;
}
/** Hauptliste: beste Stufe waehlen und dazu den getrennten Ton, falls es einen gibt. */
function pickMaster(pl, base) {
  const ls = pl.split(/\r?\n/), media = []; let best = null;
  for (const l of ls) if (/^#EXT-X-MEDIA:/.test(l)) media.push(attrs(l));
  for (let i = 0; i < ls.length; i++) {
    if (!/^#EXT-X-STREAM-INF/.test(ls[i])) continue;
    let k = i + 1; while (k < ls.length && (!ls[k].trim() || ls[k].startsWith('#'))) k++;
    if (k >= ls.length) continue;
    const a = attrs(ls[i]), bw = +a.BANDWIDTH || 0;
    if (!best || bw > best.bw) best = { bw, url: new URL(ls[k].trim(), base).toString(), group: a.AUDIO || '' };
  }
  if (!best) return null;
  let audio = '';
  if (best.group) {
    const g = media.filter(x => x.TYPE === 'AUDIO' && x['GROUP-ID'] === best.group);
    const d = g.find(x => x.DEFAULT === 'YES') || g.find(x => x.AUTOSELECT === 'YES') || g[0];
    if (d && d.URI) audio = new URL(d.URI, base).toString();
  }
  return { url: best.url, audio };
}
/** Stueckliste lesen; Stueck = Adresse oder "Adresse\tbytes=a-b" (mehrere Stuecke in einer Datei). */
function parseMedia(pl, base) {
  if (/#EXT-X-KEY:/.test(pl) && /METHOD=(?!NONE)/.test(pl)) throw new Error('Der Stream ist verschlüsselt, das geht leider nicht.');
  const segs = []; let init = '', br = null, off = {};
  const rng = (v, u) => {
    const m = /^(\d+)(?:@(\d+))?/.exec(v); if (!m) return '';
    const n = +m[1], o = m[2] != null ? +m[2] : (off[u] || 0); off[u] = o + n;
    return '\tbytes=' + o + '-' + (o + n - 1);
  };
  for (const raw of pl.split(/\r?\n/)) {
    const l = raw.trim(); if (!l) continue;
    if (l.startsWith('#EXT-X-MAP')) {
      const a = attrs(l); if (a.URI && !init) { const u = new URL(a.URI, base).toString(); init = u + (a.BYTERANGE ? rng(a.BYTERANGE, u) : ''); }
    } else if (l.startsWith('#EXT-X-BYTERANGE:')) br = l.slice(17);
    else if (!l.startsWith('#')) { const u = new URL(l, base).toString(); segs.push(u + (br ? rng(br, u) : '')); br = null; }
  }
  return { segs, init };
}

class Throttle {
  constructor() { this.rate = 0; this.next = 0; }
  set(r) { this.rate = Math.max(0, +r || 0); this.next = 0; }
  async take(n) {
    if (!this.rate) return;
    const now = Date.now(), at = Math.max(now, this.next);
    this.next = at + n * 1000 / this.rate;
    if (at - now > 4) await sleep(at - now);
  }
}

class Engine extends EventEmitter {
  /** o: {stateFile, tmpDir, ffmpeg, dirFor(kind,sub), torrents, done(job)} */
  constructor(o) {
    super();
    this.o = o; this.jobs = []; this.seq = 0; this.dirty = false; this.lastSave = 0; this.throttle = new Throttle();
    this.cfg = { parts: 8, maxActive: 3, autoResume: true, limit: 0, sched: { on: false, from: '01:00', to: '06:00' } };
    this.load();
    this.timer = setInterval(() => this.tick(), 800);
    this.timer2 = setInterval(() => this.checkWindow(), 15000);
  }

  // ---------------- Zustand ----------------
  load() {
    try {
      const d = JSON.parse(fs.readFileSync(this.o.stateFile, 'utf8'));
      Object.assign(this.cfg, d.cfg || {}); this.throttle.set(this.cfg.limit);
      for (const x of d.jobs || []) {
        const j = this.mk(x);
        if (j.state === 'run' || j.state === 'merge') j.state = this.cfg.autoResume ? 'wait' : 'pause';
        this.jobs.push(j);
      }
    } catch (e) {}
  }
  mk(x) {
    return Object.assign({
      id: '', tag: '', type: 'file', url: '', audio: '', name: '', ext: '', kind: 'auto', mime: '', meta: '', sub: '', headers: {}, cookies: false,
      state: 'wait', error: '', code: 0, note: '', uri: '', path: '', size: -1, sizeA: -1, created: Date.now(), finished: 0, resumable: false, resumableA: false, inited: false, nparts: 8,
      parts: [], partsA: [], segs: [], nv: 0, init: '', initA: '', segDone: '', segBytes: 0, now: false, recheck: false, ih: '', tfiles: [], outs: [], tdone: 0, tname: '', tdir: '', conv: '', tags: null, cover: ''
    }, x, { rt: { stop: false, reason: '', running: false, acs: new Set(), live: 0, speed: 0, lastB: -1, lastT: 0, active: 0, phase: '', peers: 0, seeds: 0, up: 0, down: 0, fprog: null, child: null } });
  }
  plain(j) { const o = Object.assign({}, j); delete o.rt; return o; }
  save(sync) {
    const s = JSON.stringify({ cfg: this.cfg, jobs: this.jobs.map(j => this.plain(j)) });
    this.dirty = false; this.lastSave = Date.now();
    try { fs.mkdirSync(path.dirname(this.o.stateFile), { recursive: true }); fs.writeFileSync(this.o.stateFile + '.tmp', s); fs.renameSync(this.o.stateFile + '.tmp', this.o.stateFile); } catch (e) {}
  }
  segCount(j) { let n = 0; for (const c of j.segDone) if (c === '1') n++; return n; }
  doneBytes(j) {
    if (j.type === 'torrent') return j.rt.live > 0 ? j.rt.live : j.tdone;
    if (j.type === 'hls') return j.segBytes + Math.max(0, j.rt.live);
    return j.parts.concat(j.partsA).reduce((s, p) => s + p.d, 0);
  }
  totalBytes(j) {
    if (j.type === 'hls') { const d = this.segCount(j); return d && j.segs.length ? Math.floor(j.segBytes * j.segs.length / d) : -1; }
    if (j.type === 'mux') return j.size > 0 && j.sizeA > 0 ? j.size + j.sizeA : -1;
    return j.size;
  }
  ui(j) {
    const r = j.rt;
    return {
      id: j.id, tag: j.tag, type: j.type, url: j.url, name: j.name, ext: j.ext, kind: j.kind, mime: j.mime, meta: j.meta, state: j.state, error: j.error, code: j.code, note: j.note, uri: j.uri, path: j.path,
      created: j.created, finished: j.finished, resumable: j.resumable, ih: j.ih, now: j.now, done: this.doneBytes(j), total: this.totalBytes(j), speed: Math.round(r.speed), active: r.active,
      segs: j.segs.length, segsDone: this.segCount(j), partsN: j.type === 'hls' ? 0 : j.parts.length, nfiles: j.tfiles.filter(f => !f.pad).length, nouts: j.outs.length, phase: r.phase, peers: r.peers, seeds: r.seeds, up: r.up
    };
  }
  sendJob(j) { this.emit('job', j.state === 'removed' ? { id: j.id, tag: j.tag, state: 'removed' } : this.ui(j)); }
  changed(j) { this.sendJob(j); this.save(); this.emit('sum', this.sum()); }
  list() { return this.jobs.map(j => this.ui(j)); }
  sum() {
    let running = 0, done = 0, total = 0, speed = 0, unknown = false;
    for (const j of this.jobs) if (j.rt.running) { running++; done += this.doneBytes(j); const t = this.totalBytes(j); if (t > 0) total += t; else unknown = true; speed += j.rt.speed; }
    return { running, waiting: this.jobs.filter(j => j.state === 'wait').length, done, total: unknown ? -1 : total, speed };
  }
  config(c) {
    if (c.parts != null) this.cfg.parts = Math.max(1, Math.min(32, +c.parts || 8));
    if (c.maxActive != null) this.cfg.maxActive = Math.max(1, Math.min(10, +c.maxActive || 3));
    if (c.autoResume != null) this.cfg.autoResume = !!c.autoResume;
    if (c.limit != null) { this.cfg.limit = Math.max(0, +c.limit || 0); this.throttle.set(this.cfg.limit); if (this.o.torrents) this.o.torrents.limit(this.cfg.limit); }
    if (c.sched) this.cfg.sched = Object.assign({}, this.cfg.sched, c.sched);
    this.save(); this.checkWindow(); this.schedule();
  }

  // ---------------- Befehle ----------------
  find(id) { return this.jobs.find(j => j.id === id) || null; }
  async add(spec) {
    const j = this.mk({
      id: 'j' + Date.now() + '_' + (++this.seq), tag: String(spec.tag || ''), type: ['hls', 'mux', 'torrent'].includes(spec.type) ? spec.type : 'file', url: String(spec.url || ''), audio: String(spec.audio || ''),
      name: clean(spec.name || ''), ext: String(spec.ext || '').toLowerCase().replace(/[^a-z0-9]/g, ''), kind: ['audio', 'video', 'image', 'file'].includes(spec.kind) ? spec.kind : 'auto', mime: String(spec.mime || ''),
      meta: String(spec.meta || ''), sub: clean(spec.sub || ''), headers: spec.headers || {}, cookies: !!spec.cookies, nparts: Math.min(32, +spec.parts || this.cfg.parts), now: !!spec.now,
      conv: spec.conv === 'mp3' ? 'mp3' : '', tags: spec.tags || null, cover: String(spec.cover || '')
    });
    if (j.type === 'torrent') {
      j.kind = 'file'; j.ext = ''; j.ih = magnetHash(j.url); j.name = j.name || magnetName(j.url) || 'Torrent';
      if (spec.b64 || spec.file) {
        const b = spec.b64 ? Buffer.from(spec.b64, 'base64') : fs.readFileSync(spec.file);
        if (b.length < 20 || b[0] !== 0x64) throw new Error('Das ist keine Torrent-Datei.');
        fs.mkdirSync(this.tmp(j), { recursive: true }); fs.writeFileSync(path.join(this.tmp(j), 'meta.torrent'), b);
      }
    }
    this.jobs.push(j); this.changed(j); this.schedule();
    return j.id;
  }
  findTorrent(ih) { const j = ih && this.jobs.find(x => x.type === 'torrent' && x.ih === ih && x.state !== 'done'); return j ? j.id : null; }
  halt(j, reason) {
    j.rt.reason = reason; j.rt.stop = true;
    for (const a of Array.from(j.rt.acs)) { try { a.abort(); } catch (e) {} }
    if (reason === 'cancel' && j.rt.child) { try { j.rt.child.kill(); } catch (e) {} }
  }
  pause(id) {
    const j = this.find(id); if (!j) return;
    if (j.state === 'run') { this.halt(j, 'pause'); return; }
    if (j.state === 'wait') { j.state = 'pause'; this.changed(j); }
  }
  resume(id, now) {
    const j = this.find(id); if (!j) return;
    if (j.rt.running && j.rt.stop && j.rt.reason === 'pause') { j.rt.reason = 'wait'; if (now) j.now = true; return; }   // haelt noch an: danach gleich weiter
    if (j.state !== 'pause' && j.state !== 'error' && !(now && j.state === 'wait')) return;
    j.state = 'wait'; j.error = ''; j.code = 0; j.note = ''; if (now) j.now = true;
    this.changed(j); this.schedule();
  }
  pauseAll() { for (const j of this.jobs.slice()) this.pause(j.id); }
  resumeAll() { for (const j of this.jobs.slice()) if (j.state === 'pause') this.resume(j.id); }
  cancel(id) { const j = this.find(id); if (!j) return; if (j.rt.running) this.halt(j, 'cancel'); else this.discard(j, true); }
  cancelByTag(tag) { if (tag) for (const j of this.jobs.slice()) if (j.tag === tag && j.state !== 'done') this.cancel(j.id); }
  remove(id, deleteFile) { const j = this.find(id); if (!j) return; if (j.rt.running) return this.cancel(id); this.discard(j, deleteFile || j.state !== 'done'); }
  /** Frische Adresse fuer einen Download, dessen Link abgelaufen ist; macht an derselben Stelle weiter. */
  update(id, o) {
    const j = this.find(id); if (!j || j.rt.running || j.state === 'done') return false;
    if (o.url) j.url = String(o.url);
    if (o.audio != null) j.audio = String(o.audio);
    if (o.headers) j.headers = o.headers;
    j.recheck = j.inited; j.state = 'pause'; this.resume(id, j.now); return true;
  }
  discard(j, deleteFile) {
    if (deleteFile) this.deleteOutput(j);
    if (j.tdir || j.type !== 'file') this.deleteTemp(j);
    this.jobs = this.jobs.filter(x => x !== j); j.state = 'removed';
    this.changed(j); this.schedule();
  }

  // ---------------- Zeitplan und Warteschlange ----------------
  inWindow() {
    const s = this.cfg.sched; if (!s || !s.on) return true;
    const m = t => { const x = /^(\d{1,2}):(\d{2})/.exec(t || ''); return x ? +x[1] * 60 + +x[2] : 0; };
    const a = m(s.from), b = m(s.to), d = new Date(), n = d.getHours() * 60 + d.getMinutes();
    return a === b ? true : a < b ? n >= a && n < b : n >= a || n < b;
  }
  checkWindow() {
    if (this.inWindow()) { this.schedule(); return; }
    for (const j of this.jobs) if (j.rt.running && j.state === 'run' && !j.now) this.halt(j, 'wait');
  }
  schedule() {
    let running = this.jobs.filter(j => j.rt.running).length; const win = this.inWindow();
    for (const j of this.jobs) {
      if (running >= this.cfg.maxActive) break;
      if (j.state !== 'wait' || j.rt.running) continue;
      if (!win && !j.now) { const n = 'Wartet bis ' + this.cfg.sched.from + ' Uhr (Zeitplan)'; if (j.note !== n) { j.note = n; this.sendJob(j); } continue; }
      running++; this.start(j);
    }
    this.emit('sum', this.sum());
  }
  start(j) {
    Object.assign(j.rt, { stop: false, reason: '', running: true, speed: 0, lastB: -1, live: j.type === 'torrent' ? j.tdone : 0 });
    j.state = 'run'; j.error = ''; j.code = 0; j.note = '';
    this.sendJob(j);
    this.runJob(j);
  }
  async runJob(j) {
    try {
      if (j.type === 'torrent') await this.o.torrents.run(this, j);
      else if (j.type === 'hls') await this.runHls(j);
      else if (j.type === 'mux') await this.runMux(j);
      else await this.runFile(j);
      j.state = 'done'; j.finished = Date.now(); Object.assign(j.rt, { running: false, speed: 0, active: 0 });
      this.changed(j); if (this.o.done) this.o.done(j);
    } catch (e) {
      const reason = j.rt.reason, stopped = j.rt.stop || e instanceof Stop;
      Object.assign(j.rt, { running: false, speed: 0, active: 0 });
      if (stopped && reason === 'cancel') { this.discard(j, true); return; }
      if (stopped && reason === 'wait') { j.state = 'wait'; j.note = ''; }
      else if (stopped && reason !== 'error') j.state = 'pause';
      else { j.state = 'error'; j.code = e.code > 0 ? e.code : 0; j.error = e.code === 'ENOSPC' ? 'Die Festplatte ist voll.' : e.code === 'EACCES' || e.code === 'EPERM' ? 'Kein Zugriff auf den Ordner. Blockt Windows (Ordnerschutz) Fox Loader?' : String(e.message || e); }
      this.changed(j);
    } finally { this.schedule(); }
  }
  tick() {
    const now = Date.now(); let run = false;
    for (const j of this.jobs) {
      if (!j.rt.running) continue; run = true;
      const b = this.doneBytes(j), r = j.rt;
      if (j.type === 'torrent' && j.state === 'run') r.speed = r.down;
      else if (r.lastB >= 0 && now > r.lastT) { const inst = Math.max(0, b - r.lastB) * 1000 / (now - r.lastT); r.speed = r.speed <= 0 ? inst : r.speed * 0.6 + inst * 0.4; }
      r.lastB = b; r.lastT = now; this.sendJob(j);
    }
    if (run) { if (this.dirty || now - this.lastSave > 3000) this.save(); this.emit('sum', this.sum()); }
  }

  // ---------------- Anfragen ----------------
  async req(j, url, o) {
    const ac = new AbortController(); j.rt.acs.add(ac);
    if (j.rt.stop) ac.abort();
    try {
      const r = await net.open(url, Object.assign({ headers: j.headers, cookies: j.cookies, identity: true, signal: ac.signal }, o));
      r.release = () => { j.rt.acs.delete(ac); };
      return r;
    } catch (e) { j.rt.acs.delete(ac); throw e; }
  }
  async probe(j, url) {
    const r = await this.req(j, url, { range: 'bytes=0-0' }); r.release(); r.abort();
    const ct = String(r.headers['content-type'] || '').split(';')[0].trim().toLowerCase();
    let size = -1, res = false;
    if (r.status === 206) { size = net.totalFromRange(r.headers['content-range']); res = size > 0; }
    else if (r.status === 200) size = net.contentLength(r.headers);
    else throw new net.HttpErr(r.status, 0);
    return { size, resumable: res, type: ct, filename: net.guessName(r.url, r.headers['content-disposition'], ct) };
  }

  // ---------------- Datei in Teilen ----------------
  async initFile(j) {
    const p = await this.probe(j, j.url);
    if (p.type === 'text/html' && ['video', 'audio', 'image'].includes(j.kind)) throw new Error('Der Server schickt eine Webseite statt der Datei.');
    j.size = p.size; j.resumable = p.resumable;
    if (!j.mime && p.type && p.type !== 'application/octet-stream') j.mime = p.type;
    if (!j.name || !j.ext) {
      const dot = p.filename.lastIndexOf('.'), b = dot > 0 ? p.filename.slice(0, dot) : p.filename, e = dot > 0 ? p.filename.slice(dot + 1) : '';
      if (!j.name) j.name = clean(b) || 'download';
      if (!j.ext) j.ext = e.toLowerCase().replace(/[^a-z0-9]/g, '') || net.extOf(j.mime) || 'bin';
    }
    if (!j.mime) j.mime = net.mimeOf(j.ext);
    if (j.kind === 'auto') j.kind = kindOf(j.mime);
    j.parts = split(j.size, j.resumable, j.nparts); j.inited = true; j.recheck = false; this.changed(j);
  }
  /** Nach neuer Adresse: gleiche Datei (gleiche Groesse)? Sonst von vorn. */
  async recheckOne(j, url, sizeKey, resKey, partsKey, n) {
    const p = await this.probe(j, url);
    if (p.size !== j[sizeKey] || (!p.resumable && j[resKey])) { j[sizeKey] = p.size; j[resKey] = p.resumable; j[partsKey] = split(p.size, p.resumable, n); return true; }
    return false;
  }
  async runFile(j) {
    if (!j.inited || !j.parts.length) await this.initFile(j);
    else if (j.recheck) { await this.recheckOne(j, j.url, 'size', 'resumable', 'parts', j.nparts); j.recheck = false; }
    const fh = await this.openOut(j);
    try {
      try { await this.runParts(j, j.url, j.parts, j.resumable, fh, 'size'); }
      catch (e) {
        if (!(e instanceof NoRange)) throw e;
        j.resumable = false; j.parts = split(j.size, false, 1); j.note = 'Server erlaubt nur eine Verbindung'; this.changed(j);
        await this.runParts(j, j.url, j.parts, false, fh, 'size');
      }
      if (!j.rt.stop) { this.checkComplete(j.parts, j.size); await fh.truncate(j.parts.reduce((s, p) => Math.max(s, p.s + p.d), 0)); }
    } finally { await fh.close().catch(() => {}); }
    if (j.rt.stop) throw new Stop();
    if (j.conv === 'mp3') await this.toMp3(j);
    await this.finishOut(j);
  }
  checkComplete(parts, size) {
    const got = parts.reduce((s, p) => s + p.d, 0);
    if (size > 0 && got < size) throw new Error('Download unvollständig (' + Math.floor(got / 1048576) + ' von ' + Math.floor(size / 1048576) + ' MB)');
    if (!got) throw new Error('Leere Datei');
  }
  async runParts(j, url, parts, resumable, fh, sizeKey) {
    if (!resumable) { parts[0].d = 0; j.rt.active = 1; try { await this.runPart(j, url, parts[0], false, fh, sizeKey); } finally { j.rt.active = 0; } return; }
    const queue = parts.filter(p => !partDone(p)); if (!queue.length) return;
    let err = null; const busy = new Set();
    const work = async () => {
      for (;;) {
        if (j.rt.stop || err) return;
        let p = queue.shift();
        if (!p) {
          // fertig: dem langsamsten Teil die Haelfte abnehmen
          let big = null, rest = 0;
          for (const q of busy) { const r = q.e - (q.s + q.d) + 1; if (r > rest) { rest = r; big = q; } }
          if (!big || rest < 6 * MIN_PART) return;
          const mid = big.e - Math.floor(rest / 2) + 1;
          p = { s: mid, e: big.e, d: 0 }; big.e = mid - 1; parts.push(p);
        }
        busy.add(p); j.rt.active = busy.size;
        try { await this.runPart(j, url, p, true, fh, sizeKey); }
        catch (e) { if (!err) { err = e; for (const a of Array.from(j.rt.acs)) a.abort(); } }
        finally { busy.delete(p); j.rt.active = busy.size; }
      }
    };
    const n = Math.min(32, Math.max(queue.length, 1));
    const st = { stopAll: () => !!err }; j.rt.fail = st;
    await Promise.all(Array.from({ length: n }, work));
    j.rt.fail = null;
    if (err && !j.rt.stop) throw err;
  }
  async runPart(j, url, p, resumable, fh, sizeKey) {
    let fails = 0; const dead = () => j.rt.stop || (j.rt.fail && j.rt.fail.stopAll());
    while (!dead()) {
      const from = p.s + p.d; if (p.e >= 0 && from > p.e) return;
      let range = null;
      if (resumable) { let to = from + CHUNK - 1; if (p.e >= 0) to = Math.min(p.e, to); range = 'bytes=' + from + '-' + to; }
      let r = null, got = 0;
      try {
        r = await this.req(j, url, { range });
        if (r.status === 416 && p.e < 0) return;
        if (resumable && r.status === 200 && from > 0) throw new NoRange();
        if (r.status !== 200 && r.status !== 206) throw new net.HttpErr(r.status, this.doneBytes(j));
        if (!resumable && p.e < 0) { const cl = net.contentLength(r.headers); if (cl > 0) { p.e = cl - 1; if (!(j[sizeKey] > 0)) j[sizeKey] = cl; } }
        for await (const c of r.stream) {
          if (dead()) break;
          let b = c, len = b.length; const pos = p.s + p.d;
          if (p.e >= 0 && pos + len - 1 > p.e) len = p.e - pos + 1;
          if (len <= 0) break;
          await this.throttle.take(len);
          await fh.write(b, 0, len, pos);
          p.d += len; got += len; this.dirty = true;
          if (p.e >= 0 && p.s + p.d > p.e) break;
        }
        if (dead()) return;
        if (!resumable) {
          if (p.e < 0) p.e = p.s + p.d - 1;
          if (p.s + p.d <= p.e) throw new net.NetErr('Verbindung abgebrochen');
          return;
        }
        fails = 0;
        if (!got) { if (p.e < 0) { p.e = p.s + p.d - 1; return; } throw new Error('Leere Antwort'); }
      } catch (e) {
        if (dead()) return;
        if (e instanceof NoRange || (e instanceof net.HttpErr && FATAL.has(e.code)) || e.code === 'ENOSPC') throw e;
        if (!resumable) p.d = 0;
        if (got > 0 && resumable) fails = 0;
        if (++fails > 6) throw e instanceof Error && !(e instanceof net.HttpErr) && !(e instanceof net.NetErr) ? new Error(net.germanNetError(e)) : e;
        const until = Date.now() + Math.min(30000, 500 * (1 << fails));
        while (!dead() && Date.now() < until) await sleep(150);
      } finally { if (r) { r.release(); if (r.stream && !r.stream.readableEnded) r.abort(); } }
    }
  }

  // ---------------- Bild + Ton getrennt ----------------
  async runMux(j) {
    const dir = this.tmp(j); fs.mkdirSync(dir, { recursive: true });
    const fv = path.join(dir, 'video.part'), fa = path.join(dir, 'audio.part'), half = Math.max(1, Math.floor(j.nparts / 2));
    if (!j.inited) {
      const a = await this.probe(j, j.url); j.size = a.size; j.resumable = a.resumable;
      const b = await this.probe(j, j.audio); j.sizeA = b.size; j.resumableA = b.resumable;
      j.parts = split(j.size, j.resumable, half); j.partsA = split(j.sizeA, j.resumableA, half);
      j.ext = j.ext || 'mp4'; j.mime = j.mime || 'video/mp4'; if (j.kind === 'auto') j.kind = 'video';
      j.inited = true; j.recheck = false; this.changed(j);
    } else if (j.recheck) {
      await this.recheckOne(j, j.url, 'size', 'resumable', 'parts', half);
      await this.recheckOne(j, j.audio, 'sizeA', 'resumableA', 'partsA', half); j.recheck = false;
    }
    const one = async (file, url, key, res, sk) => {
      if (!fs.existsSync(file)) { fs.writeFileSync(file, ''); for (const p of j[key]) p.d = 0; }
      const fh = await fsp.open(file, 'r+');
      try {
        await this.runParts(j, url, j[key], j[res], fh, sk);
        if (!j.rt.stop) { this.checkComplete(j[key], j[sk]); await fh.truncate(j[key].reduce((s, p) => Math.max(s, p.s + p.d), 0)); }
      } finally { await fh.close().catch(() => {}); }
      if (j.rt.stop) throw new Stop();
    };
    await one(fv, j.url, 'parts', 'resumable', 'size');
    await one(fa, j.audio, 'partsA', 'resumableA', 'sizeA');
    j.state = 'merge'; this.sendJob(j);
    await this.pack(j, ['-i', fv, '-i', fa, '-map', '0:v:0', '-map', '1:a:0'], dir);
  }

  // ---------------- HLS ----------------
  async readList(j, url) {
    const r = await this.req(j, url, {});
    try { if (r.status !== 200) throw new net.HttpErr(r.status, 0); return { t: (await net.readAll(r, 8000000)).toString('utf8'), base: r.url }; }
    finally { r.release(); r.abort(); }
  }
  async initHls(j) {
    let l = await this.readList(j, j.url), aud = j.audio;
    if (!/#EXTM3U/.test(l.t)) throw new Error('Das ist keine Stream-Liste.');
    if (/#EXT-X-STREAM-INF/.test(l.t)) {
      const m = pickMaster(l.t, l.base); if (!m) throw new Error('Stream-Liste leer');
      l = await this.readList(j, m.url); if (!aud) aud = m.audio;
    }
    const v = parseMedia(l.t, l.base); if (!v.segs.length) throw new Error('Keine Stream-Stücke gefunden');
    let a = { segs: [], init: '' };
    if (aud) { const la = await this.readList(j, aud); a = parseMedia(la.t, la.base); }
    const segs = v.segs.concat(a.segs);
    // nach neuer Adresse: gleiche Stueckzahl -> Geladenes behalten
    const same = j.recheck && j.segs.length === segs.length && j.nv === v.segs.length;
    j.segs = segs; j.nv = v.segs.length; j.init = v.init; j.initA = a.init;
    if (!same) { j.segDone = '0'.repeat(segs.length); j.segBytes = 0; }
    j.ext = j.ext || 'mp4'; j.mime = j.mime || 'video/mp4'; if (j.kind === 'auto') j.kind = 'video';
    j.inited = true; j.recheck = false; this.changed(j);
  }
  async fetchWhole(j, seg, file) {
    const [url, range] = seg.split('\t'); let fails = 0;
    for (;;) {
      if (j.rt.stop) throw new Stop();
      let r = null, got = 0;
      try {
        r = await this.req(j, url, { range: range || null });
        if (r.status !== 200 && r.status !== 206) throw new net.HttpErr(r.status, 0);
        const m = range && /bytes=(\d+)-(\d+)/.exec(range), skip = m && r.status === 200 ? +m[1] : 0, want = m ? +m[2] - +m[1] + 1 : -1;
        const fh = await fsp.open(file + '.tmp', 'w'); let pos = 0;
        try {
          for await (const c of r.stream) {
            if (j.rt.stop) throw new Stop();
            let b = c; const at = pos; pos += b.length;
            if (skip && at < skip) { if (pos <= skip) continue; b = b.subarray(skip - at); }
            if (want >= 0 && got + b.length > want) b = b.subarray(0, want - got);
            if (!b.length) break;
            await this.throttle.take(b.length); await fh.write(b); got += b.length; j.rt.live += b.length;
          }
        } finally { await fh.close().catch(() => {}); }
        const cl = r.status === 200 && !m ? net.contentLength(r.headers) : want;
        if (cl > 0 && got < cl) throw new Error('Stück unvollständig');
        await fsp.rename(file + '.tmp', file); j.rt.live -= got; return;
      } catch (e) {
        j.rt.live -= got;
        if (j.rt.stop) throw new Stop();
        if ((e instanceof net.HttpErr && FATAL.has(e.code)) || e.code === 'ENOSPC') throw e;
        if (++fails > 4) throw e instanceof net.HttpErr ? e : new Error(net.germanNetError(e));
        await sleep(600 * fails);
      } finally { if (r) { r.release(); if (r.stream && !r.stream.readableEnded) r.abort(); } }
    }
  }
  async runHls(j) {
    const dir = this.tmp(j); fs.mkdirSync(dir, { recursive: true });
    if (!j.inited || !j.segs.length || j.recheck) await this.initHls(j);
    const fI = path.join(dir, 'init.seg'), fIA = path.join(dir, 'initA.seg'), seg = i => path.join(dir, 's' + String(i).padStart(6, '0') + '.seg');
    if (j.init && !fs.existsSync(fI)) await this.fetchWhole(j, j.init, fI);
    if (j.initA && !fs.existsSync(fIA)) await this.fetchWhole(j, j.initA, fIA);
    const done = j.segDone.split(''); let next = 0, err = null;
    const work = async () => {
      j.rt.active++;
      try {
        while (!j.rt.stop && !err) {
          const i = next++; if (i >= j.segs.length) return;
          if (done[i] === '1' && fs.existsSync(seg(i))) continue;
          await this.fetchWhole(j, j.segs[i], seg(i));
          done[i] = '1'; j.segDone = done.join(''); j.segBytes += fs.statSync(seg(i)).size; this.dirty = true;
        }
      } catch (e) { if (!(e instanceof Stop) && !err) { err = e; for (const a of Array.from(j.rt.acs)) a.abort(); } }
      finally { j.rt.active--; }
    };
    await Promise.all(Array.from({ length: Math.max(1, Math.min(6, j.nparts)) }, work));
    if (err && !j.rt.stop) throw err;
    if (j.rt.stop) throw new Stop();
    j.state = 'merge'; this.sendJob(j);
    const join = async (out, init, a, b) => {
      const w = fs.createWriteStream(out);
      const put = f => new Promise((ok, no) => { const s = fs.createReadStream(f); s.on('error', no); s.on('end', ok); s.pipe(w, { end: false }); });
      if (init) await put(init);
      for (let i = a; i < b; i++) await put(seg(i));
      await new Promise((ok, no) => { w.on('error', no); w.end(ok); });
    };
    const fv = path.join(dir, 'all.v'), fa = path.join(dir, 'all.a'), hasA = j.segs.length > j.nv;
    await join(fv, j.init ? fI : '', 0, j.nv);
    if (hasA) await join(fa, j.initA ? fIA : '', j.nv, j.segs.length);
    await this.pack(j, hasA ? ['-i', fv, '-i', fa, '-map', '0:v:0', '-map', '1:a:0'] : ['-i', fv, '-map', '0:v:0?', '-map', '0:a:0?'], dir);
  }

  // ---------------- ffmpeg ----------------
  ff(j, args) {
    return new Promise((ok, no) => {
      const c = spawn(this.o.ffmpeg, ['-hide_banner', '-loglevel', 'error', '-nostdin', '-y'].concat(args), { windowsHide: true });
      if (j) j.rt.child = c; let err = '';
      c.stderr.on('data', d => { err = (err + d).slice(-2000); });
      c.on('error', e => { if (j) j.rt.child = null; no(new Error('Video-Umwandler startet nicht (' + e.code + '). Blockt der Virenscanner ffmpeg.exe?')); });
      c.on('close', code => { if (j) j.rt.child = null; if (code === 0) ok(); else no(new Error((err.trim().split('\n').pop() || 'Fehler ' + code).slice(0, 160))); });
    });
  }
  /** Umpacken ohne Neukodieren: erst MP4, wenn das Format nicht passt MKV. */
  async pack(j, input, dir) {
    let out = path.join(dir, 'out.mp4');
    try { await this.ff(j, input.concat(['-c', 'copy', '-movflags', '+faststart', out])); }
    catch (e) {
      if (j.rt.stop) throw new Stop();
      out = path.join(dir, 'out.mkv');
      try { await this.ff(j, input.concat(['-c', 'copy', out])); j.ext = 'mkv'; j.mime = 'video/x-matroska'; }
      catch (e2) { throw new Error('Video ließ sich nicht zusammensetzen: ' + e.message); }
    }
    if (j.rt.stop) throw new Stop();
    const size = fs.statSync(out).size; if (!size) throw new Error('Leere Datei');
    const dst = this.reserve(j); await this.move(out, dst.part);
    j.path = dst.part; await this.finishOut(j);
    j.parts = [{ s: 0, e: size - 1, d: size }]; j.partsA = []; j.size = size; j.sizeA = 0;
    if (j.type === 'hls') { j.segBytes = size; j.segs = j.segs.slice(0, 1); j.segDone = '1'; }
    this.deleteTemp(j);
  }

  /** Geladenen Ton in MP3 umwandeln, mit Titel, Interpret und Cover. */
  async toMp3(j) {
    const dir = this.tmp(j); fs.mkdirSync(dir, { recursive: true });
    j.state = 'merge'; j.rt.phase = 'mp3'; this.sendJob(j);
    const t = j.tags || {}, meta = [], out = path.join(dir, 'out.mp3'); let cover = '';
    if (t.title) meta.push('-metadata', 'title=' + t.title);
    if (t.artist) meta.push('-metadata', 'artist=' + t.artist);
    if (t.album) meta.push('-metadata', 'album=' + t.album);
    const cm = /^data:image\/\w+;base64,(.+)$/.exec(j.cover);
    if (cm) { cover = path.join(dir, 'cover'); fs.writeFileSync(cover, Buffer.from(cm[1], 'base64')); }
    else if (/^https?:/i.test(j.cover)) { try { cover = path.join(dir, 'cover'); await this.fetchWhole(j, j.cover, cover); } catch (e) { cover = ''; if (j.rt.stop) throw new Stop(); } }
    const a = ['-c:a', 'libmp3lame', '-b:a', '192k', '-id3v2_version', '3'].concat(meta);
    try {
      if (!cover) throw new Error('ohne Cover');
      await this.ff(j, ['-i', j.path, '-i', cover, '-map', '0:a:0', '-map', '1:v:0', '-c:v', 'mjpeg', '-pix_fmt', 'yuvj420p', '-disposition:v', 'attached_pic', '-metadata:s:v', 'title=Album cover', '-metadata:s:v', 'comment=Cover (front)'].concat(a, out));
    } catch (e) {
      if (j.rt.stop) throw new Stop();
      try { await this.ff(j, ['-i', j.path, '-map', '0:a:0'].concat(a, out)); } catch (e2) { throw new Error('Ton ließ sich nicht umwandeln: ' + e2.message); }
    }
    if (j.rt.stop) throw new Stop();
    const old = j.path, size = fs.statSync(out).size;
    j.ext = 'mp3'; j.mime = 'audio/mpeg'; j.kind = 'audio';
    const dst = this.reserve(j); await this.move(out, dst.part); fs.rmSync(old, { force: true });
    j.path = dst.part; j.size = size; j.parts = [{ s: 0, e: size - 1, d: size }]; this.deleteTemp(j);
  }

  // ---------------- Zieldatei ----------------
  tmp(j) { if (!j.tdir) j.tdir = path.join(this.o.tmpFor ? this.o.tmpFor(j) : this.o.tmpDir, j.id); return j.tdir; }
  fileName(j) { return (j.name || 'download') + (j.ext ? '.' + j.ext : ''); }
  unique(dir, base, ext) {
    let f = path.join(dir, base + ext), k = 1;
    const used = p => fs.existsSync(p) || fs.existsSync(p + PART_EXT) || this.jobs.some(j => j.path === p + PART_EXT);
    while (used(f)) f = path.join(dir, base + ' (' + (k++) + ')' + ext);
    return f;
  }
  reserve(j) {
    const dir = this.o.dirFor(j.kind, j.sub); fs.mkdirSync(dir, { recursive: true });
    const f = this.unique(dir, j.name || 'download', j.ext ? '.' + j.ext : '');
    return { final: f, part: f + PART_EXT };
  }
  async move(a, b) {
    try { await fsp.rename(a, b); }
    catch (e) { if (e.code !== 'EXDEV') throw e; await fsp.copyFile(a, b); await fsp.unlink(a).catch(() => {}); }
  }
  async openOut(j) {
    if (!j.path || !fs.existsSync(j.path)) {
      for (const p of j.parts) p.d = 0;
      j.path = this.reserve(j).part; fs.writeFileSync(j.path, ''); this.changed(j);
      // Grosse Dateien unter Windows als "sparse" anlegen, sonst fuellt NTFS erst alles mit Nullen
      if (process.platform === 'win32' && j.size > 64 * 1048576 && j.parts.length > 1) await new Promise(r => execFile('fsutil', ['sparse', 'setflag', j.path], { windowsHide: true, timeout: 5000 }, () => r()));
    }
    return await fsp.open(j.path, 'r+');
  }
  async finishOut(j) {
    let f = j.path.endsWith(PART_EXT) ? j.path.slice(0, -PART_EXT.length) : j.path;
    if (fs.existsSync(f) && f !== j.path) f = this.unique(path.dirname(f), path.basename(f, path.extname(f)), path.extname(f));
    if (f !== j.path) {
      for (let i = 0; ; i++) { try { await fsp.rename(j.path, f); break; } catch (e) { if (i >= 8) throw e; await sleep(250); } } // Virenscanner haelt die Datei kurz fest
    }
    j.path = f; j.uri = f;
    if (j.kind === 'file') mark(f, j.url);
  }
  deleteTemp(j) { try { fs.rmSync(this.tmp(j), { recursive: true, force: true, maxRetries: 3 }); } catch (e) {} }
  deleteOutput(j) {
    const del = f => { try { if (f) fs.rmSync(f, { force: true, maxRetries: 3 }); } catch (e) {} };
    if (j.outs.length) { for (const o of j.outs) { del(o.f); try { fs.rmdirSync(path.dirname(o.f)); } catch (e) {} } return; }
    del(j.path);
  }

  // ---------------- Torrent-Dateien ----------------
  files(id) {
    const j = this.find(id); if (!j) return { files: [] };
    const fp = j.rt.fprog;
    return { state: j.state, magnet: /^magnet:/.test(j.url) ? j.url : '', files: j.tfiles.map((f, i) => ({ i, p: f.p, s: f.s, on: f.on !== false, d: fp && fp[i] != null ? fp[i] : -1, pad: f.pad })).filter(f => !f.pad) };
  }
  setFiles(id, sel) {
    const j = this.find(id); if (!j) throw new Error('Nicht gefunden');
    if (j.state === 'done' || j.state === 'merge') throw new Error('Der Torrent ist schon fertig.');
    const on = j.tfiles.filter((f, i) => !f.pad && sel.includes(i)); if (!on.length) throw new Error('Wähle mindestens eine Datei.');
    j.tfiles.forEach((f, i) => { if (!f.pad) f.on = sel.includes(i); });
    j.size = on.reduce((s, f) => s + f.s, 0); if (this.o.torrents) this.o.torrents.apply(j); this.changed(j);
  }
  /** Fertigen Torrent an den richtigen Platz schieben: eine Datei in ihren Ordner, mehrere in einen eigenen. */
  async exportTorrent(j, base) {
    const want = j.tfiles.filter(f => !f.pad && f.on !== false), done = new Set(j.outs.map(o => o.r));
    j.state = 'merge'; j.rt.phase = 'save'; this.changed(j);
    const multi = want.length > 1 || (want[0] && /[\\/]/.test(want[0].p));
    for (const w of want) {
      if (done.has(w.p)) continue;
      const src = path.join(base, w.p); if (!fs.existsSync(src)) continue;
      const seg = w.p.split(/[\\/]/).map(s => s === '..' || s === '.' ? '' : s).filter(Boolean), name = cleanFile(seg.pop());
      const mime = net.mimeOf(path.extname(name).slice(1)), kind = multi ? 'file' : kindOf(mime);
      const dir = path.join(this.o.dirFor(kind, j.sub), ...(multi ? (seg.length ? seg.map(s => clean(s) || 'Ordner') : [clean(j.tname) || 'Torrent']) : []));
      fs.mkdirSync(dir, { recursive: true });
      const e = path.extname(name), f = this.unique(dir, name.slice(0, name.length - e.length), e), s = fs.statSync(src).size;
      await this.move(src, f); mark(f, j.url);
      j.outs.push({ r: w.p, u: f, f, s, m: mime }); this.changed(j);
    }
    if (!j.outs.length) throw new Error('Keine Datei zum Speichern gefunden.');
    const big = j.outs.slice().sort((a, b) => b.s - a.s)[0], sum = j.outs.reduce((s, o) => s + o.s, 0);
    j.uri = big.f; j.mime = big.m; j.size = j.tdone = j.rt.live = sum; j.kind = multi ? 'file' : kindOf(big.m);
    j.path = multi ? path.join(this.o.dirFor('file', j.sub), ...(want[0].p.split(/[\\/]/).slice(0, -1).slice(0, 1).map(clean))) : big.f;
    j.note = multi ? j.outs.length + ' Dateien' : '';
    this.deleteTemp(j);
  }

  close() { clearInterval(this.timer); clearInterval(this.timer2); for (const j of this.jobs) if (j.rt.running && j.state === 'run') { this.halt(j, 'wait'); j.state = 'run'; } this.save(true); }
}

/** "Aus dem Internet"-Kennzeichen setzen, damit Windows (SmartScreen, Defender) die Datei prueft. */
function mark(f, url) {
  if (process.platform !== 'win32') return;
  let host = ''; try { host = new URL(url).origin; } catch (e) {}
  try { fs.writeFileSync(f + ':Zone.Identifier', '[ZoneTransfer]\r\nZoneId=3\r\n' + (/^https?:/.test(host) ? 'HostUrl=' + host + '\r\n' : '')); } catch (e) {}
}

module.exports = { Engine, Stop, clean, cleanFile, kindOf, magnetHash, magnetName, pickMaster, parseMedia, split, mark, PART_EXT };
