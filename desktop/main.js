const { app, BrowserWindow, Tray, Menu, nativeImage, Notification, dialog, shell, globalShortcut, ipcMain } = require('electron');
const path = require('node:path');
const fs = require('node:fs');
const os = require('node:os');
const crypto = require('node:crypto');
const lan = require('./lan.js');

const APP_NAME = '一笔勾消';
const HOTKEY = 'CommandOrControl+Alt+T';

let win = null;
let tray = null;
let quitting = false;
let shortcutOk = false;
const notifyTimers = new Map();

/* ---------- 版本号：读 package.json 的 version（如 1.3.0） ---------- */
function versionParts() {
  const m = String(app.getVersion() || '0.0.0').split('.').map(function (n) { return parseInt(n, 10) || 0; });
  return { major: m[0] || 0, minor: m[1] || 0, patch: m[2] || 0 };
}
function versionName() {
  const v = versionParts();
  return v.major + '.' + v.minor;
}
function versionCode() {
  const v = versionParts();
  return v.major * 10000 + v.minor * 100 + v.patch;
}

/* ---------- 页面所在目录：开发时读 ../app/www，打包后读 resources/www ---------- */
function wwwDir() {
  return app.isPackaged
    ? path.join(process.resourcesPath, 'www')
    : path.join(__dirname, '..', 'app', 'www');
}

/* ---------- 从主进程调用页面里的回调 ---------- */
function callPage(fn, arg) {
  if (!win || win.isDestroyed()) return;
  const code = 'window.' + fn + ' && window.' + fn + '(' + JSON.stringify(arg) + ');';
  win.webContents.executeJavaScript(code).catch(function () {});
}

function sendUpdate(msg) {
  if (!win || win.isDestroyed()) return;
  const code = 'window.onUpdateEvent && window.onUpdateEvent(' + JSON.stringify(JSON.stringify(msg)) + ');';
  win.webContents.executeJavaScript(code).catch(function () {});
}

/* ---------- 窗口 ---------- */
function createWindow() {
  win = new BrowserWindow({
    width: 1180,
    height: 820,
    minWidth: 900,
    minHeight: 620,
    title: APP_NAME,
    icon: path.join(__dirname, 'icon.png'),
    backgroundColor: '#f4f2f8',
    autoHideMenuBar: true,
    show: false,
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
      spellcheck: false
    }
  });
  win.once('ready-to-show', function () { win.show(); });
  win.loadFile(path.join(wwwDir(), 'index.html'));
  win.on('close', function (e) {
    if (!quitting) { e.preventDefault(); win.hide(); }
  });
  win.webContents.setWindowOpenHandler(function (details) {
    if (/^https?:\/\//i.test(details.url)) shell.openExternal(details.url).catch(function () {});
    return { action: 'deny' };
  });
}

function showWindow() {
  if (!win) return;
  if (win.isMinimized()) win.restore();
  win.show();
  win.focus();
}

function focusCapture() {
  showWindow();
  setTimeout(function () {
    if (!win || win.isDestroyed()) return;
    win.webContents.executeJavaScript(
      "(function(){var el=document.getElementById('taskInput');if(el){el.focus();}}());"
    ).catch(function () {});
  }, 120);
}

/* ---------- 托盘 ---------- */
function traySync() {
  if (!lanState.enabled) { showWindow(); return; }
  lanRunSync('', true).then(function (r) {
    if (win && win.isVisible()) return;
    let msg;
    if (r.ok) {
      const changed = (r.results || []).reduce(function (n, x) { return n + (x.changed || 0); }, 0);
      msg = changed > 0 ? '已同步，更新 ' + changed + ' 项' : '已是最新';
    } else {
      msg = '同步失败：' + (r.error || '未知原因');
    }
    try { new Notification({ title: APP_NAME, body: msg, icon: path.join(__dirname, 'icon.png') }).show(); } catch (err) {}
  }).catch(function () {});
}

function createTray() {
  const img = nativeImage.createFromPath(path.join(__dirname, 'icon.png')).resize({ width: 16, height: 16 });
  tray = new Tray(img);
  tray.setToolTip(APP_NAME);
  tray.setContextMenu(Menu.buildFromTemplate([
    { label: '打开一笔勾消', click: showWindow },
    { label: '记录一件事（' + (process.platform === 'win32' ? 'Ctrl+Alt+T' : HOTKEY) + '）', click: focusCapture },
    { type: 'separator' },
    { label: '立即同步到局域网设备', click: traySync },
    { type: 'separator' },
    { label: '退出', click: function () { quitting = true; app.quit(); } }
  ]));
  tray.on('click', function () {
    if (win && win.isVisible() && win.isFocused()) win.hide();
    else showWindow();
  });
}

/* ---------- 截止提醒：主进程按页面算好的批次定时弹系统通知 ---------- */
function clearNotifyTimers() {
  notifyTimers.forEach(function (t) { clearTimeout(t); });
  notifyTimers.clear();
}

function fireBatch(batch) {
  if (!Notification.isSupported()) return;
  const items = Array.isArray(batch.items) ? batch.items : [];
  let title;
  let body;
  if (batch.kind === 'B') {
    title = String(batch.head || (items.length + ' 条待办提醒'));
    body = items.map(function (it) {
      return String(it.title || '') + (it.text ? ' · ' + it.text : '');
    }).join('\n');
  } else {
    const one = items[0] || {};
    title = String(one.title || APP_NAME);
    body = String(one.text || '截止时间到了');
  }
  const n = new Notification({
    title: title,
    body: body.slice(0, 600),
    icon: path.join(__dirname, 'icon.png')
  });
  n.on('click', showWindow);
  n.show();
}

ipcMain.on('notify:sync', function (_e, raw) {
  let data = null;
  try { data = JSON.parse(raw); } catch (err) { return; }
  clearNotifyTimers();
  if (!data || !data.enabled || !Array.isArray(data.batches)) return;
  const now = Date.now();
  data.batches.forEach(function (b) {
    const at = Number(b.at) || 0;
    if (at <= now) return;
    const timer = setTimeout(function () {
      notifyTimers.delete(String(b.key));
      fireBatch(b);
    }, Math.min(at - now, 7 * 86400000));
    notifyTimers.set(String(b.key || at), timer);
  });
});

ipcMain.handle('notify:ask', function () {
  return true;
});

/* ---------- 版本 ---------- */
ipcMain.on('app:version', function (e) {
  e.returnValue = JSON.stringify({ versionName: versionName(), versionCode: versionCode() });
});

/* ---------- 备份导出 ---------- */
ipcMain.handle('backup:save', async function (_e, payload) {
  const name = (payload && payload.name) || 'todolist.json';
  const json = (payload && payload.json) || '{}';
  const result = await dialog.showSaveDialog(win, {
    title: '导出备份',
    defaultPath: path.join(app.getPath('documents'), name),
    filters: [{ name: 'JSON', extensions: ['json'] }]
  });
  if (result.canceled || !result.filePath) return '已取消导出';
  try {
    fs.writeFileSync(result.filePath, json, 'utf8');
    callPage('onBackupResult', '已保存到 ' + result.filePath);
    return '已保存到 ' + result.filePath;
  } catch (err) {
    callPage('onBackupResult', '保存失败：' + (err && err.message ? err.message : '未知错误'));
    return '保存失败';
  }
});

/* ---------- 应用内更新 ----------
   更新源还是页面传来的 update.json；桌面端只认其中可选的 windows 段：
   { "windows": { "versionCode": 1, "versionName": "1.4", "url": "...exe", "size": 123, "notes": "..." } }
   没有 windows 段就当没有桌面更新（避免把安卓包当桌面更新下载）。 */
ipcMain.on('update:check', async function (_e, feed, currentCode) {
  try {
    const ctrl = new AbortController();
    const timer = setTimeout(function () { ctrl.abort(); }, 15000);
    const res = await fetch(String(feed), { signal: ctrl.signal, cache: 'no-store' });
    clearTimeout(timer);
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const data = await res.json();
    const w = data && data.windows;
    if (!w || !w.url) { sendUpdate({ type: 'check', newer: false }); return; }
    const newer = Number(w.versionCode || 0) > Number(currentCode || 0);
    sendUpdate({
      type: 'check',
      newer: newer,
      versionCode: Number(w.versionCode || 0),
      versionName: String(w.versionName || ''),
      size: Number(w.size || 0),
      url: String(w.url || ''),
      notes: String(w.notes || '')
    });
  } catch (err) {
    sendUpdate({ type: 'error', message: '检查更新失败：' + (err && err.message ? err.message : '网络错误') });
  }
});

ipcMain.on('update:install', async function (_e, url, name) {
  try {
    const res = await fetch(String(url));
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const total = Number(res.headers.get('content-length')) || 0;
    const dir = path.join(os.tmpdir(), 'yibigouxiao-update');
    fs.mkdirSync(dir, { recursive: true });
    const safe = String(name || 'setup.exe').replace(/[\\/:*?"<>|]/g, '_');
    const file = path.join(dir, safe);
    const out = fs.createWriteStream(file);
    let got = 0;
    let lastSent = 0;
    let lastAt = 0;
    for await (const chunk of res.body) {
      out.write(chunk);
      got += chunk.length;
      const now = Date.now();
      if (total && (now - lastAt > 150)) {
        const percent = Math.min(99, Math.round(got / total * 100));
        if (percent !== lastSent) {
          lastSent = percent;
          lastAt = now;
          sendUpdate({ type: 'progress', percent: percent });
        }
      }
    }
    await new Promise(function (resolve) { out.end(resolve); });
    sendUpdate({ type: 'progress', percent: 100 });
    sendUpdate({ type: 'ready' });
    shell.openPath(file).catch(function () {});
  } catch (err) {
    sendUpdate({ type: 'error', message: '下载失败：' + (err && err.message ? err.message : '网络错误') });
  }
});

/* ---------- 局域网同步（与手机/另一台电脑直连，不经服务器） ----------
   传输在 lan.js：UDP 公告 + 51888 端口 HTTP。
   数据在页面里（IndexedDB），这里通过 window.__lanGetState / window.__lanApply 读写：
   对端推过来 → 让页面合并落库 → 返回合并后的全量给对端；本机拉取对端同理，再回推一次。 */
const LAN_PORT = lan.SYNC_PORT;
let lanState = { enabled: false, deviceId: '', deviceName: '', tokens: {} };
let lanDiscovery = null;
let lanServer = null;
let lanPeers = [];
let lanBusy = false;
let lanError = '';
const lanTimers = new Map();

function lanConfigPath() {
  return path.join(app.getPath('userData'), 'lan-sync.json');
}

function saveLanState() {
  try {
    fs.mkdirSync(path.dirname(lanConfigPath()), { recursive: true });
    fs.writeFileSync(lanConfigPath(), JSON.stringify(lanState, null, 2), 'utf8');
  } catch (err) {}
}

function loadLanState() {
  try {
    const raw = JSON.parse(fs.readFileSync(lanConfigPath(), 'utf8'));
    if (raw && typeof raw === 'object') {
      lanState.enabled = !!raw.enabled;
      lanState.deviceId = String(raw.deviceId || '');
      lanState.deviceName = String(raw.deviceName || '').trim().slice(0, 40);
      lanState.tokens = raw.tokens && typeof raw.tokens === 'object' ? raw.tokens : {};
    }
  } catch (err) {}
  if (!lanState.deviceId) lanState.deviceId = 'pc-' + crypto.randomBytes(6).toString('hex');
  if (!lanState.deviceName) lanState.deviceName = (os.hostname() || 'Windows 电脑').slice(0, 40);
  saveLanState();
}

function lanIp() {
  const ifs = os.networkInterfaces();
  const names = Object.keys(ifs);
  for (let i = 0; i < names.length; i++) {
    const list = ifs[names[i]] || [];
    for (let j = 0; j < list.length; j++) {
      const ni = list[j];
      if (ni && ni.family === 'IPv4' && !ni.internal && !/^169\.254\./.test(ni.address)) return ni.address;
    }
  }
  return '';
}

function lanErrText(errOrCode) {
  const code = String((errOrCode && errOrCode.code) || errOrCode || '');
  if (code === 'EADDRINUSE') return '端口 ' + LAN_PORT + ' 被占用，请关闭占用它的程序后重试';
  if (code === 'not_paired') return '尚未配对';
  if (code === 'offline') return '设备不在线';
  if (code === 'timeout' || code === 'aborted') return '连接超时';
  if (code === 'unauthorized') return '配对已失效，请重新配对';
  if (code === 'page') return '应用页面还没准备好';
  return code || '网络错误';
}

/* 调页面里的函数并拿回 JSON 结果（页面没就绪时返回 null） */
function pageEval(fnName, arg) {
  return new Promise(function (resolve) {
    if (!win || win.isDestroyed()) { resolve(null); return; }
    const js = 'Promise.resolve(window.' + fnName + ' && window.' + fnName + '(' +
      JSON.stringify(arg === undefined ? null : arg) + ')).then(function(v){return JSON.stringify(v===undefined?null:v);})';
    let done = false;
    const finish = function (v) { if (!done) { done = true; clearTimeout(timer); resolve(v); } };
    const timer = setTimeout(function () { finish(null); }, 15000);
    try {
      win.webContents.executeJavaScript(js, true).then(function (s) {
        try { finish(JSON.parse(s)); } catch (err) { finish(null); }
      }).catch(function () { finish(null); });
    } catch (err) { finish(null); }
  });
}

async function lanGetSnapshot() {
  const snap = await pageEval('__lanGetState');
  if (snap && Array.isArray(snap.tasks)) return snap;
  return null;
}

async function lanApplyRemote(remote) {
  const merged = await pageEval('__lanApply', remote);
  return merged && Array.isArray(merged.tasks) ? merged : null;
}

function lanTokenFor(peerId) {
  const t = lanState.tokens[peerId];
  return t && t.token ? String(t.token) : '';
}

function lanEmit(payload) {
  try { callPage('onSyncEvent', payload); } catch (err) {}
}

function lanBuildStatus() {
  const trusted = lanState.tokens || {};
  const online = {};
  lanPeers.forEach(function (p) { online[p.id] = p; });
  const ids = {};
  Object.keys(trusted).forEach(function (id) { ids[id] = true; });
  lanPeers.forEach(function (p) { ids[p.id] = true; });
  const peers = Object.keys(ids).map(function (id) {
    const t = trusted[id];
    const p = online[id];
    return {
      id: id,
      name: (p && p.name) || (t && t.name) || '未知设备',
      ip: p ? p.ip : '',
      port: p ? p.port : LAN_PORT,
      online: !!p,
      trusted: !!t
    };
  }).sort(function (a, b) {
    if (a.online !== b.online) return a.online ? -1 : 1;
    if (a.trusted !== b.trusted) return a.trusted ? -1 : 1;
    return String(a.name).localeCompare(String(b.name));
  });
  return {
    available: true,
    enabled: !!(lanDiscovery && lanServer),
    wanted: !!lanState.enabled,
    syncing: lanBusy,
    error: lanError,
    port: LAN_PORT,
    ip: lanIp(),
    deviceId: lanState.deviceId,
    deviceName: lanState.deviceName,
    peers: peers
  };
}

function lanEmitStatus() {
  lanEmit({ type: 'status', status: lanBuildStatus() });
}

async function lanStart() {
  if (lanDiscovery && lanServer) return;
  if (!lanDiscovery) {
    lanDiscovery = lan.createDiscovery({
      deviceId: lanState.deviceId,
      name: lanState.deviceName,
      port: LAN_PORT,
      udpPort: LAN_PORT,
      onPeers: function (list) {
        lanPeers = list || [];
        lanEmitStatus();
        lanPeers.forEach(function (p) {
          if (lanTokenFor(p.id)) lanSchedulePeer(p, 900);
        });
      }
    });
  }
  if (!lanServer) {
    lanServer = lan.createSyncServer({
      port: LAN_PORT,
      getInfo: function () {
        return { deviceId: lanState.deviceId, name: lanState.deviceName };
      },
      isTokenValid: function (token) {
        if (!token) return false;
        const keys = Object.keys(lanState.tokens);
        for (let i = 0; i < keys.length; i++) {
          const t = lanState.tokens[keys[i]];
          if (t && t.token === token) return true;
        }
        return false;
      },
      issueToken: function (info) {
        const token = lan.newToken();
        lanState.tokens[info.id] = { token: token, name: String(info.name || '设备').slice(0, 40), addedAt: Date.now() };
        saveLanState();
        lanEmitStatus();
        return token;
      },
      onPair: async function (info) {
        showWindow();
        const r = await dialog.showMessageBox(win, {
          type: 'question',
          buttons: ['允许', '拒绝'],
          defaultId: 1,
          cancelId: 1,
          noLink: true,
          title: '局域网同步',
          message: '「' + info.name + '」请求与这台电脑同步待办',
          detail: '允许后，对方可以查看并修改这台电脑上的待办内容。只有在你认识这台设备时才点「允许」。'
        });
        return r.response === 0;
      },
      getState: async function () {
        const snap = await lanGetSnapshot();
        if (!snap) throw new Error('page not ready');
        return snap;
      },
      applyRemote: async function (remote) {
        const merged = await lanApplyRemote(remote);
        if (!merged) throw new Error('page not ready');
        if (merged.changed > 0) {
          const from = remote && remote.deviceName ? String(remote.deviceName).slice(0, 40) : '其他设备';
          lanEmit({ type: 'notice', ok: true, message: '已同步「' + from + '」的更改，更新 ' + merged.changed + ' 项' });
        }
        return merged;
      }
    });
  }
  await lanDiscovery.start();
  try {
    await lanServer.start();
  } catch (err) {
    try { lanDiscovery.stop(); } catch (e) {}
    lanDiscovery = null;
    lanServer = null;
    throw err;
  }
}

async function lanStop() {
  lanTimers.forEach(function (t) { clearTimeout(t); });
  lanTimers.clear();
  lanPeers = [];
  if (lanDiscovery) {
    try { lanDiscovery.stop(); } catch (err) {}
    lanDiscovery = null;
  }
  if (lanServer) {
    const s = lanServer;
    lanServer = null;
    try { await s.stop(); } catch (err) {}
  }
}

function lanRequest(url, opts) {
  return new Promise(function (resolve, reject) {
    const ctrl = new AbortController();
    const timer = setTimeout(function () { ctrl.abort(); }, 10000);
    fetch(url, Object.assign({ signal: ctrl.signal, cache: 'no-store' }, opts || {})).then(function (res) {
      res.json().catch(function () { return null; }).then(function (data) {
        clearTimeout(timer);
        resolve({ ok: res.ok, status: res.status, data: data });
      });
    }).catch(function (err) {
      clearTimeout(timer);
      reject(err);
    });
  });
}

async function lanSyncPeer(peer) {
  const token = lanTokenFor(peer.id);
  if (!token) return { id: peer.id, name: peer.name, ok: false, error: 'not_paired' };
  const base = 'http://' + peer.ip + ':' + peer.port;
  let r1;
  try {
    r1 = await lanRequest(base + '/state', { headers: { Authorization: 'Bearer ' + token } });
  } catch (err) {
    return { id: peer.id, name: peer.name, ok: false, error: (err && err.name === 'AbortError') ? 'timeout' : 'network' };
  }
  if (r1.status === 401) {
    delete lanState.tokens[peer.id];
    saveLanState();
    lanEmitStatus();
    return { id: peer.id, name: peer.name, ok: false, error: 'unauthorized' };
  }
  if (!r1.ok || !r1.data || !r1.data.state) {
    return { id: peer.id, name: peer.name, ok: false, error: 'HTTP ' + r1.status };
  }
  let merged;
  try {
    merged = await lanApplyRemote(r1.data.state);
  } catch (err) {
    merged = null;
  }
  if (!merged) return { id: peer.id, name: peer.name, ok: false, error: 'page' };
  const changed = Number(merged.changed) || 0;
  /* 把合并结果推回对端，让对方也拿到本机的改动 */
  try {
    const body = Object.assign({}, merged, { deviceName: lanState.deviceName });
    await lanRequest(base + '/sync', {
      method: 'POST',
      headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
      body: JSON.stringify(body)
    });
  } catch (err) {}
  return { id: peer.id, name: peer.name, ok: true, changed: changed, error: '' };
}

async function lanRunSync(peerId, manual) {
  if (lanBusy) return { ok: false, error: '正在同步中' };
  if (!lanState.enabled || !lanDiscovery) return { ok: false, error: '局域网同步未开启' };
  const targets = lanPeers.filter(function (p) {
    return lanTokenFor(p.id) && (!peerId || p.id === peerId);
  });
  if (!targets.length) {
    if (peerId) return { ok: false, error: lanTokenFor(peerId) ? 'offline' : 'not_paired' };
    return { ok: false, error: '没有在线的已配对设备' };
  }
  lanBusy = true;
  lanEmitStatus();
  const results = [];
  try {
    for (let i = 0; i < targets.length; i++) {
      results.push(await lanSyncPeer(targets[i]));
    }
  } finally {
    lanBusy = false;
    lanEmitStatus();
  }
  let totalChanged = 0;
  let okAny = false;
  results.forEach(function (r) {
    if (r.ok) {
      okAny = true;
      totalChanged += r.changed || 0;
      if (manual) {
        lanEmit({
          type: 'notice', ok: true,
          message: '已与 ' + r.name + ' 同步' + (r.changed ? '，更新 ' + r.changed + ' 项' : '，已是最新')
        });
      }
    } else if (manual) {
      lanEmit({ type: 'notice', ok: false, message: '与 ' + r.name + ' 同步失败：' + lanErrText(r.error) });
    }
  });
  if (okAny && totalChanged > 0 && !manual) {
    lanEmit({
      type: 'notice', ok: true,
      message: '已从局域网设备同步，更新 ' + totalChanged + ' 项'
    });
  }
  return {
    ok: okAny,
    error: okAny ? '' : lanErrText(results[0] && results[0].error),
    results: results.map(function (r) {
      return { id: r.id, name: r.name, ok: r.ok, changed: r.changed || 0, error: r.error ? lanErrText(r.error) : '' };
    })
  };
}

function lanSchedulePeer(peer, delay) {
  if (!lanState.enabled) return;
  const prev = lanTimers.get(peer.id);
  if (prev) clearTimeout(prev);
  const t = setTimeout(function () {
    lanTimers.delete(peer.id);
    if (!lanState.enabled || lanBusy) return;
    lanRunSync(peer.id, false).catch(function () {});
  }, delay || 1500);
  if (t.unref) t.unref();
  lanTimers.set(peer.id, t);
}

async function lanPair(peerId) {
  const peer = lanPeers.filter(function (p) { return p.id === peerId; })[0];
  if (!peer) return { ok: false, error: '设备不在线' };
  if (lanTokenFor(peerId)) return { ok: true, already: true };
  const base = 'http://' + peer.ip + ':' + peer.port;
  let r;
  try {
    r = await lanRequest(base + '/pair/request', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ id: lanState.deviceId, name: lanState.deviceName })
    });
  } catch (err) {
    return { ok: false, error: '连不上对方（' + lanErrText((err && err.name === 'AbortError') ? 'timeout' : 'network') + '）' };
  }
  if (r.status === 403) return { ok: false, error: '对方拒绝了配对' };
  if (!r.ok || !r.data || !r.data.token) return { ok: false, error: '配对失败（HTTP ' + r.status + '）' };
  lanState.tokens[peerId] = { token: String(r.data.token), name: String(peer.name || '').slice(0, 40), addedAt: Date.now() };
  saveLanState();
  lanEmitStatus();
  lanSchedulePeer(peer, 200);
  return { ok: true };
}

ipcMain.handle('sync:status', function () {
  return lanBuildStatus();
});

ipcMain.handle('sync:set-enabled', async function (_e, on) {
  const want = !!on;
  lanError = '';
  if (want) {
    lanState.enabled = true;
    saveLanState();
    try {
      await lanStart();
    } catch (err) {
      lanError = lanErrText(err);
      lanState.enabled = false;
      saveLanState();
      await lanStop();
    }
  } else {
    lanState.enabled = false;
    saveLanState();
    await lanStop();
  }
  lanEmitStatus();
  if (lanState.enabled) {
    lanPeers.forEach(function (p) {
      if (lanTokenFor(p.id)) lanSchedulePeer(p, 400);
    });
  }
  return lanBuildStatus();
});

ipcMain.handle('sync:pair', async function (_e, id) {
  const r = await lanPair(String(id || ''));
  lanEmitStatus();
  return r;
});

ipcMain.handle('sync:sync', async function (_e, id) {
  const r = await lanRunSync(String(id || ''), true);
  lanEmitStatus();
  return r;
});

ipcMain.handle('sync:forget', async function (_e, id) {
  delete lanState.tokens[String(id || '')];
  saveLanState();
  lanEmitStatus();
  return lanBuildStatus();
});

ipcMain.on('sync:local-change', function () {
  if (!lanState.enabled || !lanDiscovery) return;
  const trusted = lanPeers.filter(function (p) { return !!lanTokenFor(p.id); });
  trusted.forEach(function (p) { lanSchedulePeer(p, 1800); });
});

/* ---------- 开机自启（仅打包后的正式安装版） ---------- */
function applyAutoLaunch() {
  if (!app.isPackaged) return;
  try {
    app.setLoginItemSettings({ openAtLogin: true, path: app.getPath('exe') });
  } catch (err) {}
}

/* ---------- 单实例 ---------- */
if (!app.requestSingleInstanceLock()) {
  app.quit();
} else {
  app.on('second-instance', function () { showWindow(); });

  app.whenReady().then(function () {
    if (process.platform === 'win32') app.setAppUserModelId('com.sheenlee.todolist');
    loadLanState();
    createWindow();
    createTray();
    applyAutoLaunch();
    shortcutOk = globalShortcut.register(HOTKEY, focusCapture);
    if (!shortcutOk) {
      console.warn('全局快捷键注册失败：' + HOTKEY);
    }
    /* 页面数据就绪后再起局域网服务：同步接口需要问页面要数据 */
    win.webContents.once('did-finish-load', function () {
      if (!lanState.enabled) { lanEmitStatus(); return; }
      lanStart().then(function () {
        lanEmitStatus();
      }).catch(function (err) {
        lanError = lanErrText(err);
        lanState.enabled = false;
        saveLanState();
        lanEmitStatus();
      });
    });
  });

  app.on('window-all-closed', function () {
    /* 桌面版常驻托盘，不随窗口关闭退出 */
  });

  app.on('before-quit', function () {
    quitting = true;
  });

  app.on('will-quit', function () {
    globalShortcut.unregisterAll();
    clearNotifyTimers();
    lanStop().catch(function () {});
  });
}
