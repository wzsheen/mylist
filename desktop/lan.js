'use strict';

/* 局域网直连：UDP 广播/组播做设备发现 + HTTP 做同步。
   思路照 LocalSend：同一网段内互相发公告包，谁在线谁就能被搜到，不用手输 IP。
   本文件只做传输与配对，数据读写通过 hooks 交给调用方（Electron 主进程再转给页面）。 */

const dgram = require('node:dgram');
const http = require('node:http');
const crypto = require('node:crypto');
const os = require('node:os');

const APP_TAG = 'yibigouxiao';
const PROTO_V = 1;
const SYNC_PORT = 51888;
const MULTICAST_ADDR = '224.0.0.167';
const PEER_TTL = 15000;
const ANNOUNCE_MS = 3000;
const MAX_BODY = 4 * 1024 * 1024;

/* 发公告的目标：组播地址 + 每个物理网卡的子网广播地址。
   组播常被路由器/AP 过滤，广播是兜底，两条都发。 */
function broadcastTargets() {
  const targets = [MULTICAST_ADDR];
  const ifs = os.networkInterfaces();
  Object.keys(ifs).forEach(function (name) {
    (ifs[name] || []).forEach(function (ni) {
      if (ni.family !== 'IPv4' || ni.internal) return;
      const ip = String(ni.address || '').split('.').map(Number);
      const mask = String(ni.netmask || '').split('.').map(Number);
      if (ip.length !== 4 || mask.length !== 4) return;
      const b = ip.map(function (o, i) { return (o & mask[i]) | (~mask[i] & 255); }).join('.');
      targets.push(b);
    });
  });
  return Array.from(new Set(targets));
}

/* ---------- 设备发现 ---------- */
function createDiscovery(opts) {
  const deviceId = String(opts.deviceId);
  const name = String(opts.name || 'Windows 电脑');
  const port = Number(opts.port) || SYNC_PORT;
  const udpPort = Number(opts.udpPort) || SYNC_PORT;
  const onPeers = typeof opts.onPeers === 'function' ? opts.onPeers : function () {};
  const peers = new Map();
  let sock = null;
  let timer = null;
  let closed = false;

  function payload(reply) {
    return Buffer.from(JSON.stringify({
      app: APP_TAG, v: PROTO_V, id: deviceId, name: name, port: port, reply: !!reply
    }));
  }

  function listPeers() {
    const now = Date.now();
    const out = [];
    peers.forEach(function (p) {
      if (now - p.lastSeen <= PEER_TTL) out.push({ id: p.id, name: p.name, ip: p.ip, port: p.port });
    });
    return out;
  }

  function announce() {
    if (!sock || closed) return;
    const buf = payload(false);
    broadcastTargets().forEach(function (addr) {
      try {
        sock.send(buf, 0, buf.length, udpPort, addr, function () {});
      } catch (e) {}
    });
  }

  function onMessage(msg, rinfo) {
    let p = null;
    try { p = JSON.parse(msg.toString('utf8')); } catch (e) { return; }
    if (!p || p.app !== APP_TAG || p.v !== PROTO_V || !p.id || p.id === deviceId) return;
    const now = Date.now();
    const prev = peers.get(p.id);
    const next = {
      id: String(p.id),
      name: String(p.name || '未知设备').slice(0, 40),
      ip: rinfo.address,
      port: Number(p.port) || SYNC_PORT,
      lastSeen: now
    };
    peers.set(next.id, next);
    if (!prev || prev.name !== next.name || prev.ip !== next.ip) onPeers(listPeers());
    if (!p.reply) {
      const r = payload(true);
      try {
        sock.send(r, 0, r.length, Number(rinfo.port) || udpPort, rinfo.address, function () {});
      } catch (e) {}
    }
  }

  function start() {
    return new Promise(function (resolve) {
      sock = dgram.createSocket({ type: 'udp4', reuseAddr: true });
      sock.on('error', function () {});
      sock.on('message', onMessage);
      sock.bind(udpPort, function () {
        try { sock.setBroadcast(true); } catch (e) {}
        try { sock.setMulticastTTL(1); } catch (e) {}
        try { sock.setMulticastLoopback(true); } catch (e) {}
        const ifs = os.networkInterfaces();
        Object.keys(ifs).forEach(function (n) {
          (ifs[n] || []).forEach(function (ni) {
            if (ni.family !== 'IPv4' || ni.internal) return;
            try { sock.addMembership(MULTICAST_ADDR, ni.address); } catch (e) {}
          });
        });
        try { sock.addMembership(MULTICAST_ADDR); } catch (e) {}
        announce();
        timer = setInterval(function () {
          announce();
          const before = peers.size;
          const now = Date.now();
          peers.forEach(function (p, id) {
            if (now - p.lastSeen > PEER_TTL) peers.delete(id);
          });
          if (peers.size !== before) onPeers(listPeers());
        }, ANNOUNCE_MS);
        if (timer.unref) timer.unref();
        resolve();
      });
    });
  }

  function stop() {
    closed = true;
    if (timer) clearInterval(timer);
    timer = null;
    peers.clear();
    if (sock) {
      try { sock.close(); } catch (e) {}
      sock = null;
    }
  }

  return {
    start: start,
    stop: stop,
    peers: listPeers,
    announce: announce
  };
}

/* ---------- HTTP 同步服务 ---------- */
function authToken(req) {
  const h = String(req.headers.authorization || '');
  const m = /^Bearer\s+(.+)$/.exec(h);
  return m ? m[1] : '';
}

function readBody(req) {
  return new Promise(function (resolve, reject) {
    let size = 0;
    const chunks = [];
    req.on('data', function (c) {
      size += c.length;
      if (size > MAX_BODY) { reject(new Error('body too large')); req.destroy(); return; }
      chunks.push(c);
    });
    req.on('end', function () {
      try { resolve(chunks.length ? JSON.parse(Buffer.concat(chunks).toString('utf8')) : {}); }
      catch (e) { reject(new Error('bad json')); }
    });
    req.on('error', reject);
  });
}

function json(res, code, obj) {
  const body = Buffer.from(JSON.stringify(obj));
  res.writeHead(code, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': body.length,
    'Cache-Control': 'no-store'
  });
  res.end(body);
}

/* hooks:
   getState()              -> Promise<snapshot>          当前数据（页面读 IndexedDB）
   applyRemote(remoteSnap) -> Promise<mergedSnapshot>     页面合并、落库，返回合并后全量
   onPair(info)            -> Promise<boolean>            电脑上让用户点「允许」
   isTokenValid(token)     -> boolean
   issueToken(info)        -> Promise<string>             生成并保存 token
   getInfo()               -> { deviceId, name }          ping 用 */
function createSyncServer(opts) {
  const hooks = opts || {};
  let server = null;

  async function handle(req, res) {
    const url = String(req.url || '/').split('?')[0];
    try {
      if (req.method === 'GET' && url === '/ping') {
        const info = hooks.getInfo ? await hooks.getInfo() : {};
        json(res, 200, { app: APP_TAG, v: PROTO_V, deviceId: info.deviceId || '', name: info.name || '' });
        return;
      }
      if (req.method === 'POST' && url === '/pair/request') {
        const body = await readBody(req);
        const info = { id: String(body.id || ''), name: String(body.name || '手机').slice(0, 40) };
        if (!info.id) { json(res, 400, { ok: false, error: 'missing id' }); return; }
        let ok = false;
        try { ok = !!(await hooks.onPair(info)); } catch (e) { ok = false; }
        if (!ok) { json(res, 403, { ok: false, error: 'denied' }); return; }
        const token = await hooks.issueToken(info);
        json(res, 200, { ok: true, token: token });
        return;
      }

      const token = authToken(req);
      if (!hooks.isTokenValid || !hooks.isTokenValid(token)) {
        json(res, 401, { ok: false, error: 'unauthorized' });
        return;
      }
      if (req.method === 'GET' && url === '/state') {
        const state = await hooks.getState();
        json(res, 200, { ok: true, state: state });
        return;
      }
      if (req.method === 'POST' && url === '/sync') {
        const remote = await readBody(req);
        const merged = await hooks.applyRemote(remote);
        json(res, 200, { ok: true, state: merged });
        return;
      }
      json(res, 404, { ok: false, error: 'not found' });
    } catch (err) {
      json(res, 500, { ok: false, error: String(err && err.message || 'server error') });
    }
  }

  function start() {
    return new Promise(function (resolve, reject) {
      server = http.createServer(function (req, res) {
        handle(req, res).catch(function () { try { res.destroy(); } catch (e) {} });
      });
      server.once('error', reject);
      server.listen(Number(opts.port) || SYNC_PORT, '0.0.0.0', function () {
        server.removeListener('error', reject);
        resolve();
      });
    });
  }

  function stop() {
    return new Promise(function (resolve) {
      if (!server) { resolve(); return; }
      const s = server;
      server = null;
      try {
        if (typeof s.closeAllConnections === 'function') s.closeAllConnections();
        s.close(function () { resolve(); });
      } catch (e) { resolve(); }
    });
  }

  return { start: start, stop: stop };
}

function newToken() {
  return crypto.randomBytes(24).toString('hex');
}

module.exports = {
  APP_TAG: APP_TAG,
  PROTO_V: PROTO_V,
  SYNC_PORT: SYNC_PORT,
  MULTICAST_ADDR: MULTICAST_ADDR,
  broadcastTargets: broadcastTargets,
  createDiscovery: createDiscovery,
  createSyncServer: createSyncServer,
  newToken: newToken
};
