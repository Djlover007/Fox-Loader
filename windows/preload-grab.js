'use strict';
// Laeuft vor den Skripten der unsichtbar geoeffneten Seite: liest mit, was die Seite selbst laedt.
const { contextBridge, ipcRenderer } = require('electron');
const match = ipcRenderer.sendSync('fox-grab-match');
contextBridge.executeInMainWorld({
  func: function (M, out) {
    function send(t) { try { if (t && typeof t === 'string' && t.indexOf(M) >= 0) out(t); } catch (e) {} }
    try {
      var of = window.fetch;
      window.fetch = function () { return of.apply(this, arguments).then(function (r) { try { r.clone().text().then(send).catch(function () {}); } catch (e) {} return r; }); };
    } catch (e) {}
    try {
      var os = XMLHttpRequest.prototype.send;
      XMLHttpRequest.prototype.send = function () {
        var x = this;
        x.addEventListener('load', function () { try { if (!x.responseType || x.responseType === 'text') send(x.responseText); else if (x.responseType === 'json') send(JSON.stringify(x.response)); } catch (e) {} });
        return os.apply(this, arguments);
      };
    } catch (e) {}
  },
  args: [match, t => ipcRenderer.send('fox-grab', t)]
});
