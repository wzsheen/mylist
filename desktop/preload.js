const { contextBridge, ipcRenderer } = require('electron');

/* 把页面上原有的 window.Native* 桥在桌面端补齐。
   页面代码一行不改，靠这里暴露同名对象。 */

contextBridge.exposeInMainWorld('NativeDevice', {
  statusBarInset: () => 0
});

contextBridge.exposeInMainWorld('NativeBackup', {
  save: (name, json) => ipcRenderer.invoke('backup:save', { name: String(name || ''), json: String(json || '') })
});

contextBridge.exposeInMainWorld('NativeNotify', {
  canNotify: () => true,
  canExact: () => true,
  askNotify: () => ipcRenderer.invoke('notify:ask'),
  openExactSettings: () => {},
  sync: (raw) => ipcRenderer.send('notify:sync', String(raw || ''))
});

contextBridge.exposeInMainWorld('NativeUpdate', {
  version: () => ipcRenderer.sendSync('app:version'),
  check: (feed, code) => ipcRenderer.send('update:check', String(feed || ''), Number(code) || 0),
  install: (url, name, size) => ipcRenderer.send('update:install', String(url || ''), String(name || ''), Number(size) || 0)
});

/* 桌面端没有桌面小组件，这几个方法提供空实现让页面的能力探测通过 */
contextBridge.exposeInMainWorld('NativeWidget', {
  sync: () => {},
  setSpeech: () => {},
  takeOps: () => '[]',
  takeOpenTask: () => ''
});

/* 局域网同步：发现、配对、互传都由主进程做，页面只负责合并 IndexedDB 里的数据 */
contextBridge.exposeInMainWorld('NativeSync', {
  status: () => ipcRenderer.invoke('sync:status'),
  setEnabled: (on) => ipcRenderer.invoke('sync:set-enabled', !!on),
  pair: (id) => ipcRenderer.invoke('sync:pair', String(id || '')),
  sync: (id) => ipcRenderer.invoke('sync:sync', String(id || '')),
  forget: (id) => ipcRenderer.invoke('sync:forget', String(id || '')),
  notifyChange: () => ipcRenderer.send('sync:local-change'),
  onEvent: (cb) => {
    if (typeof cb !== 'function') return;
    ipcRenderer.on('sync:event', (_e, payload) => {
      try { cb(payload); } catch (err) {}
    });
  }
});
