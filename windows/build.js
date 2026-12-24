'use strict';
// Stellt den Ordner "app" zusammen: Oberflaeche, Telegram-Teil, Stream-Player, Torrent-Teil und ffmpeg.
// Aufruf: node build.js [Build-Nummer] [owner/repo]
const fs = require('fs');
const path = require('path');
const esbuild = require('esbuild');
const here = __dirname, root = path.join(here, '..'), out = path.join(here, 'app');
const build = process.argv[2] || '', repo = process.argv[3] || '';
fs.mkdirSync(out, { recursive: true });

let html = fs.readFileSync(path.join(root, 'index.html'), 'utf8');
if (repo) html = html.replace(/__REPO__/g, repo);
fs.writeFileSync(path.join(out, 'index.html'), html);
fs.copyFileSync(path.join(root, 'gram.js'), path.join(out, 'gram.js'));
fs.copyFileSync(require.resolve('hls.js/dist/hls.min.js'), path.join(out, 'hls.min.js'));

const src = path.join(here, '.torrent-entry.mjs');
fs.writeFileSync(src, "import WebTorrent from 'webtorrent';\nexport { WebTorrent };\n");
esbuild.buildSync({
  entryPoints: [src], bundle: true, platform: 'node', format: 'cjs', target: 'node22', minify: true, legalComments: 'none',
  outfile: path.join(out, 'torrent-lib.js'),
  alias: { 'webrtc-polyfill': path.join(here, 'stub-webrtc.js'), 'utp-native': path.join(here, 'stub-empty.js'), 'fs-native-extensions': path.join(here, 'stub-empty.js') },
  logLevel: 'warning'
});
fs.unlinkSync(src);

const ff = require('ffmpeg-static');
fs.mkdirSync(path.join(here, 'bin'), { recursive: true });
fs.copyFileSync(ff, path.join(here, 'bin', path.basename(ff)));
for (const l of ['ffmpeg.LICENSE', 'ffmpeg.README']) { const p = path.join(path.dirname(ff), (process.platform === 'win32' ? 'ffmpeg.exe' : 'ffmpeg') + l.slice(6)); const f = fs.existsSync(p) ? p : path.join(path.dirname(ff), l); if (fs.existsSync(f)) fs.copyFileSync(f, path.join(here, 'bin', l + '.txt')); }

if (build) {
  const pf = path.join(here, 'package.json'), p = JSON.parse(fs.readFileSync(pf, 'utf8'));
  p.version = '1.' + build + '.0'; fs.writeFileSync(pf, JSON.stringify(p, null, 2) + '\n');
}
console.log('app/ bereit', fs.readdirSync(out).join(', '));
