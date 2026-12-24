'use strict';
// Selbsttest der fertigen Windows-App (laeuft beim Bauen auf einem echten Windows):
// startet einen kleinen Testserver auf diesem Rechner und probiert alle wichtigen Teile durch.
const http = require('http');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { spawnSync } = require('child_process');
const { session } = require('electron');
const sleep = ms => new Promise(r => setTimeout(r, ms));

module.exports = async function (x) {
  const res = [], t0 = Date.now(), shots = process.env.FOX_SHOTS || ''; let bad = 0;
  const ok = (n, c, d) => { res.push((c ? 'ok    ' : 'FEHLT ') + n + (d !== undefined && d !== '' ? '  | ' + String(d).slice(0, 220) : '')); if (!c) bad++; if (process.env.FOX_LIVE) console.log(res[res.length - 1]); };
  const end = () => { res.push((bad ? bad + ' FEHLER' : 'ALLES GUT') + ' nach ' + Math.round((Date.now() - t0) / 1000) + ' s'); fs.writeFileSync(x.out, JSON.stringify(res, null, 1)); x.app.exit(bad ? 1 : 0); };
  const kill = setTimeout(() => { ok('Zeit', false, 'abgelaufen'); end(); }, process.env.FOX_EXTRA ? 900000 : 170000);
  const shot = async (n, wc) => { if (!shots) return; try { const im = await wc.capturePage(); fs.writeFileSync(path.join(shots, n + '.png'), im.toPNG()); } catch (e) { console.log('shot', n, e.message); } };
  const until = async (f, ms, step) => { const e = Date.now() + (ms || 20000); for (;;) { let v = null; try { v = await f(); } catch (er) { v = null; } if (v) return v; if (Date.now() > e) return null; await sleep(step || 100); } };
  try {
    // ---- Testdaten ----
    const M = path.join(x.app.getPath('userData'), 'media'); fs.mkdirSync(M, { recursive: true });
    const ff = a => { const r = spawnSync(x.FFMPEG, ['-hide_banner', '-loglevel', 'error', '-y'].concat(a), { cwd: M, windowsHide: true }); return r.error ? String(r.error) : r.status === 0 ? '' : String(r.stderr).slice(0, 300) || 'Code ' + r.status; };
    let e1 = ff(['-f', 'lavfi', '-i', 'testsrc2=size=640x360:rate=25:duration=12', '-f', 'lavfi', '-i', 'sine=frequency=330:duration=12', '-c:v', 'libx264', '-preset', 'ultrafast', '-pix_fmt', 'yuv420p', '-g', '50', '-c:a', 'aac', '-b:a', '96k', '-movflags', '+faststart', 'full.mp4']);
    ok('ffmpeg startet', !e1, e1);
    e1 = ff(['-i', 'full.mp4', '-map', '0:v', '-c', 'copy', 'v.mp4', '-map', '0:a', '-c', 'copy', 'a.m4a']) || ff(['-i', 'full.mp4', '-map', '0:v', '-c', 'copy', '-f', 'hls', '-hls_time', '2', '-hls_list_size', '0', 'v.m3u8', '-map', '0:a', '-c', 'copy', '-f', 'hls', '-hls_time', '2', '-hls_list_size', '0', 'a.m3u8']) || ff(['-i', 'full.mp4', '-frames:v', '1', '-s', '320x320', 'cover.jpg']);
    ok('Testvideos', !e1, e1);
    fs.writeFileSync(path.join(M, 'master.m3u8'), '#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Deutsch",DEFAULT=YES,AUTOSELECT=YES,URI="a.m3u8"\n#EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=640x360,CODECS="avc1.42c01e,mp4a.40.2",AUDIO="aud"\nv.m3u8\n');
    const gen = (pos, len) => { const b = Buffer.allocUnsafe(len); for (let i = 0; i < len; i++) { const p = pos + i; b[i] = (p * 31 + (p >> 8) * 7 + (p >> 16) * 13) & 255; } return b; };
    const sha = n => { const h = crypto.createHash('sha256'); for (let p = 0; p < n; p += 1 << 20) h.update(gen(p, Math.min(1 << 20, n - p))); return h.digest('hex'); }, shaF = f => crypto.createHash('sha256').update(fs.readFileSync(f)).digest('hex');
    const hits = []; let tok = 'alt';
    const TYPE = { '.m3u8': 'application/vnd.apple.mpegurl', '.ts': 'video/mp2t', '.mp4': 'video/mp4', '.m4a': 'audio/mp4', '.jpg': 'image/jpeg' };
    const srv = http.createServer(async (q, r) => {
      r.setMaxListeners(0); const u = new URL(q.url, 'http://x'), p = u.pathname; hits.push({ m: q.method, u: q.url, h: q.headers });
      const html = b => { r.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' }); r.end('<!doctype html><html><head><title>Fuchs Testseite</title></head><body>' + b + '</body></html>'); };
      if (p === '/seite') return html('<h1>Testseite</h1><video id="v" src="/full.mp4" width="320" muted></video><iframe src="http://localhost:' + srv.address().port + '/rahmen"></iframe><a id="dl" href="/paket.zip?size=300000&name=1">Datei</a> <a id="mg" href="magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=Test">Magnet</a> <a id="pop" target="_blank" href="http://localhost:' + srv.address().port + '/neu">Neu</a><img src="http://doubleclick.net/ad.gif"><script>fetch("/strom").catch(function(){});</script>');
      if (p === '/rahmen') return html('<video src="/clip.webm?im=rahmen"></video>');
      if (p === '/neu') return html('neu');
      if (p === '/strom') { r.writeHead(200, { 'Content-Type': 'application/x-mpegURL' }); return r.end('#EXTM3U\n'); }
      if (p === '/profil') return html('<script type="application/json">{"foxdaten":{"aus":"skript"}}</script><script>fetch("/daten").then(function(r){return r.json();}).then(function(j){document.title="da "+j.foxdaten.n;});</script>');
      if (p === '/daten') { r.writeHead(200, { 'Content-Type': 'application/json' }); return r.end('{"foxdaten":{"n":7}}'); }
      if (p === '/robots.txt') { r.writeHead(200, { 'Content-Type': 'text/plain', 'Set-Cookie': 'csrftoken=abc123; Path=/' }); return r.end('ok'); }
      if (p === '/echo') { let b = ''; q.on('data', d => { b += d; }); q.on('end', () => { r.writeHead(200, { 'Content-Type': 'application/json', 'Set-Cookie': ['eins=1; Path=/', 'zwei=2; Path=/; HttpOnly'] }); r.end(JSON.stringify({ m: q.method, h: q.headers, b })); }); return; }
      if (p === '/datei' || p === '/paket.zip') {
        const size = +u.searchParams.get('size'), slow = +u.searchParams.get('slow') || 0; if (u.searchParams.get('tok') && u.searchParams.get('tok') !== tok) { r.writeHead(403); return r.end(); }
        const m = /bytes=(\d+)-(\d*)/.exec(q.headers.range || ''), a = m ? +m[1] : 0, b = m && m[2] ? Math.min(+m[2], size - 1) : size - 1, h = { 'Content-Type': 'application/zip', 'Content-Length': b - a + 1, 'Accept-Ranges': 'bytes' };
        if (m) h['Content-Range'] = 'bytes ' + a + '-' + b + '/' + size; if (u.searchParams.get('name')) h['Content-Disposition'] = "attachment; filename*=UTF-8''Gr%C3%BC%C3%9Fe%20Paket.zip";
        r.writeHead(m ? 206 : 200, h); let pos = a, dead = false; r.on('close', () => { dead = true; });
        while (pos <= b && !dead) { const n = Math.min(65536, b - pos + 1); if (!r.write(gen(pos, n))) await new Promise(z => { r.once('drain', z); r.once('close', z); }); pos += n; if (slow) await sleep(slow); }
        return r.end();
      }
      const f = path.join(M, p); if (!f.startsWith(M) || !fs.existsSync(f) || !fs.statSync(f).isFile()) { r.writeHead(404); return r.end(); }
      if (u.searchParams.get('ref') && q.headers.referer !== u.searchParams.get('ref')) { r.writeHead(403); return r.end(); }
      const size = fs.statSync(f).size, m = /bytes=(\d+)-(\d*)/.exec(q.headers.range || ''), a = m ? +m[1] : 0, b = m && m[2] ? Math.min(+m[2], size - 1) : size - 1;
      r.writeHead(m ? 206 : 200, Object.assign({ 'Content-Type': TYPE[path.extname(f)] || 'application/octet-stream', 'Content-Length': b - a + 1, 'Accept-Ranges': 'bytes' }, m ? { 'Content-Range': 'bytes ' + a + '-' + b + '/' + size } : {}));
      fs.createReadStream(f, { start: a, end: b }).pipe(r);
    });
    await new Promise(r => srv.listen(0, '127.0.0.1', r)); const B = 'http://127.0.0.1:' + srv.address().port;

    // ---- Oberflaeche ----
    const errs = []; x.win.webContents.on('console-message', e => { if (e.level === 'error' && !/fonts\.g|net::ERR|Failed to load resource|api\.github/.test(e.message)) errs.push(e.message + ' @' + e.lineNumber); });
    const ui = js => x.win.webContents.executeJavaScript(js, true);
    ok('Oberflaeche geladen', await until(() => ui('!!document.querySelector("#url")&&document.documentElement.classList.contains("win")'), 20000));
    await sleep(1300); await shot('ui-laden', x.win.webContents);
    const gr = await ui('Capacitor.Plugins.Loader.get({url:' + JSON.stringify(B + '/echo') + ',method:"POST",body:"hallo ü",headers:{"X-Fox":"1","User-Agent":"Fuchs"}})'), gj = JSON.parse(gr.body);
    ok('Abruf mit eigenen Kopfzeilen', gr.status === 200 && gj.b === 'hallo ü' && gj.h['x-fox'] === '1' && gj.h['user-agent'] === 'Fuchs' && gr.cookies === 'eins=1; zwei=2', gr.cookies);
    const im = await ui('Capacitor.Plugins.Loader.image({url:' + JSON.stringify(B + '/cover.jpg') + '})'); ok('Bild als Daten', /^data:image\/jpeg;base64,/.test(im.data));
    ok('Fehler kommen an', /Keine Verbindung/.test(await ui('Capacitor.Plugins.Loader.get({url:"http://127.0.0.1:9/"}).then(function(){return "?";},function(e){return e.message;})')));

    // ---- Downloads ----
    const fin = new Map(); x.engine.on('job', q => { const y = x.engine.find(q.id); if (y && y.state === 'done') fin.set(q.id, Object.assign({}, y)); });
    const wait = (id, want, ms) => until(() => { const j = fin.get(id) || x.engine.find(id); return j && [].concat(want).includes(j.state) ? j : null; }, ms || 60000), info = f => String(spawnSync(x.FFMPEG, ['-hide_banner', '-i', f], { windowsHide: true }).stderr);
    const add = s => x.api.dmAdd(s).then(r => r.id), size = 24 * 1048576 + 77, H = sha(size);
    let id = await add({ url: B + '/datei?size=' + size + '&name=1', parts: 8 }), j = await wait(id, ['done', 'error']);
    ok('Datei in 8 Teilen', j && j.state === 'done' && shaF(j.path) === H && /Grüße Paket\.zip$/.test(j.path), j ? j.error || path.basename(j.path) : 'Zeit');
    id = await add({ url: B + '/datei?tok=alt&slow=12&size=' + size, name: 'Pause', ext: 'zip', parts: 4 }); await sleep(900); x.engine.pause(id); j = await wait(id, 'pause'); const b1 = x.engine.doneBytes(j); hits.length = 0; tok = 'neu'; x.engine.resume(id); j = await wait(id, ['done', 'error']);
    ok('Link laeuft ab', b1 > 0 && j.state === 'error' && j.code === 403, j.error); x.engine.update(id, { url: B + '/datei?tok=neu&size=' + size }); j = await wait(id, ['done', 'error']);
    ok('Pause, neue Adresse, weiter', j.state === 'done' && shaF(j.path) === H && !hits.some(h => /^bytes=0-8/.test(h.h.range || '') && /tok=neu/.test(h.u)), j.error || Math.round(b1 / 1048576) + ' MB behalten');
    id = await add({ type: 'hls', url: B + '/master.m3u8', name: 'Strom', kind: 'video' }); j = await wait(id, ['done', 'error']); let inf = j.state === 'done' ? info(j.path) : '';
    ok('Stream mit getrenntem Ton', /Video: h264/.test(inf) && /Audio: aac/.test(inf) && /Duration: 00:00:1[12]/.test(inf), j.error || path.basename(j.path));
    id = await add({ type: 'mux', url: B + '/v.mp4', audio: B + '/a.m4a', name: 'Bild und Ton', ext: 'mp4', kind: 'video' }); j = await wait(id, ['done', 'error']); inf = j.state === 'done' ? info(j.path) : ''; ok('Bild und Ton zusammen', /Video:/.test(inf) && /Audio:/.test(inf), j.error);
    id = await add({ url: B + '/a.m4a', name: 'Lied', ext: 'm4a', kind: 'audio', conv: 'mp3', tags: { title: 'Fuchslied Ä', artist: 'Mr.Fox' }, cover: B + '/cover.jpg' }); j = await wait(id, ['done', 'error']); inf = j.state === 'done' ? info(j.path) : ''; ok('MP3 mit Titel und Cover', /Audio: mp3/.test(inf) && /mjpeg/.test(inf) && /Mr\.Fox/.test(inf), j.error || path.basename(j.path));
    ok('Fertige in der Liste', await until(() => ui('hist.length>=5'), 5000) && await until(() => !x.engine.jobs.length, 5000), 'noch im Manager: ' + x.engine.jobs.length);

    // ---- Ganzer Ablauf in der Oberflaeche: Beitrag laden, Adresse laeuft mittendrin ab, frische holen, weiter ----
    const get0 = x.api.get, S2 = 96 * 1048576 + 5, H2 = sha(S2); let ver = 0;
    x.api.get = async a => {
      if (!/tweet-result/.test(a.url)) return get0(a);
      tok = 't' + (++ver);
      return { status: 200, url: a.url, type: 'application/json', cookies: '', length: -1, body: JSON.stringify({ __typename: 'Tweet', text: 'Fuchs im Schnee', user: { name: 'Fuchs', screen_name: 'fuchs' }, mediaDetails: [{ type: 'video', media_url_https: B + '/cover.jpg', video_info: { duration_millis: 12000, variants: [{ bitrate: 1, content_type: 'video/mp4', url: B + '/datei?tok=' + tok + '&slow=6&size=' + S2 + '&e=/1280x720/.mp4' }] } }] }) };
    };
    hits.length = 0; await ui('go("load");lookup("https://x.com/fuchs/status/123456789");0'); await until(() => ui('!!(cur&&cur.tw&&cur.tw.media.length)'), 8000); await sleep(300); await shot('ui-beitrag', x.win.webContents);
    await ui('dl(0);0'); const vor = await until(() => { const q = x.engine.jobs[0], n = q ? x.engine.doneBytes(q) : 0; return n > 8e6 ? n : 0; }, 9000, 10) || 0; tok = 'weg'; await shot('ui-laedt', x.win.webContents);
    const fertig = await until(() => ui('isDone("x:123456789-0")'), 40000), fj = Array.from(fin.values()).pop();
    ok('Abgelaufener Link: frische Adresse, weiter', fertig && ver >= 2 && vor > 0 && shaF(fj.path) === H2 && !hits.some(h => /tok=t2/.test(h.u) && /^bytes=0-8/.test(h.h.range || '')), ver + ' Abfragen, ' + Math.round(vor / 1048576) + ' MB vorher'); x.api.get = get0;
    ok('Karte zeigt Gespeichert', await until(() => ui('/Gespeichert/.test(document.querySelector("#main").textContent)'), 4000));

    // ---- Datei schreiben ----
    await x.api.fileOpen({ id: 'w', name: 'Text: mit/Zeichen', kind: 'file', ext: 'srt' }); await x.api.fileWrite({ id: 'w', data: Buffer.from('Hallo').toString('base64') }); const w = await x.api.fileClose({ id: 'w' }); ok('Datei schreiben', fs.readFileSync(w.uri, 'utf8') === 'Hallo' && /Text mit Zeichen\.srt$/.test(w.uri), w.file);

    // ---- Torrent ----
    const { WebTorrent } = require('./app/torrent-lib.js'), seed = new WebTorrent({ dht: false, lsd: false, tracker: false, utp: false, natUpnp: false, natPmp: false }); seed.on('error', () => {});
    const sd = path.join(M, 'Fuchs Paket'); fs.mkdirSync(sd, { recursive: true }); fs.writeFileSync(path.join(sd, 'gross.bin'), gen(0, 5000000)); fs.writeFileSync(path.join(sd, 'lies.txt'), 'Hallo');
    const tb = await new Promise(r => seed.seed(sd, { announceList: [] }, t => r(Buffer.from(t.torrentFile)))); Object.assign(x.torrents.o, { peers: ['127.0.0.1:' + seed.torrentPort], opts: { dht: false, lsd: false, tracker: false } });
    id = await add({ type: 'torrent', b64: tb.toString('base64'), name: 'Paket' }); j = await wait(id, ['done', 'error'], 40000); ok('Torrent', j && j.state === 'done' && j.outs.length === 2 && shaF(j.outs.find(o => /gross/.test(o.f)).f) === crypto.createHash('sha256').update(gen(0, 5000000)).digest('hex'), j ? j.error || j.outs.length + ' Dateien' : 'Zeit'); seed.destroy(() => {});

    // ---- unsichtbare Seiten ----
    const sp = await x.web.scanPage({ url: B + '/seite', wait: 1500 }); ok('Seite durchsuchen', /Testseite/.test(sp.title) && sp.videos.some(v => /full\.mp4/.test(v)) && sp.net.some(n => /im=rahmen/.test(n.url)) && /<h1>/.test(sp.html), sp.videos && sp.videos.length + ' Videos');
    await ui('window.__g=[];Capacitor.Plugins.Loader.addListener("grab",function(e){__g.push(e.text);});0'); x.web.grabStart({ url: B + '/profil', match: '"foxdaten"' });
    ok('Seite mitlesen', await until(() => ui('__g.some(function(t){return /"n":7/.test(t);})&&__g.some(function(t){return /skript/.test(t);})'), 15000)); x.web.grabStop();
    const wf = await x.web.webFetch({ origin: B, url: B + '/echo', method: 'POST', body: 'x=1', headers: { 'X-Test': 'a' } }), wj = JSON.parse(wf.body || '{}'); ok('Abruf aus der Seite', wf.status === 200 && wj.h['x-test'] === 'a' && wj.h['x-csrftoken'] === 'abc123' && wj.b === 'x=1', wf.body.slice(0, 80)); x.web.fetchStop();
    await x.web.ses.cookies.set({ url: 'https://x.com', name: 'auth_token', value: 't', domain: '.x.com', secure: true, httpOnly: true }); const l1 = await x.web.logins(), lo = await x.web.logout('x'); ok('Anmeldung erkennen und abmelden', l1.x && !l1.instagram && lo.ok);

    // ---- Browser ----
    await x.web.ses.cookies.set({ url: B, name: 'sitzung', value: 'ja' }); hits.length = 0;
    x.browser.open({ url: B + '/seite', marks: [{ t: 'Fuchs', u: 'https://example.com/' }] }); const bt = await until(() => x.browser.active && x.browser.active.media.size >= 3 ? x.browser.active : null, 15000);
    const ml = x.browser.active ? Array.from(x.browser.active.media.values()) : []; ok('Browser findet Videos', !!bt && ml.some(m => /full\.mp4/.test(m.url)) && ml.some(m => /im=rahmen/.test(m.url)) && ml.some(m => m.hls && /strom/.test(m.url)), ml.map(m => m.url.replace(B, '')).join(' '));
    ok('Werbeblocker', x.browser.active.ads >= 1, x.browser.active.ads); await sleep(400); await shot('browser-leiste', x.browser.win.webContents); await shot('browser-seite', x.browser.active.wc);
    const wc = x.browser.active.wc, n0 = x.engine.seq; await wc.executeJavaScript('document.getElementById("dl").click()', true); const dj = await until(() => { const l = x.engine.jobs.find(q => /paket\.zip/.test(q.url)); return x.engine.seq > n0 && (!l || l.state === 'done' || l.state === 'error') ? l || { state: 'done' } : null; }, 15000);
    const dh = hits.filter(h => /paket\.zip/.test(h.u)).pop(); ok('Datei aus dem Browser', !!dj && dj.state === 'done' && dh && /sitzung=ja/.test(dh.h.cookie || '') && /\/seite/.test(dh.h.referer || ''), dj ? dj.error || (dh && dh.h.cookie) : 'Zeit');
    await wc.executeJavaScript('document.getElementById("mg").click()', true); ok('Magnet-Link', await until(() => x.engine.jobs.some(q => q.type === 'torrent' && q.ih === '0123456789abcdef0123456789abcdef01234567'), 6000)); x.engine.jobs.filter(q => q.type === 'torrent').forEach(q => x.engine.cancel(q.id));
    const tn = x.browser.tabs.length; await wc.executeJavaScript('document.getElementById("pop").click()', true); await sleep(500); const inf1 = x.browser.info; if (inf1 && inf1.fn) inf1.fn(); ok('Pop-up erst nach Klick', tn === x.browser.tabs.length - 1 && inf1 && /Pop-up/.test(inf1.text), inf1 && inf1.text);
    x.browser.add('fox://start/'); await sleep(500); const st = await x.browser.active.wc.executeJavaScript('document.querySelectorAll("a").length').catch(() => 0); ok('Startseite', st > 8, st); await shot('browser-start', x.browser.active.wc); x.browser.close(x.browser.active.id);
    x.browser.pick(x.browser.tabs[0].id); x.browser.go(B + '/neu'); await until(() => /\/neu$/.test(x.browser.active.url), 5000); x.browser.load(); ok('„Laden“ im Browser', await until(() => ui('document.querySelector("#url").value.indexOf("/neu")>0'), 5000)); x.browser.win.close(); await sleep(300); ok('Browser zu', !x.browser.alive);

    // ---- Vorschau ----
    const seite = 'https://seite.example/'; let geladen = -1; x.win.show(); const pv = x.api.preview({ start: 0, items: [{ url: B + '/v.mp4?ref=' + encodeURIComponent(seite), audio: B + '/a.m4a?ref=' + encodeURIComponent(seite), title: 'Eins', headers: { Referer: seite } }, { url: B + '/master.m3u8', hls: true, title: 'Zwei' }] });
    await ui('Capacitor.Plugins.Loader.addListener("previewDownload",function(e){window.__pd=e.index;});0'); const pe = js => x.player.view.webContents.executeJavaScript(js, true);
    const p1 = await until(() => pe('v.currentTime>0.6&&!a.paused&&Math.abs(a.currentTime-v.currentTime)<0.6&&v.videoWidth'), 20000); ok('Vorschau spielt Bild und Ton', p1 === 640, p1 || await pe('JSON.stringify([v.currentTime,a.currentTime,v.error&&v.error.message,document.getElementById("note").textContent])').catch(e => e.message)); await shot('vorschau', x.player.view.webContents);
    await pe('show(1);0'); const p2 = await until(() => pe('v.currentTime>0.4&&v.videoWidth'), 20000); ok('Vorschau spielt Stream', p2 === 640, p2 || await pe('document.getElementById("note").textContent').catch(e => e.message)); await pe('load();0'); geladen = await until(() => ui('window.__pd===1'), 4000); ok('„Laden“ in der Vorschau', geladen);
    await pe('P.send("close",I);0').catch(() => {}); const pr = await Promise.race([pv, sleep(4000)]); ok('Vorschau zu', pr && pr.action === 'close' && pr.index === 1);

    // ---- Ansichten ----
    for (const t of ['list', 'prof']) { await ui('go("' + t + '");0'); await sleep(300); await shot('ui-' + t, x.win.webContents); }
    await ui('settingsSheet();0'); await sleep(700); ok('Einstellungen', await ui('/Speicherort/.test(document.querySelector("#sheet").textContent)&&!/WLAN/.test(document.querySelector("#sheet").textContent)')); await shot('ui-einstellungen', x.win.webContents); await ui('closeSheet();go("load");0');
    x.toTray(true); await sleep(300); const tv = x.win.isVisible(), ti = !!x.tray; x.show(); await sleep(300); ok('Infobereich neben der Uhr', !tv && ti && x.win.isVisible() && !x.tray);
    ok('Keine Fehler in der Oberflaeche', !errs.length, errs.slice(0, 3).join(' || ')); ok('Version', /^\d+$/.test(x.api['upd-info']().versionCode), x.api['upd-info']().versionName);
    ok('Kein Rest im Zwischenspeicher', !fs.existsSync(path.join(x.app.getPath('userData'), 'temp')) || !fs.readdirSync(path.join(x.app.getPath('userData'), 'temp')).length);
    if (process.env.FOX_EXTRA) await require(process.env.FOX_EXTRA)({ x, ui, ok, until, sleep, shot, B, hits, M });
    srv.close();
  } catch (e) { ok('Ablauf', false, (e && e.stack) || e); }
  clearTimeout(kill); end();
};
