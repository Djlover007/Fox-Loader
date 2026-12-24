'use strict';
const { contextBridge, ipcRenderer } = require('electron');
let cb = null; const wait = [];
ipcRenderer.on('fox-bar', (e, ch, d) => { if (cb) cb(ch, d); else wait.push([ch, d]); });
contextBridge.exposeInMainWorld('FoxBar', {
  on: f => { cb = f; wait.splice(0).forEach(x => f(x[0], x[1])); },
  send: (c, a, b) => ipcRenderer.send('fox-bar', c, a, b)
});
