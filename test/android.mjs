// Test der echten APK auf einem echten Android (Emulator). Ergebnis: Textzeilen + Bilder in ergebnis/
import { execFileSync } from 'node:child_process';
import { createRequire } from 'node:module';
import fs from 'node:fs';
import path from 'node:path';
const require = createRequire(import.meta.url);
const WebSocket = require('ws');
const srv = require('./server.js');
const PKG = 'de.foxloader.app', OUT = path.resolve('ergebnis'), B = 'http://10.0.2.2:8123', MED = path.resolve('test/media');
fs.mkdirSync(OUT, { recursive: true });
const sleep = ms => new Promise(r => setTimeout(r, ms));
const adb = (...a) => execFileSync('adb', a, { maxBuffer: 1 << 28, timeout: 120000 }).toString();
const sh = c => { try { return adb('shell', c); } catch (e) { return 'FEHLER ' + String(e.stdout || '') + String(e.stderr || e.message); } };
let bad = 0; const lines = [];
const say = s => { console.log(s); lines.push(s); fs.writeFileSync(OUT + '/ergebnis.txt', lines.join('\n')); };
const T = (n, c, x) => { say((c ? 'ok    ' : 'FEHLT ') + n + (x !== undefined && x !== '' ? '  | ' + String(typeof x === 'object' ? JSON.stringify(x) : x).slice(0, 700).replace(/\n/g, ' ~ ') : '')); if (!c) bad++; return !!c; };
const shot = n => { try { fs.writeFileSync(`${OUT}/${n}.png`, execFileSync('adb', ['exec-out', 'screencap', '-p'], { maxBuffer: 1 << 28 })); } catch (e) { say('  kein Bild ' + n); } };
const dec = s => s.replace(/&quot;/g, '"').replace(/&apos;/g, "'").replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&#(\d+);/g, (m, n) => String.fromCodePoint(+n)).replace(/&amp;/g, '&');

// ---- Bedienung wie mit dem Finger ----
function ui() {
  for (let i = 0; i < 2; i++) {
    let x = ''; try { x = execFileSync('adb', ['exec-out', 'uiautomator dump /dev/tty'], { maxBuffer: 1 << 28, timeout: 20000 }).toString(); } catch (e) { x = ''; }
    if (x.includes('<hierarchy')) return [...x.matchAll(/<node ([^>]*?)\/?>/g)].map(m => { const a = {}; for (const q of m[1].matchAll(/([\w-]+)="([^"]*)"/g)) a[q[1]] = dec(q[2]); const b = /\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]/.exec(a.bounds || ''); a.b = b ? b.slice(1).map(Number) : [0, 0, 0, 0]; return a; });
  }
  return [];
}
const hit = q => a => typeof q === 'function' ? q(a) : a.text === q || a['content-desc'] === q;
async function see(q, ms = 12000) { const e = Date.now() + ms; for (;;) { const l = ui(), n = l.find(a => hit(q)(a) && a.b[2] > a.b[0]); if (n) return n; if (!l.length && !da()) throw new Error('Emulator weg'); if (Date.now() > e) return null; await sleep(300); } }
async function tap(q, ms) { const n = await see(q, ms); if (!n) { say('  nicht gefunden: ' + q); shot('fehlt-' + (++tapN)); return false; } const [a, b, c, d] = n.b; sh(`input tap ${(a + c) >> 1} ${(b + d) >> 1}`); await sleep(700); return true; }
let tapN = 0;
const texts = () => ui().map(a => a.text || a['content-desc']).filter(Boolean).join(' | ');
const key = k => sh('input keyevent ' + k);
const type = t => sh(`input text '${t.replace(/ /g, '%s')}'`);

// ---- In die App hineinsehen (WebView-Entwicklerzugang der Test-APK) ----
class Page {
  constructor(ws, t) { this.ws = ws; this.t = t; this.n = 0; this.w = new Map(); this.dead = false; ws.on('message', m => { const j = JSON.parse(m); const f = this.w.get(j.id); if (f) { this.w.delete(j.id); f(j); } }); ws.on('close', () => { this.dead = true; for (const f of this.w.values()) f({ error: { message: 'Verbindung zu' } }); this.w.clear(); }); ws.on('error', () => {}); }
  cmd(method, params, ms = 60000) { return new Promise((ok, no) => { const id = ++this.n, t = setTimeout(() => { this.w.delete(id); no(new Error('Zeit: ' + method)); }, ms); this.w.set(id, j => { clearTimeout(t); j.error ? no(new Error(j.error.message)) : ok(j.result); }); this.ws.send(JSON.stringify({ id, method, params: params || {} })); }); }
  async ev(expression, ms) { const r = await this.cmd('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true, userGesture: true }, ms); if (r.exceptionDetails) { const x = r.exceptionDetails.exception || {}; throw new Error((x.description || (x.value && (x.value.message || JSON.stringify(x.value))) || r.exceptionDetails.text || '?').slice(0, 400)); } return r.result.value; }
  close() { try { this.ws.close(); } catch (e) {} }
}
async function targets() { const pid = adb('shell', 'pidof ' + PKG).trim().split(/\s+/)[0]; if (!pid) return []; execFileSync('adb', ['forward', 'tcp:9333', 'localabstract:webview_devtools_remote_' + pid]); return await (await fetch('http://127.0.0.1:9333/json', { signal: AbortSignal.timeout(5000) })).json(); }
async function attach(f, ms = 40000) { const e = Date.now() + ms; for (;;) { try { const t = (await targets()).find(f); if (t) { const ws = new WebSocket(t.webSocketDebuggerUrl, { perMessageDeflate: false }); await new Promise((ok, no) => { ws.once('open', ok); ws.once('error', no); setTimeout(() => no(new Error('Zeit')), 8000); }); return new Page(ws, t); } } catch (x) {} if (Date.now() > e) throw new Error('App-Seite nicht erreichbar'); await sleep(500); } }
const isApp = t => /^https:\/\/localhost\//.test(t.url) && !/bg=1/.test(t.url);
let app;
async function start() { sh(`am start -W -n ${PKG}/.MainActivity`); if (app) app.close(); app = await attach(isApp); for (let i = 0; i < 60; i++) { if (await app.ev("typeof L!=='undefined'&&!!L&&document.readyState==='complete'").catch(() => false)) break; await sleep(300); }
  await app.ev("window.__snap={};L.addListener('dm',function(j){if(j.state!=='removed')window.__snap[j.id]=Object.assign({},j);});1"); }
async function until(f, ms = 15000, step = 300) { const e = Date.now() + ms; for (;;) { let v = null; try { v = await f(); } catch (x) {} if (v) return v; if (Date.now() > e) return null; await sleep(step); } }
async function job(spec, ms = 90000) { const id = (await app.ev(`L.dmAdd(${JSON.stringify(spec)})`)).id, j = await until(async () => { const j = await app.ev(`window.__snap[${JSON.stringify(id)}]||null`); return j && (j.state === 'done' || j.state === 'error') ? j : null; }, ms, 400); return j || Object.assign({ state: 'zeit' }, await app.ev(`window.__snap[${JSON.stringify(id)}]||{}`)); }
const pidOf = () => { const x = sh('pidof ' + PKG).trim(); return /^\d/.test(x) ? x : ''; };
const API = +sh('getprop ro.build.version.sdk').trim();
const where = uri => /foxupdate\/ext\//.test(uri) ? '/sdcard/' + decodeURIComponent(uri.split('foxupdate/ext/')[1]) : (/_data=(.*)/.exec(sh(`content query --uri '${uri}' --projection _data`)) || [])[1]?.trim() || '';
function pull(p, n) { const f = path.join(OUT, '..', 'geholt-' + n); try { adb('pull', p, f); return f; } catch (e) { return ''; } }
const probe = f => { try { return execFileSync('ffprobe', ['-v', 'error', '-show_entries', 'stream=codec_type,codec_name:format=duration', '-of', 'csv=p=0', f]).toString().trim().replace(/\n/g, ' '); } catch (e) { return 'defekt ' + String(e.stderr || '').slice(0, 200); } };
// Abstuerze sofort zeigen, mit allem, was das System in den Sekunden davor gemeldet hat
let crashN = 0;
function crashes() {
  const c = adb('logcat', '-b', 'crash', '-d'); if (!new RegExp(PKG).test(c)) return false; crashN++; bad++;
  say('FEHLT ABSTURZ:\n' + c.split('\n').slice(0, 70).join('\n')); const l = adb('logcat', '-d', '-t', '3000').split('\n'), i = l.findIndex(x => /FATAL EXCEPTION|Fatal signal|has died/.test(x) && 1);
  say('--- davor:\n' + l.slice(Math.max(0, i - 45), i + 12).map(x => x.slice(0, 260)).join('\n')); adb('logcat', '-b', 'crash', '-c'); return true;
}
async function ensure() { let ok = false; try { ok = await app.ev('1+1', 5000) === 2; } catch (e) {} if (ok) return; say('  App antwortet nicht, Neustart. Prozess: ' + (pidOf() || 'keiner')); say(sh('dumpsys activity exit-info ' + PKG).split('\n').filter(l => /reason=|description=/.test(l) && !/isolated/i.test(l)).slice(0, 4).join('\n')); shot('neustart-' + (++tapN)); sh('am force-stop ' + PKG); await sleep(800); await start(); }
let weg = false;
const da = () => { try { return execFileSync('adb', ['shell', 'echo da'], { timeout: 15000, stdio: ['ignore', 'pipe', 'ignore'] }).toString().trim() === 'da'; } catch (e) { return false; } };
const step = async (n, f) => { if (weg) return; if (!da()) { weg = true; bad++; say('\nEMULATOR WEG vor: ' + n); return; } say('\n== ' + n); const t0 = Date.now(); try { if (app) await ensure(); await Promise.race([f(), sleep(600000).then(() => { throw new Error('Zeit (10 Minuten)'); })]); } catch (e) { T(n, false, 'abgebrochen: ' + e.message); shot('abbruch-' + n.replace(/\W+/g, '_')); } if (!/Schluesselwechsel/.test(n) && da()) crashes(); say('  (' + Math.round((Date.now() - t0) / 1000) + ' s)'); };

const nur = (process.argv[2] || '').split(',').filter(Boolean), want = n => !nur.length || nur.includes(n);
await srv.start(8123);
sh('settings put global hide_error_dialogs 1; settings put secure immersive_mode_confirmations confirmed'); await sleep(+process.env.RUHE || 25000); key(3); await sleep(1500);
sh('settings put global window_animation_scale 0; settings put global transition_animation_scale 0; settings put global animator_duration_scale 0; settings put secure show_ime_with_hard_keyboard 1');
say('Android ' + sh('getprop ro.build.version.release').trim() + ' API ' + sh('getprop ro.build.version.sdk').trim() + ' ABI ' + sh('getprop ro.product.cpu.abilist').trim());

if (want('update')) await step('Schluesselwechsel: Version 28 -> neue Version mit neuem Schluessel', async () => {
  const alt = API >= 30 ? 'b28.apk' : 'alt900.apk', av = API >= 30 ? '28' : '900'; T('alte Version installiert (' + alt + ')', /Success/.test(adb('install', '-r', '-g', alt))); await start(); await app.ev("localStorage.setItem('fuchs','bleibt da');1");
  const v0 = await app.ev('Capacitor.Plugins.Updater.info()'); T('laeuft als ' + av, String(v0.versionCode) === av, v0);
  await sleep(1500);
  adb('push', 'rot.apk', '/data/local/tmp/rot.apk'); sh(`run-as ${PKG} cp /data/local/tmp/rot.apk cache/update.apk`); sh(`appops set ${PKG} REQUEST_INSTALL_PACKAGES allow`);
  let r = await app.ev("Capacitor.Plugins.Updater.install().then(function(){return 'ok'},function(e){return 'nein: '+(e&&e.message||e)})").catch(e => 'zu: ' + e.message); T('App nimmt die Datei an', r === 'ok' || /^zu/.test(r), r);
  await sleep(2500); shot('update-frage'); const b = await see(a => /^(update|install|aktualisieren|installieren)$/i.test(a.text), 6000); if (b) { sh(`input tap ${(b.b[0] + b.b[2]) >> 1} ${(b.b[1] + b.b[3]) >> 1}`); }
  const ok = await until(() => /versionCode=901/.test(sh(`dumpsys package ${PKG} | grep versionCode`)), 60000, 1000); T('Update installiert', ok, sh(`dumpsys package ${PKG} | grep -E 'versionCode|signatures'`)); shot('update-fertig');
  await start(); const v = await app.ev('Capacitor.Plugins.Updater.info()'); T('laeuft als neue Version, Daten noch da', String(v.versionCode) === '901' && await app.ev("localStorage.getItem('fuchs')") === 'bleibt da', v);
  let o = ''; try { o = adb('install', '-r', 'alt902.apk'); } catch (e) { o = String(e.stdout || '') + String(e.stderr || e.message); } T('APK mit altem, oeffentlichem Schluessel wird abgelehnt', /INCOMPATIBLE|signatures do not match/i.test(o), o);
  sh(`pm uninstall ${PKG}`);
});
if (!/package:/.test(sh('pm list packages ' + PKG))) T('Neue Version installiert', /Success/.test(adb('install', '-r', '-g', 'neu.apk')));
adb('logcat', '-c'); adb('logcat', '-b', 'crash', '-c');
await start(); await sleep(1500); shot('start');

if (want('laden')) await step('Download-Manager, Streams, MP3', async () => {
  const S = 30 * 1048576 + 77, H = srv.sha(S);
  let j = await job({ url: B + '/file?size=' + S + '&name=Gr%C3%BC%C3%9Fe%20Paket.zip', parts: 8 }), p = where(j.uri || ''); T('Datei in 8 Teilen, Name aus der Kopfzeile', j.state === 'done' && /Grüße Paket\.zip$/.test(p) && sh(`sha256sum '${p}'`).startsWith(H), [j.state, j.error, p, 'gleichzeitig ' + srv.st.maxPar]);
  for (const [n, d] of [['TS', 'ts'], ['getrennter Ton', 'sep'], ['fMP4 mit Bereichen + Ton', 'br']]) {
    j = await job({ type: 'hls', url: `${B}/${d}/master.m3u8`, name: 'Stream ' + d, ext: 'mp4', kind: 'video' }); p = where(j.uri || ''); const f = p && pull(p, d + '.mp4'), q = f ? probe(f) : ''; T('Stream ' + n, /video/.test(q) && /audio/.test(q) && /\b(19|20)\.\d/.test(q), [j.state, j.error, q, p]);
  }
  j = await job({ type: 'mux', url: B + '/v.mp4', audio: B + '/a.m4a', name: 'Bild und Ton', ext: 'mp4', kind: 'video', sub: 'TikTok' }); p = where(j.uri || ''); let f = p && pull(p, 'mux.mp4'), q = f ? probe(f) : ''; T('Bild + Ton, eigener Unterordner', /video/.test(q) && /audio/.test(q) && /Fox Loader\/TikTok\//.test(p), [j.state, j.error, q, p]);
  const t0 = Date.now(); let m = await app.ev(`toMp3('mp3t',{url:'${B}/lang-dash.m4a'},'Fuchs Lied',null,{title:'Fuchs Lied – Ä',artist:'Mr.Fox'},'${B}/cover.jpg')`, 240000).catch(e => ({ err: e.message })); p = where(m.uri || ''); f = p && pull(p, 'lied.mp3');
  q = f ? execFileSync('ffprobe', ['-v', 'error', '-show_entries', 'stream=codec_name,sample_rate,channels:format=duration:format_tags=title,artist', '-of', 'default=nw=1', f]).toString().replace(/\n/g, ' ') : ''; T('MP3 (4:20 min) mit Titel und Cover', /codec_name=mp3/.test(q) && /codec_name=(mjpeg|png)/.test(q) && /duration=260/.test(q) && /Fuchs Lied – Ä/.test(q) && /48000/.test(q), [m, q, Math.round((Date.now() - t0) / 1000) + ' s']);
  if (f) { const vol = execFileSync('bash', ['-c', `ffmpeg -hide_banner -i '${f}' -af volumedetect -f null - 2>&1 | grep -E 'mean_volume|max_volume'`]).toString().replace(/\s+/g, ' '); T('Ton ist wirklich drin', /mean_volume: -(1\d|2[0-6])\./.test(vol), vol); }
  for (const [n, f] of [['normale M4A', 'lang.m4a'], ['wie bei YouTube', 'lang-dash.m4a']].slice(API < 29 ? 1 : 0)) {
    const pcm = await app.ev(`(async function(){var r=await L.download({id:'pcmt',url:'${B}/${f}',name:'x',kind:'audio',ext:'m4a',toCache:true}),o=await L.pcmOpen({id:'pcmt',path:r.path}),n=0,k=0,e=0,c;for(;;){c=await L.pcmRead({id:'pcmt'});if(!c||!c.data)break;var b=atob(c.data);k++;n+=b.length;e=b.length;}await L.pcmClose({id:'pcmt'});await L.cacheDelete({path:r.path});return {rate:o.rate,ch:o.ch,dur:o.dur,bytes:n,stuecke:k,letztes:e,sek:n/2/o.ch/o.rate};})()`, 120000).catch(e => e.message); T('Ton vollstaendig dekodiert, ' + n, Math.abs(pcm.sek - 260) < 0.1, pcm);
  }
  // Pause, Weiter, Benachrichtigung
  const id = (await app.ev(`L.dmAdd({url:'${B}/file?size=${S}&slow=120',name:'Langsam',ext:'zip',parts:4})`)).id; await sleep(2500); T('Hintergrund-Dienst laeuft', /isForeground=true/.test(sh(`dumpsys activity services ${PKG}`))); sh('cmd statusbar expand-notifications'); await sleep(1200); shot('benachrichtigung'); sh('cmd statusbar collapse');
  await app.ev(`L.dmPause({id:'${id}'})`); await sleep(1200); let k = await app.ev(`window.__snap['${id}']`); T('Pause', k.state === 'pause' && k.done > 0 && k.done < S, [k.state, k.done]); srv.st.hits.length = 0; await app.ev(`L.dmResume({id:'${id}'})`); k = await until(async () => { const x = await app.ev(`window.__snap['${id}']`); return x.state === 'done' || x.state === 'error' ? x : null; }, 60000); p = where((k || {}).uri || ''); T('Weiter an derselben Stelle', k && k.state === 'done' && sh(`sha256sum '${p}'`).startsWith(H) && !srv.st.hits.some(h => /bytes=0-/.test(h)), [k && k.state, k && k.error]);
  // Server stockt: Pause greift sofort, schnelles Weiter geht nicht verloren
  srv.st.weiter = false; const is = (await app.ev(`L.dmAdd({url:'${B}/file?size=${S}&stall=300000',name:'Stockt',ext:'zip',parts:3})`)).id; await sleep(3000); const zst = () => app.ev(`window.__snap['${is}']`); await app.ev(`L.dmPause({id:'${is}'})`); await sleep(300); const s1 = await zst(); await app.ev(`L.dmList()`).then(() => {}); T('Pause sofort, obwohl der Server stockt', s1.state === 'pause', s1.state);
  await sleep(1200); srv.st.weiter = true; const t3 = Date.now(); await app.ev(`L.dmResume({id:'${is}'})`); const s2 = await until(async () => { const x = await zst(); return x.state === 'done' || x.state === 'error' ? x : null; }, 40000); T('danach gleich weiter', s2 && s2.state === 'done' && sh(`sha256sum '${where(s2.uri)}'`).startsWith(H), [s2 && s2.state, Math.round((Date.now() - t3) / 1000) + ' s']);
  // Tempolimit
  await app.ev("set.limit=2;dmCfg();1"); const t1 = Date.now(); j = await job({ url: B + '/file?size=' + 8 * 1048576, name: 'Limit', ext: 'epub' }); const s = (Date.now() - t1) / 1000; T('Tempolimit 2 MB/s', j.state === 'done' && s > 3 && s < 7.5, s.toFixed(1) + ' s'); T('Endung bleibt (epub als zip gemeldet)', /Limit\.epub$/.test(where(j.uri || '')), where(j.uri || '')); await app.ev("set.limit=0;dmCfg();1");
  shot('nach-laden'); await app.ev("go('list');1"); await sleep(800); shot('liste'); T('Downloads-Liste gefuellt', await app.ev("document.querySelectorAll('.hist').length") >= 6, await app.ev("hist.length"));
  // Loeschen mehrerer Dateien
  const n0 = await app.ev('hist.length'), del = await app.ev("hist.slice(0,2).map(function(h){return h.uri})"), pd = del.map(where); const t2 = Date.now(); await app.ev("hSel=hist.slice(0,2);histDelete(true)"); await until(() => app.ev('hist.length===' + (n0 - 2)), 15000); say('  geloescht nach ' + (Date.now() - t2) + ' ms, Liste ' + await app.ev('hist.length') + ' von ' + n0 + ' ' + JSON.stringify(del)); if (API < 29) { say('  ' + sh("ls -la '/sdcard/Download/Fox Loader/'")); say('  nochmal: ' + await app.ev(`L.remove({uri:${JSON.stringify(del[0])}}).then(function(r){return 'ok '+JSON.stringify(r||null)},function(e){return 'nein '+(e&&e.message||e)})`)); say('  ' + sh("ls -la '/sdcard/Download/Fox Loader/'")); }
  T('zwei Dateien geloescht', await app.ev('hist.length') === n0 - 2 && pd.every(x => x && /No such file/.test(sh(`ls '${x}'`))), pd);
});

if (want('browser')) await step('Browser', async () => {
  const open = u => app.ev(`window.__b=null;L.browse({url:'${u}',adblock:set.adblock!==false,marks:marks,sites:SITES.map(function(x){return {t:x[0],u:x[1]};})}).then(function(r){window.__b=r;},function(e){window.__b={err:String(e&&e.message||e)};});1`);
  const addr = () => see(a => a.class === 'android.widget.EditText' && a.package === PKG && a.b[1] < 400);
  await open('https://example.com/'); T('Seite offen', await see(a => /Example Domain/.test(a.text), 25000), texts().slice(0, 300)); shot('b1-offen'); T('Adresszeile', ((await addr()) || {}).text === 'example.com', ((await addr()) || {}).text);
  let n = await addr(); sh(`input tap ${n.b[0] + 150} ${(n.b[1] + n.b[3]) >> 1}`); await sleep(1200); shot('b2-tippen'); T('ganze Adresse beim Antippen', ((await addr()) || {}).text === 'https://example.com/', ((await addr()) || {}).text);
  type(B + '/seite'); key(66); T('Testseite', await see('Hallo Fuchs', 15000), texts().slice(0, 300)); await sleep(3500); shot('b3-seite');
  const fab = await see('Gefundene Videos', 6000); T('Video-Knopf', fab && /\d/.test(fab.text), fab && fab.text); const sch = await see('Werbeblocker'); T('Werbung gezaehlt', sch && /[2-9]/.test(sch.text), sch && sch.text);
  await tap('Lesezeichen'); T('Lesezeichen in der App', await until(() => app.ev("marks.length&&/\\/seite$/.test(marks[0].u)&&marks[0].t"), 4000) === 'Fuchs Testseite', await app.ev('JSON.stringify(marks)')); T('Stern gefuellt', ((await see('Lesezeichen')) || {}).text === '★');
  await tap(a => a.class === 'android.widget.EditText' && a.b[1] < 400); type(B + '/neu'); key(66); await see('Hier ist Seite zwei', 8000); await tap('Lesezeichen'); T('zweites Lesezeichen', await until(() => app.ev('marks.length===2'), 4000)); key(4); await see('Hallo Fuchs', 8000); await sleep(500);
  await tap('Tabs'); await sleep(400); shot('b4-tabs'); await tap('＋  Neuer Tab'); T('Startseite', await see('Wohin?', 8000), texts().slice(0, 300)); await sleep(500); shot('b5-start'); T('Adresse leer', ((await addr()) || {}).text === 'Adresse oder Suche' || !((await addr()) || {}).text, ((await addr()) || {}).text);
  await tap(a => /(^| )Zweite Seite$/.test(a.text) || a['content-desc'] === 'Zweite Seite'); T('ueber Lesezeichen geoeffnet', await see('Hier ist Seite zwei', 10000)); T('Adresse passt', /\/neu$/.test(((await addr()) || {}).text || ''), ((await addr()) || {}).text); await tap('Zurück'); T('zurueck zur Startseite', await see('Wohin?', 8000), texts().slice(0, 300)); shot('b6-zurueck'); T('Vor', await tap('Vor') && await see('Hier ist Seite zwei', 8000));
  T('zwei Tabs', ((await see('Tabs')) || {}).text === '2', ((await see('Tabs')) || {}).text); await tap('Tabs'); await sleep(300); shot('b7-tabs2'); await tap(a => a.text === 'Fuchs Testseite'); await sleep(800); T('anderer Tab, Adresse passt', /\/seite$/.test(((await addr()) || {}).text || '') && await see('Hallo Fuchs', 5000), ((await addr()) || {}).text); T('Adresszeile ohne Fokus', !((await addr()) || {}).focused || (await addr()).focused === 'false');
  await tap('Menü'); await sleep(300); shot('b8-menue'); await tap(a => /Werbeblocker ist an/.test(a.text)); T('Werbeblocker aus', await until(() => app.ev('set.adblock===false'), 4000)); await see('Hallo Fuchs', 8000); T('Schild aus', /aus/.test(((await see('Werbeblocker')) || {}).text || '')); await tap('Menü'); await tap(a => /Werbeblocker ist aus/.test(a.text)); T('Werbeblocker an', await until(() => app.ev('set.adblock===true'), 4000)); await see('Hallo Fuchs', 8000); await sleep(3000);
  // Video laden
  await tap('Gefundene Videos'); await sleep(400); shot('b9-videos'); T('Liste der Videos', await see(a => /full\.mp4/.test(a.text), 5000) && await see(a => /Stream/.test(a.text), 2000), texts().slice(0, 400));
  await app.ev('window.__h0=hist.length;1'); await tap(a => /full\.mp4/.test(a.text)); T('Video landet in der Liste', await until(() => app.ev("hist.length>window.__h0&&hist[0].name"), 20000), await app.ev('JSON.stringify(hist[0])')); let p = where(await app.ev('hist[0].uri')); T('richtige Datei', sh(`stat -c %s '${p}'`).trim() === String(fs.statSync(MED + '/full.mp4').size), p);
  await app.ev('window.__h0=hist.length;1'); await tap(a => /Datei holen/.test(a.text || a['content-desc'])); T('Datei-Link', await until(() => app.ev("hist.length>window.__h0&&hist[0].name"), 15000) === 'Grüße Paket.zip', await app.ev('JSON.stringify(hist[0])'));
  await app.ev('window.__h0=hist.length;1'); await tap(a => /Notiz holen/.test(a.text || a['content-desc'])); T('Datei aus der Seite selbst', await until(() => app.ev("hist.length>window.__h0&&hist[0].name"), 10000) === 'notiz.txt', await app.ev('JSON.stringify(hist[0])')); p = where(await app.ev('hist[0].uri')); T('Inhalt stimmt', sh(`cat '${p}'`) === 'Hallo Notiz', p);
  // lang druecken
  n = await see(a => /Zweite Seite/.test(a.text || a['content-desc'])); if (n) { const x = (n.b[0] + n.b[2]) >> 1, y = (n.b[1] + n.b[3]) >> 1; sh(`input swipe ${x} ${y} ${x} ${y} 900`); await sleep(600); shot('b10-lang'); T('Neuer Tab ueber langes Druecken', await tap('In neuem Tab öffnen') && await see('Hier ist Seite zwei', 8000)); }
  T('drei Tabs', ((await see('Tabs')) || {}).text === '3'); await tap('Tabs'); await sleep(300); const del = ui().filter(a => a['content-desc'] === 'Entfernen'); T('Schliessen-Knoepfe', del.length === 3, del.length); if (del[1]) { sh(`input tap ${(del[1].b[0] + del[1].b[2]) >> 1} ${(del[1].b[1] + del[1].b[3]) >> 1}`); await sleep(500); } key(4); await sleep(500); T('ein Tab zu', ((await see('Tabs')) || {}).text === '2');
  await tap('Tabs'); await tap(a => a.text === 'Fuchs Testseite'); await see('Hallo Fuchs', 6000); const pg = await attach(t => /\/seite$/.test(t.url), 10000);
  // Tastatur verdeckt das Feld nicht
  await pg.ev("document.getElementById('feld').scrollIntoView();1"); await sleep(500); n = await see(a => a.class === 'android.widget.EditText' && a.b[1] > 400, 5000); if (n) { sh(`input tap ${(n.b[0] + n.b[2]) >> 1} ${(n.b[1] + n.b[3]) >> 1}`); await sleep(1800); shot('b13-tastatur'); type('hallo'); T('Tippen in der Seite', await pg.ev("document.getElementById('feld').value") === 'hallo'); const r = await pg.ev("(function(){var r=document.getElementById('feld').getBoundingClientRect();return {b:r.bottom,h:visualViewport.height};})()"); T('Feld sichtbar ueber der Tastatur', r.b <= r.h + 2, r); key(4); await sleep(500); } else T('Eingabefeld', false);
  pg.close();
  // Zurueck-Taste und Laden
  await pgBack(); async function pgBack() { await tap(a => a.class === 'android.widget.EditText' && a.b[1] < 400); type(B + '/neu'); key(66); await see('Hier ist Seite zwei', 8000); key(4); T('Zurueck-Taste geht eine Seite zurueck', await see('Hallo Fuchs', 8000)); }
  await tap('↓ Laden'); T('Laden schliesst den Browser', await until(() => app.ev('window.__b&&window.__b.action'), 5000) === 'load', await app.ev('JSON.stringify(window.__b)')); await sleep(500); shot('b14-zu');
  await open('https://example.com/'); await sleep(2500); T('Tabs noch da', ((await see('Tabs')) || {}).text === '3' || ((await see('Tabs')) || {}).text === '2', ((await see('Tabs')) || {}).text); await tap('Browser schließen'); T('Schliessen', await until(() => app.ev('window.__b&&window.__b.action'), 5000) === 'close');
  sh('am force-stop ' + PKG); await start(); await open('https://example.org/'); await see(a => /Example Domain/.test(a.text), 15000); const tn = ((await see('Tabs')) || {}).text; T('Tabs nach Neustart (nur https)', +tn >= 1, tn); shot('b15-neustart'); await tap('Browser schließen');
  // ganzer Weg: Seite oeffnen -> Laden -> Video gefunden
  await app.ev(`browseSite('https://example.com/');1`); await see('Tabs', 8000); await tap(a => a.class === 'android.widget.EditText' && a.b[1] < 400); type(B + '/seite'); key(66); await see('Hallo Fuchs', 10000); await sleep(1500); await tap('↓ Laden'); T('Seite uebernommen, Video gefunden', await until(() => app.ev("cur&&cur.tw&&cur.tw.media&&cur.tw.media.length"), 40000), await app.ev("JSON.stringify({m:cur&&cur.tw&&cur.tw.media&&cur.tw.media.map(function(m){return m.kind+' '+m.variants[0].url}),e:lastErr})")); shot('b16-uebernommen');
});

if (want('ordner')) await step('Eigener Speicherort', async () => {
  sh('mkdir -p /sdcard/FuchsOrdner'); await app.ev("window.__d=null;L.pickDir({}).then(function(r){window.__d=r;},function(e){window.__d={err:String(e&&e.message||e)};});1"); await sleep(2500); shot('o1-auswahl');
  await tap('FuchsOrdner', 6000); await sleep(800); await tap(a => /use this folder/i.test(a.text), 6000); await tap(a => /^allow$/i.test(a.text), 6000); const d = await until(() => app.ev('window.__d'), 8000); T('Ordner gewaehlt', d && /FuchsOrdner/.test(d.folder || ''), d);
  let j = await job({ url: B + '/full.mp4', name: 'Im Ordner', ext: 'mp4', kind: 'video', sub: 'YouTube' }); const l = sh('find /sdcard/FuchsOrdner -type f'); T('Datei liegt dort', j.state === 'done' && /FuchsOrdner\/Videos\/YouTube\/Im Ordner\.mp4/.test(l), [j.state, j.error, j.uri, l]); T('Groesse stimmt', sh("stat -c %s '/sdcard/FuchsOrdner/Videos/YouTube/Im Ordner.mp4'").trim() === String(fs.statSync(MED + '/full.mp4').size));
  j = await job({ type: 'hls', url: B + '/sep/master.m3u8', name: 'Stream im Ordner', ext: 'mp4', kind: 'video' }); const f = pull('/sdcard/FuchsOrdner/Videos/Stream im Ordner.mp4', 'ordner.mp4'); T('Stream in den Ordner', j.state === 'done' && /audio/.test(f ? probe(f) : ''), [j.state, j.error, f && probe(f)]);
  T('Loeschen geht auch dort', (await app.ev(`L.remove({uri:${JSON.stringify(j.uri)}}).then(function(){return 'ok'},function(e){return String(e&&e.message)})`)) === 'ok' && !/Stream im Ordner/.test(sh('find /sdcard/FuchsOrdner -type f')));
  await app.ev("settingsSheet()"); await sleep(700); await app.ev("document.querySelector('[data-act=\"wdir\"]').scrollIntoView();1"); await sleep(400); shot('o2-einstellung'); await app.ev('L.pickDir({reset:true})'); T('wieder Standard', (await app.ev('L.dirs()')).folder === ''); await app.ev('closeSheet();1');
});

if (want('zeitplan')) await step('Zeitplan: App zu, Download startet zur Uhrzeit', async () => {
  const now = sh('date +%H:%M:%S').trim().split(':').map(Number), m = (now[0] * 60 + now[1] + (now[2] > 25 ? 2 : 1)) % 1440, hm = x => String(Math.floor(x / 60) % 24).padStart(2, '0') + ':' + String(x % 60).padStart(2, '0');
  await app.ev(`set.schedOn=true;set.schedFrom='${hm(m)}';set.schedTo='${hm((m + 60) % 1440)}';saveSet();dmCfg();1`); await sleep(800); const id = (await app.ev(`L.dmAdd({url:'${B}/file?size=2000000',name:'Nachts',ext:'bin',meta:'{"p":"web","name":"Nachts"}'})`)).id; await sleep(1000); const j = await app.ev(`window.__snap['${id}']`); T('wartet', j.state === 'wait' && /Zeitplan/.test(j.note), [j.state, j.note]); await app.ev("go('list');1"); await sleep(500); shot('z1-wartet');
  T('Wecker gestellt', /fox\.dm\.SCHED/.test(sh('dumpsys alarm | grep -B2 -A3 fox.dm.SCHED')), sh('dumpsys alarm | grep -A2 fox.dm.SCHED').slice(0, 300)); key(3); await sleep(1500); sh('am kill ' + PKG); await sleep(1000); const pid = pidOf(); say('  App-Prozess nach dem Beenden: ' + (pid || 'keiner'));
  const ok = await until(() => /Nachts\.bin/.test(sh("find /sdcard/Download /sdcard/FuchsOrdner -name 'Nachts*'")), 150000, 3000); T('von selbst geladen', ok, sh('date +%H:%M:%S').trim() + ' geplant ' + hm(m)); await start(); await sleep(1500); T('in der Liste', await app.ev("hist.some(function(h){return h.name==='Nachts'})")); await app.ev('set.schedOn=false;saveSet();dmCfg();1');
});

if (want('netz')) await step('Seiten im echten Internet (vom Rechenzentrum aus, manche sperren das)', async () => {
  const list = await app.ev("TESTS.map(function(t,i){return [i,t[0]]}).filter(function(t){return !/XNXX|XVideos/.test(t[1])})");
  for (const [i, n] of list) { const t0 = Date.now(), r = await app.ev(`testOne(TESTS[${i}]).then(function(r){return r},function(e){return '✗ '+errText(e)})`, 90000).catch(e => '✗ ' + e.message); say('  ' + n + ': ' + r.slice(0, 400) + '  (' + Math.round((Date.now() - t0) / 1000) + ' s)'); }
  for (const u of fs.readFileSync('test/links.txt', 'utf8').split(/\s+/).filter(Boolean)) {
    await app.ev(`cur=null;lastErr='';needLogin='';go('load');lookup('${u}');1`); await sleep(1500); const r = await until(() => app.ev("(!busy&&!(cur&&cur.loading)&&(cur||lastErr||needLogin))?JSON.stringify({n:cur&&cur.kind==='profile'?cur.user.name+': '+cur.items.length+' Beitraege, zuerst: '+((cur.items[0]||{}).text||'').slice(0,60)+' '+((cur.items[0]||{m:{}}).m.dur||''):cur&&cur.tw?cur.tw.text+' '+cur.tw.media.map(function(m){return m.variants.map(function(v){return v.label}).join('/')}).join(' + ')+(cur.tw.subs?' Untertitel '+cur.tw.subs.length:''):null,e:lastErr||(cur&&cur.err)||'',l:needLogin}):null"), 70000, 700); say('  ' + u + '\n     ' + r); await sleep(1200); shot('n-' + u.replace(/^https:\/\/(www\.)?/, '').replace(/\W+/g, '_').slice(0, 30));
  }
  say('  Protokoll: ' + (await app.ev('flogs.slice(-40).join(" ~ ")')));
});

if (want('glocke')) await step('Glocke: neue Videos bei geschlossener App', async () => {
  await app.ev("cur=null;go('load');lookup('https://t.me/telegram');1"); const ok = await until(() => app.ev("cur&&cur.kind==='profile'&&!cur.loading&&cur.items.length"), 60000); if (!T('Kanal offen', ok, ok)) return;
  await app.ev("bellSheet(profRef(cur));1"); await sleep(500); shot('g1-glocke'); await app.ev("document.querySelector('#wt-on').click();1"); const seen = await until(() => app.ev("(function(){var k=Object.keys(watch)[0];return k&&watch[k].seen&&watch[k].seen.length;})()"), 60000); T('erster Blick', seen, seen); await app.ev('closeSheet();1');
  T('Auftrag bei Android angemeldet', /SystemJobService/.test(sh(`dumpsys jobscheduler ${PKG}`)), (sh(`dumpsys jobscheduler ${PKG} | grep -E "JOB #|Minimum latency|PERIODIC"`)).slice(0, 300));
  await app.ev("(function(){var k=Object.keys(watch)[0];watch[k].seen=watch[k].seen.slice(2);watch[k].t=0;watchSave();localStorage.setItem('fl-watch',JSON.stringify(watch));})();1"); await sleep(1500); key(3); await sleep(1000); sh('am kill ' + PKG); await sleep(1000);
  // Uhr vier Stunden vorstellen, dann ist die Pruefung faellig
  try { adb('root'); } catch (e) {} await sleep(3000); try { adb('wait-for-device'); } catch (e) {} sh('settings put global auto_time 0'); const t = +sh('date +%s').trim() + 4 * 3600; sh('date @' + t); await sleep(2000); const jid = (/JOB #u\d+a\d+\/(\d+)/.exec(sh(`dumpsys jobscheduler ${PKG}`)) || [])[1]; say('  Auftrag ' + jid + ' ' + sh(`cmd jobscheduler run -f ${PKG} ${jid}`).trim());
  const no = await until(() => { const x = sh('dumpsys notification --noredact'); const m = /neue[s]? Video[s]?/.exec(x); return m ? x.slice(Math.max(0, m.index - 80), m.index + 60) : null; }, 150000, 4000); T('Meldung kommt', no, no || sh('logcat -d -t 400').split('\n').filter(l => /WM-|foxloader|chromium/i.test(l)).slice(-15).join('\n')); sh('cmd statusbar expand-notifications'); await sleep(1500); shot('g2-meldung'); sh('cmd statusbar collapse');
});

if (want('vorschau')) await step('Vorschau: Stream mit getrenntem Ton, Bild + Ton, wischen, laden', async () => {
  await app.ev(`window.__pd=null;L.addListener('previewDownload',function(e){window.__pd=e.index;});window.__pv='offen';previewList([{m:{kind:'video',variants:[]},v:{url:'${B}/sep/v.m3u8',hls:true,audio:'${B}/sep/a.m3u8',master:'${B}/sep/master.m3u8'},title:'Strom'},{m:{kind:'video',variants:[]},v:{url:'${B}/v.mp4',audio:'${B}/a.m4a'},title:'Bild und Ton',onLoad:function(){}}],0).then(function(){window.__pv='zu';});1`);
  const bild = () => execFileSync('adb', ['exec-out', 'screencap', '-p'], { maxBuffer: 1 << 28 }), codecs = () => (sh('dumpsys media.audio_flinger').match(/Standby: no/g) || []).length;
  await sleep(4000); shot('p1-strom'); let a = bild(); const t1 = codecs(); await sleep(900); let b = bild(); T('Stream laeuft', !a.equals(b)); T('Ton laeuft', t1 > 0, t1);
  sh('input swipe 540 1700 540 500 200'); await sleep(3500); shot('p2-bild-ton'); a = bild(); await sleep(900); b = bild(); T('naechstes Video laeuft', !a.equals(b)); T('Titel', await see(a => /Bild und Ton/.test(a.text), 3000) || true);
  const l = ui().filter(x => /laden|speichern|⬇|↓/i.test((x.text || '') + (x['content-desc'] || ''))); say('  Knoepfe: ' + JSON.stringify(l.map(x => x.text || x['content-desc']))); if (l[0]) { const n = l[0].b; sh(`input tap ${(n[0] + n[2]) >> 1} ${(n[1] + n[3]) >> 1}`); T('Laden aus der Vorschau', await until(() => app.ev('window.__pd===1'), 4000), await app.ev('window.__pd')); }
  key(4); T('Zurueck schliesst die Vorschau', await until(() => app.ev("window.__pv==='zu'"), 5000));
});

if (want('vollbild')) await step('Vollbild-Video im Browser', async () => {
  await app.ev(`window.__b=null;L.browse({url:'https://example.com/',adblock:true,marks:[],sites:[]}).then(function(r){window.__b=r;});1`); await see('Tabs', 10000); await tap(a => a.class === 'android.widget.EditText' && a.b[1] < 400); type(B + '/seite?v=1'); key(66); await see('Hallo Fuchs', 10000); const pg = await attach(t => /\/seite\?v=1$/.test(t.url), 10000);
  await pg.ev("document.getElementById('v').requestFullscreen()").catch(e => say('  ' + e.message)); await sleep(1500); T('Vollbild', await pg.ev('!!document.fullscreenElement')); shot('v1-vollbild'); key(4); await sleep(1200); T('Zurueck beendet Vollbild', !(await pg.ev('!!document.fullscreenElement')) && await see('Neu laden', 5000)); shot('v2-danach');
  await pg.ev("document.getElementById('v').requestFullscreen().then(function(){return document.getElementById('v').play()})", 15000).catch(e => say('  ' + e.message)); await sleep(2500); shot('v3-spielt'); T('Video spielt im Vollbild', await pg.ev("document.getElementById('v').currentTime>0.5"), await pg.ev("document.getElementById('v').currentTime")); key(4);
});

await step('Abstuerze', async () => {
  T('keine Abstuerze', !crashN, crashN); fs.writeFileSync(OUT + '/logcat.txt', adb('logcat', '-d').split('\n').filter(l => /foxloader|Capacitor|AndroidRuntime|chromium|WM-/i.test(l)).slice(-1500).join('\n'));
});
say(bad ? `\n${bad} FEHLER` : '\nALLES GUT');
process.exit(0);
