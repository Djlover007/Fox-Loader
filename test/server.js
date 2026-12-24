'use strict';
// Testserver: Dateien mit Teil-Anfragen, Abbruechen, ablaufenden Adressen, Cookies, Streams
const http=require('http'),fs=require('fs'),path=require('path'),crypto=require('crypto');
const M=__dirname+'/media';
function gen(pos,len){const b=Buffer.allocUnsafe(len);for(let i=0;i<len;i++){const p=pos+i;b[i]=(p*31+(p>>8)*7+(p>>16)*13)&255;}return b;}
function sha(size){const h=crypto.createHash('sha256');for(let p=0;p<size;p+=1<<20)h.update(gen(p,Math.min(1<<20,size-p)));return h.digest('hex');}
const st={hits:[],maxPar:0,par:0,cut:0,tokens:{},reqs:0};
function start(port){return new Promise(ok=>{const s=http.createServer(async(q,r)=>{
  r.setMaxListeners(0);const u=new URL(q.url,'http://x'),p=u.pathname,g=k=>u.searchParams.get(k);st.reqs++;st.hits.push(q.method+' '+q.url+' '+(q.headers.range||'')+(q.headers.cookie?' C:'+q.headers.cookie:''));
  if(p==='/redir'){r.writeHead(302,{Location:'/file?size='+g('size')});return r.end();}
  if(p==='/login'){r.writeHead(200,{'Content-Type':'text/html','Set-Cookie':'sess=geheim; Path=/'});return r.end('<html><title>Login</title>ok</html>');}
  if(p==='/cookie'){r.writeHead(q.headers.cookie&&/sess=geheim/.test(q.headers.cookie)?200:401,{'Content-Type':'text/plain'});return r.end(q.headers.cookie||'kein');}
  if(p==='/echo'){r.writeHead(200,{'Content-Type':'application/json'});let b='';q.on('data',d=>b+=d);return q.on('end',()=>r.end(JSON.stringify({m:q.method,h:q.headers,b})));}
  const html=(t,b)=>{r.writeHead(200,{'Content-Type':'text/html; charset=utf-8'});r.end('<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1"><title>'+t+'</title></head><body style="font:18px sans-serif">'+b+'</body></html>');};
  if(p==='/seite')return html('Fuchs Testseite','<h1>Hallo Fuchs</h1><p><a href="/neu">Zweite Seite</a> &nbsp; <a href="/file?size=300000&name=Gr%C3%BC%C3%9Fe%20Paket.zip">Datei holen</a></p><p><a id="bl" download="notiz.txt" href="#">Notiz holen</a> &nbsp; <a href="magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=Fuchs">Magnet</a></p><video id="v" src="/full.mp4" width="320" height="180" controls muted playsinline preload="none"'+(g('v')?'':' style="display:none"')+'></video><iframe src="/rahmen" width="300" height="60"></iframe><script src="https://googleads.g.doubleclick.net/pagead/x.js"></script><script src="https://pagead2.googlesyndication.com/y.js"></script><script>document.getElementById("bl").href=URL.createObjectURL(new Blob(["Hallo Notiz"],{type:"text/plain"}));</script><p style="height:700px">unten</p><p><input id="feld" placeholder="Feld ganz unten" style="font-size:20px;width:90%"></p>');
  if(p==='/rahmen')return html('Rahmen','<script>fetch("/strom").catch(function(){});</script>Rahmen');
  if(p==='/strom'){r.writeHead(200,{'Content-Type':'application/vnd.apple.mpegurl'});return r.end('#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=640x360\n/ts/index.m3u8\n');}
  if(p==='/neu')return html('Zweite Seite','<h1>Hier ist Seite zwei</h1><a href="/seite">zurueck</a>');
  if(p==='/gz'){r.writeHead(200,{'Content-Type':'text/html','Content-Encoding':'gzip'});return r.end(require('zlib').gzipSync('<html>grüße '.padEnd(5000,'x')));}
  if(p==='/file'){
    const size=+g('size'),slow=+g('slow')||0;
    if(g('tok')&&!st.tokens[g('tok')]){r.writeHead(403);return r.end();}
    if(g('html')){r.writeHead(200,{'Content-Type':'text/html'});return r.end('<html>nein</html>');}
    let a=0,b=size-1,code=200;const m=/bytes=(\d+)-(\d*)/.exec(q.headers.range||'');
    if(m&&!g('norange')){a=+m[1];b=m[2]?Math.min(+m[2],size-1):size-1;code=206;if(a>=size){r.writeHead(416);return r.end();}}
    const h={'Content-Type':g('type')||'application/zip','Content-Length':b-a+1};if(code===206){h['Content-Range']=`bytes ${a}-${b}/${size}`;h['Accept-Ranges']='bytes';}
    if(g('name'))h['Content-Disposition']=`attachment; filename="datei.zip"; filename*=UTF-8''${encodeURIComponent(g('name'))}`;
    r.writeHead(code,h);st.par++;st.maxPar=Math.max(st.maxPar,st.par);let dead=false;r.on('close',()=>{st.par--;dead=true;});
    let pos=a,sent=0;const cutAt=g('cut')&&st.cut<+g('cut')&&b-a>100000?Math.floor((b-a)/2):-1;
    while(pos<=b&&!dead){const n=Math.min(65536,b-pos+1);if(!r.write(gen(pos,n)))await new Promise(z=>{r.once('drain',z);r.once('close',z);});pos+=n;sent+=n;
      if(cutAt>=0&&sent>=cutAt){st.cut++;r.destroy();return;}
      if(g('stall')&&!st.weiter&&sent>=+g('stall'))await new Promise(z=>{const t=setTimeout(z,25000);r.once('close',()=>{clearTimeout(t);z();});});
      if(slow)await new Promise(z=>setTimeout(z,slow));}
    return r.end();
  }
  const f=path.join(M,decodeURIComponent(p));if(f.startsWith(M)&&fs.existsSync(f)&&fs.statSync(f).isFile()){
    if(g('need')&&q.headers.referer!==g('need')){r.writeHead(403);return r.end();}
    const size=fs.statSync(f).size,ty={'.m3u8':'application/vnd.apple.mpegurl','.ts':'video/mp2t','.aac':'audio/aac','.mp4':'video/mp4','.m4a':'audio/mp4','.m4s':'video/mp4','.html':'text/html; charset=utf-8','.jpg':'image/jpeg','.torrent':'application/x-bittorrent','.apk':'application/vnd.android.package-archive','.mp3':'audio/mpeg'}[path.extname(f)]||'application/octet-stream';
    const m=/bytes=(\d+)-(\d*)/.exec(q.headers.range||'');let a=0,b=size-1,code=200;if(m){a=+m[1];b=m[2]?Math.min(+m[2],size-1):size-1;code=206;}
    r.writeHead(code,Object.assign({'Content-Type':ty,'Content-Length':b-a+1,'Accept-Ranges':'bytes'},code===206?{'Content-Range':`bytes ${a}-${b}/${size}`}:{}));
    return fs.createReadStream(f,{start:a,end:b}).pipe(r);
  }
  r.writeHead(404);r.end();
}).listen(port,'127.0.0.1',()=>ok(s));});}
module.exports={start,st,gen,sha};
if(require.main===module)start(+process.argv[2]||8123).then(()=>console.log('laeuft'));
