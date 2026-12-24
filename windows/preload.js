'use strict';
// Gibt der Oberflaeche (index.html) unter Windows dieselben Funktionen wie auf dem Handy.
const { contextBridge, ipcRenderer, webUtils } = require('electron');
const subs = {};
ipcRenderer.on('fox-ev', (e, name, data) => { (subs[name] || []).slice().forEach(f => { try { f(data); } catch (x) {} }); });
const call = m => a => ipcRenderer.invoke('fox', m, a || {}).then(r => { if (r && r.__err) throw new Error(r.__err); return r || {}; });
const listen = pre => (name, f) => {
  const k = pre + name, l = subs[k] || (subs[k] = []); l.push(f);
  return Promise.resolve({ remove: () => { const i = l.indexOf(f); if (i >= 0) l.splice(i, 1); return Promise.resolve(); } });
};
const plugin = (pre, names) => { const o = { addListener: listen(pre) }; for (const n of names) o[n] = call(pre + n); return o; };

contextBridge.exposeInMainWorld('FOX_WIN', {
  // Pfad einer hereingezogenen Datei (fuer .torrent-Dateien)
  pathOf: f => { try { return webUtils.getPathForFile(f); } catch (e) { return ''; } }
});
contextBridge.exposeInMainWorld('Capacitor', {
  isNativePlatform: () => true,
  getPlatform: () => 'windows',
  convertFileSrc: p => p,
  Plugins: {
    Loader: plugin('', ['dmAdd', 'dmFiles', 'dmSetFiles', 'dmList', 'dmPause', 'dmResume', 'dmCancel', 'dmRemove', 'dmPauseAll', 'dmResumeAll', 'dmConfig', 'dmUpdate', 'probe', 'getShared', 'clip', 'copy', 'get', 'image',
      'webFetch', 'grabStart', 'grabScroll', 'grabStop', 'scanPage', 'browse', 'cookie', 'logins', 'login', 'logout', 'preview', 'cancel', 'fileOpen', 'fileWrite', 'fileClose', 'fileAbort', 'exists', 'remove', 'play', 'share', 'openUrl',
      'dirs', 'pickDir', 'openDir', 'winSet', 'sysInfo', 'watch', 'notify']),
    Updater: plugin('upd-', ['info', 'download', 'install'])
  }
});
