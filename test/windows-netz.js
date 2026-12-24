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
  // Wie liefert Vimeo den Stream aus?
  say('Vimeo: ' + await ui(`(async function(){var o=[];function k(u){return String(u).replace(/^https?:\\/\\/([^\\/]+).*\\/([^\\/?]*)(\\?.*)?$/,'$1/…/$2');}
    var r=await get('https://player.vimeo.com/video/76979871',{headers:{'Accept':'text/html','User-Agent':DESK,'Referer':'https://vimeo.com/76979871'}}),c=vimeoCfg(r.body),q=c.request,f=q.files;
    o.push('files '+Object.keys(f).join(',')+' drm '+JSON.stringify(q.drm||null).slice(0,120)+' request '+Object.keys(q).join(','));
    for(var t of ['hls','dash'])if(f[t])for(var n of Object.keys(f[t].cdns)){var x=f[t].cdns[n];o.push(t+' '+n+': '+Object.keys(x).map(function(z){return z+'='+k(x[z])}).join(' | '));
      for(var z of Object.keys(x)){if(!/url/.test(z))continue;try{var m=await get(x[z],{headers:{'Referer':'https://player.vimeo.com/'}});o.push('   '+z+' '+m.status+' '+String(m.body).slice(0,700).replace(/https?:[^"\\s,]+/g,k));
        if(t==='hls'){var l=String(m.body).split('\\n').filter(function(y){return y&&y[0]!=='#'})[0],au=(String(m.body).match(/TYPE=AUDIO[^\\n]*URI="([^"]+)"/)||[])[1];for(var w of [l,au])if(w){var p=await get(abs(w,x[z]),{headers:{'Referer':'https://player.vimeo.com/'}});o.push('      Stufe '+p.status+' '+String(p.body).slice(0,600).replace(/https?:[^"\\s,]+/g,k));}}}catch(e){o.push('   '+z+' '+errText(e));}}}
    return o.join('\\n');})()`).catch(e => 'Fehler ' + e.message));
  // Datei wirklich laden: Vimeo-Stream (getrennter Ton) und YouTube, falls es geht
  for (const u of ['https://vimeo.com/76979871', 'https://www.youtube.com/watch?v=aqz-KE-bpKQ']) {
    await ui(`cur=null;lastErr='';go('load');lookup('${u}');0`); const m = await until(() => ui('cur&&cur.tw&&cur.tw.media.length'), 60000, 700); if (!m) { say('laden ' + u + ': ' + await ui('lastErr')); continue; }
    const vi = await ui("(function(){var v=cur.tw.media[0].variants,i=v.findIndex(function(x){return /^(360|480)p/.test(x.label)});cur.sel[0]=i<0?v.length-1:i;dl(0);return v[cur.sel[0]].label+(v[cur.sel[0]].hls?' HLS':'')+(v[cur.sel[0]].audio?' +Ton':'')})()");
    const r = await until(() => ui("(function(){var d=cur.dl[cur.tw.id+'-0'];return d&&d.state!=='run'?JSON.stringify({s:d.state,m:d.msg,g:d.size,u:d.uri}):null})()"), 150000, 1000); say('laden ' + u + ' ' + vi + ': ' + r);
  }
  say('Protokoll: ' + await ui('flogs.slice(-40).join("\\n")'));
};
