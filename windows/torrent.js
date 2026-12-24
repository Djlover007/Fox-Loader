'use strict';
// Torrents fuer Windows (Magnet-Links und .torrent-Dateien) mit WebTorrent.
// Nach dem Laden wird nicht weiter geteilt, genau wie auf dem Handy.
const fs = require('fs');
const path = require('path');
const { Stop, clean, kindOf } = require('./engine');
const net = require('./net');
const sleep = ms => new Promise(r => setTimeout(r, ms));

class Torrents {
  constructor(o) { this.o = o || {}; this.client = null; this.users = 0; this.rate = 0; this.live = new Map(); }

  start() {
    if (!this.client) {
      const { WebTorrent } = require(this.o.lib || './app/torrent-lib.js');
      this.client = new WebTorrent(Object.assign({ utp: false, natUpnp: false, natPmp: false, maxConns: 80, lsd: true }, this.o.opts || {}));
      this.client.on('error', () => {}); // Fehler einzelner Torrents kommen am Torrent selbst an
      if (this.rate) this.client.throttleDownload(this.rate);
    }
    this.users++; clearTimeout(this.off);
    return this.client;
  }
  stop() {
    this.users = Math.max(0, this.users - 1);
    if (this.users) return;
    this.off = setTimeout(() => { if (!this.users && this.client) { const c = this.client; this.client = null; try { c.destroy(() => {}); } catch (e) {} } }, 20000);
  }
  limit(r) { this.rate = r || 0; if (this.client) this.client.throttleDownload(this.rate || -1); }

  /** Geaenderte Dateiauswahl an den laufenden Torrent geben. */
  apply(j) {
    const t = this.live.get(j.id); if (!t || !t.files || !t.files.length || t.destroyed) return;
    try { t.deselect(0, t.pieces.length - 1); } catch (e) {}
    t.files.forEach((f, i) => { if (this.wanted(j, i)) f.select(1); });
  }
  wanted(j, i) { const f = j.tfiles[i]; return !!f && !f.pad && f.on !== false; }

  onMeta(eng, j, t) {
    const had = j.tfiles.length === t.files.length;
    j.tfiles = t.files.map((f, i) => {
      const pad = /(^|[\\/])(\.pad[\\/]|_____padding_file_)/.test(f.path);
      return { p: f.path.replace(/\\/g, '/'), s: f.length, on: pad ? false : had ? j.tfiles[i].on !== false : true, pad: pad || undefined };
    });
    j.tname = t.name || ''; j.ih = t.infoHash || j.ih;
    const real = j.tfiles.filter(f => !f.pad);
    if (real.length === 1 && !/\//.test(real[0].p)) {
      const e = path.extname(real[0].p); j.name = clean(real[0].p.slice(0, real[0].p.length - e.length)); j.ext = e.slice(1).toLowerCase(); j.mime = net.mimeOf(j.ext); j.kind = kindOf(j.mime);
    } else { j.name = clean(t.name) || 'Torrent'; j.ext = ''; j.kind = 'file'; }
    j.size = real.filter(f => f.on !== false).reduce((s, f) => s + f.s, 0);
    eng.changed(j);
  }

  async run(eng, j) {
    const dir = eng.tmp(j), data = path.join(dir, 'data'), meta = path.join(dir, 'meta.torrent');
    fs.mkdirSync(data, { recursive: true });
    if (!fs.existsSync(meta) && /^https?:/i.test(j.url)) {
      j.rt.phase = 'file'; eng.sendJob(j);
      await eng.fetchWhole(j, j.url, meta); j.rt.live = 0;
      const b = fs.readFileSync(meta); if (b[0] !== 0x64) { fs.unlinkSync(meta); throw new Error('Das ist keine Torrent-Datei.'); }
    }
    const src = fs.existsSync(meta) ? fs.readFileSync(meta) : j.url;
    if (!src) throw new Error('Keine Torrent-Daten gefunden.');
    j.rt.phase = 'meta';
    const c = this.start(); let t = null, fail = null;
    try {
      t = c.add(src, { path: data, deselect: true, strategy: 'rarest', destroyStoreOnDestroy: false });
      this.live.set(j.id, t);
      t.on('error', e => { fail = e; });
      t.on('metadata', () => {
        try {
          if (!fs.existsSync(meta) && t.torrentFile) fs.writeFileSync(meta, Buffer.from(t.torrentFile));
          j.rt.phase = 'check'; this.onMeta(eng, j, t); this.apply(j);
        } catch (e) { fail = e; }
      });
      t.on('ready', () => { if (j.rt.phase !== 'save') j.rt.phase = 'dl'; this.apply(j); });
      for (const p of this.o.peers || []) t.on('infoHash', () => t.addPeer(p));
      let lastPeer = Date.now();
      for (;;) {
        if (j.rt.stop) throw new Stop();
        if (fail) {
          const m = String(fail.message || fail);
          throw new Error(/duplicate/i.test(m) ? 'Dieser Torrent läuft schon.' : /Invalid torrent|parse/i.test(m) ? 'Der Torrent ist ungültig.' : /ENOSPC/.test(m) ? 'Die Festplatte ist voll.' : 'Torrent-Fehler: ' + m.slice(0, 120));
        }
        if (t.numPeers > 0) lastPeer = Date.now();
        j.rt.peers = t.numPeers; j.rt.seeds = t.wires.filter(w => w.isSeeder).length;
        j.rt.down = t.downloadSpeed || 0; j.rt.up = t.uploadSpeed || 0;
        j.note = Date.now() - lastPeer > 120000 ? 'Keine Quellen gefunden – vielleicht teilt gerade niemand diesen Torrent.' : '';
        if (t.ready && j.tfiles.length) {
          j.rt.fprog = t.files.map(f => f.downloaded);
          const w = t.files.filter((f, i) => this.wanted(j, i));
          j.rt.live = j.tdone = w.reduce((s, f) => s + f.downloaded, 0); eng.dirty = true;
          if (w.length && w.every(f => f.done || f.length === 0)) break;
        }
        for (let i = 0; i < 4 && !j.rt.stop; i++) await sleep(250);
      }
      this.live.delete(j.id);
      await new Promise(r => t.destroy({ destroyStore: false }, () => r())); t = null;
      j.rt.peers = j.rt.seeds = j.rt.up = j.rt.down = 0;
      await eng.exportTorrent(j, data);
    } finally {
      this.live.delete(j.id);
      if (t && !t.destroyed) await new Promise(r => { const k = setTimeout(r, 4000); t.destroy({ destroyStore: false }, () => { clearTimeout(k); r(); }); });
      this.stop();
    }
  }
}
module.exports = { Torrents };
