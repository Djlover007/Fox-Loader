'use strict';
const { contextBridge, ipcRenderer } = require('electron');
contextBridge.exposeInMainWorld('FoxPlayer', {
  init: () => ipcRenderer.invoke('fox-player-init'),
  send: (c, i) => ipcRenderer.send('fox-player', c, i)
});
