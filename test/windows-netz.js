'use strict';
// Zusatztest fuer die Windows-App: Seiten im echten Internet (nur im Zweig "test")
const fs = require('fs'), path = require('path');
module.exports = async ({ x, ui, sleep, until, shot }) => {
  const out = [], say = s => { out.push(s); fs.writeFileSync(process.env.FOX_NETZ, out.join('\n')); };
  const list = await ui("TESTS.map(function(t,i){return [i,t[0]]}).filter(function(t){return !/XNXX|XVideos/.test(t[1])})");
  for (const [i, n] of list) { const t0 = Date.now(), r = await ui(`Promise.race([testOne(TESTS[${i}]),xSleep(80000).then(function(){throw new Error('Zeit')})]).then(function(r){return r},function(e){return '✗ '+errText(e)})`); say(n + ': ' + String(r).slice(0, 500) + '  (' + Math.round((Date.now() - t0) / 1000) + ' s)'); }
  for (const u of fs.readFileSync(path.join(__dirname, 'links.txt'), 'utf8').split(/\s+/).filter(Boolean)) {
    await ui(`cur=null;lastErr='';needLogin='';go('load');lookup('${u}');0`); await sleep(1500);
    const r = await until(() => ui("(!busy&&!(cur&&cur.loading)&&(cur||lastErr||needLogin))?JSON.stringify({n:cur&&cur.kind==='profile'?cur.user.name+': '+cur.items.length+' Beitraege, zuerst: '+((cur.items[0]||{}).text||'').slice(0,60)+' '+((cur.items[0]||{m:{}}).m.dur||''):cur&&cur.tw?cur.tw.text+' '+cur.tw.media.map(function(m){return m.kind+' '+m.variants.map(function(v){return v.label}).join('/')}).join(' + ')+(cur.tw.subs?' Untertitel '+cur.tw.subs.length:''):null,e:lastErr||(cur&&cur.err)||'',l:needLogin}):null"), 70000, 700);
    say(u + '\n     ' + r); await sleep(1200); await shot('w-' + u.replace(/^https:\/\/(www\.)?/, '').replace(/\W+/g, '_').slice(0, 30), x.win.webContents);
  }
  for (const u of ['https://player.vimeo.com/video/1084537', 'https://player.vimeo.com/video/33951933', 'https://vimeo.com/1084537', 'https://player.vimeo.com/video/1084537/config', 'https://vimeo.com/api/oembed.json?url=https%3A%2F%2Fvimeo.com%2F1084537'])
    say('? ' + u + ' ' + await ui(`get('${u}',{headers:{'Accept':'text/html','User-Agent':DESK,'Referer':'https://vimeo.com/1084537'}}).then(function(r){return r.status+' '+String(r.body).replace(/<style[\\s\\S]*?<\\/style>|<script[\\s\\S]*?<\\/script>/g,'').replace(/<[^>]+>/g,' ').replace(/\\s+/g,' ').slice(0,400)},function(e){return errText(e)})`));
  // Datei wirklich laden: Vimeo-Stream (getrennter Ton) und YouTube, falls es geht
  for (const u of ['https://vimeo.com/1084537', 'https://vimeo.com/22439234', 'https://vimeo.com/33951933', 'https://vimeo.com/channels/staffpicks/1132937', 'https://www.twitch.tv/twitch/clip/FaintLightGullWholeWheat', 'https://www.pinterest.com/pin/664281013778109217/', 'https://www.tiktok.com/@hankgreen1/video/7047596209028074758', 'https://x.com/captainamerica/status/719944021058060289', 'https://www.youtube.com/watch?v=aqz-KE-bpKQ']) {
    await ui(`cur=null;lastErr='';go('load');lookup('${u}');0`); const m = await until(() => ui('cur&&cur.tw&&cur.tw.media.length'), 60000, 700); if (!m) { say('laden ' + u + ': ' + await ui('lastErr')); continue; }
    const vi = await ui("(function(){var v=cur.tw.media[0].variants,i=v.findIndex(function(x){return /^(360|480)p/.test(x.label)});cur.sel[0]=i<0?v.length-1:i;dl(0);return v[cur.sel[0]].label+(v[cur.sel[0]].hls?' HLS':'')+(v[cur.sel[0]].audio?' +Ton':'')})()");
    const r = await until(() => ui("(function(){var d=cur.dl[cur.tw.id+'-0'];return d&&d.state!=='run'?JSON.stringify({s:d.state,m:d.msg,g:d.size,u:d.uri}):null})()"), 150000, 1000); say('laden ' + u + ' ' + vi + ': ' + r);
  }
  say('Protokoll: ' + await ui('flogs.slice(-40).join("\\n")'));
};
