const { app, BrowserWindow, Tray, Menu, nativeImage, Notification, dialog, shell, globalShortcut, ipcMain } = require('electron');
const path = require('node:path');
const fs = require('node:fs');
const os = require('node:os');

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
function createTray() {
  const img = nativeImage.createFromPath(path.join(__dirname, 'icon.png')).resize({ width: 16, height: 16 });
  tray = new Tray(img);
  tray.setToolTip(APP_NAME);
  tray.setContextMenu(Menu.buildFromTemplate([
    { label: '打开一笔勾消', click: showWindow },
    { label: '记录一件事（' + (process.platform === 'win32' ? 'Ctrl+Alt+T' : HOTKEY) + '）', click: focusCapture },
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
    createWindow();
    createTray();
    applyAutoLaunch();
    shortcutOk = globalShortcut.register(HOTKEY, focusCapture);
    if (!shortcutOk) {
      console.warn('全局快捷键注册失败：' + HOTKEY);
    }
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
  });
}
