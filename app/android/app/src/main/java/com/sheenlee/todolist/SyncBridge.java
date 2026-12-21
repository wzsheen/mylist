package com.sheenlee.todolist;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 局域网直连同步（安卓端）。
 *
 * 和桌面端 desktop/lan.js + main.js 同一套协议：
 *   - UDP 51888：向组播 224.0.0.167 和子网广播地址发公告，互相发现，不用手输 IP；
 *   - TCP 51888：/ping、/pair/request、/state、/sync 四个接口，配对后凭 token 访问；
 *   - 数据仍在页面 IndexedDB 里：通过 window.__lanGetState / window.__lanApply 读写，
 *     页面合并落库后回传结果；本类只做传输、配对、调度。
 *
 * 桥方法全部以 JSON 字符串同步返回（安卓 @JavascriptInterface 不支持 Promise）；
 * 耗时操作（配对、同步）立即返回 {ok:true,pending:true}，结果通过 window.onSyncEvent 推送。
 */
public final class SyncBridge {

    private static final String APP_TAG = "yibigouxiao";
    private static final int PROTO_V = 1;
    private static final int SYNC_PORT = 51888;
    private static final String MULTICAST_ADDR = "224.0.0.167";
    private static final long PEER_TTL = 15000L;
    private static final long ANNOUNCE_MS = 3000L;
    private static final int MAX_BODY = 4 * 1024 * 1024;
    private static final String PREFS = "lan_sync";

    private static SyncBridge instance;

    public static synchronized SyncBridge get(Context ctx) {
        if (instance == null) instance = new SyncBridge(ctx.getApplicationContext());
        return instance;
    }

    private final Context app;
    private final SharedPreferences prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private final ScheduledExecutorService sched = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "lan-sched");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "lan-worker");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService httpPool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "lan-http-io");
        t.setDaemon(true);
        return t;
    });

    /* ---------- 持久化状态 ---------- */
    private volatile boolean wanted = false;
    private volatile String deviceId = "";
    private volatile String deviceName = "";
    private final Map<String, Token> tokens = new ConcurrentHashMap<>();

    /* ---------- 运行状态 ---------- */
    private final Object serviceLock = new Object();
    private final Object syncLock = new Object();
    private volatile boolean running = false;
    private volatile boolean lanBusy = false;
    private volatile String lanError = "";

    private volatile Activity activity;
    private volatile WebView webView;

    private MulticastSocket udp;
    private volatile boolean udpRunning = false;
    private Thread udpThread;
    private WifiManager.MulticastLock mcastLock;

    private volatile ServerSocket server;
    private volatile boolean serverRunning = false;
    private Thread acceptThread;

    private final Map<String, Peer> peers = new ConcurrentHashMap<>();
    private final Map<String, ScheduledFuture<?>> peerTimers = new ConcurrentHashMap<>();
    private ScheduledFuture<?> announceTask;
    private ScheduledFuture<?> pruneTask;

    /* ---------- 页面回调（evaluateJavascript 拿不到 Promise，用这个回传） ---------- */
    private final AtomicInteger evalSeq = new AtomicInteger(1000);
    private final Map<Integer, CompletableFuture<String>> evalWaiters = new ConcurrentHashMap<>();

    private final Object nativeCb = new Object() {
        @JavascriptInterface
        public void done(String id, String payload) {
            try {
                CompletableFuture<String> f = evalWaiters.remove(Integer.parseInt(id));
                if (f != null) f.complete(payload);
            } catch (Exception ignored) {
            }
        }
    };

    private SyncBridge(Context ctx) {
        this.app = ctx;
        this.prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        load();
    }

    /** 页面创建时挂上新的 Activity / WebView；进程内只保留一份服务，重建页面不丢连接 */
    public void attach(Activity act, WebView wv) {
        this.activity = act;
        this.webView = wv;
        if (wanted && !running) {
            worker.execute(() -> {
                synchronized (serviceLock) {
                    if (!wanted || running) return;
                    try {
                        startServices();
                    } catch (Exception e) {
                        lanError = errTextForBind(e);
                        wanted = false;
                        savePrefs();
                        stopServices();
                    }
                }
                emitStatus();
            });
        }
    }

    public Object callbackReceiver() {
        return nativeCb;
    }

    /* ====================== 对页面暴露的桥方法 ====================== */

    @JavascriptInterface
    public String status() {
        return buildStatus().toString();
    }

    @JavascriptInterface
    public String setEnabled(boolean on) {
        synchronized (serviceLock) {
            lanError = "";
            if (on) {
                wanted = true;
                savePrefs();
                try {
                    startServices();
                } catch (Exception e) {
                    lanError = errTextForBind(e);
                    wanted = false;
                    savePrefs();
                    stopServices();
                }
            } else {
                wanted = false;
                savePrefs();
                stopServices();
            }
        }
        emitStatus();
        if (wanted && running) {
            for (Peer p : peers.values()) {
                if (isTrusted(p.id)) schedulePeer(p.id, 400);
            }
        }
        return buildStatus().toString();
    }

    @JavascriptInterface
    public String pair(String id) {
        JSONObject out = new JSONObject();
        try {
            String pid = id == null ? "" : id.trim();
            Peer p = peers.get(pid);
            if (p == null) {
                out.put("ok", false);
                out.put("error", "设备不在线");
                return out.toString();
            }
            if (isTrusted(pid)) {
                out.put("ok", true);
                out.put("already", true);
                return out.toString();
            }
            out.put("ok", true);
            out.put("pending", true);
            worker.execute(() -> doPair(pid));
            return out.toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"操作失败\"}";
        }
    }

    @JavascriptInterface
    public String sync(String id) {
        JSONObject out = new JSONObject();
        try {
            String pid = id == null ? "" : id.trim();
            if (!isTrusted(pid)) {
                out.put("ok", false);
                out.put("error", "尚未配对");
                return out.toString();
            }
            if (peers.get(pid) == null) {
                out.put("ok", false);
                out.put("error", "设备不在线");
                return out.toString();
            }
            if (lanBusy) {
                out.put("ok", false);
                out.put("error", "正在同步中");
                return out.toString();
            }
            out.put("ok", true);
            out.put("pending", true);
            worker.execute(() -> doSync(pid, true));
            return out.toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"操作失败\"}";
        }
    }

    @JavascriptInterface
    public String forget(String id) {
        String pid = id == null ? "" : id.trim();
        tokens.remove(pid);
        savePrefs();
        emitStatus();
        return buildStatus().toString();
    }

    @JavascriptInterface
    public void notifyChange() {
        if (!wanted || !running) return;
        for (Peer p : peers.values()) {
            if (isTrusted(p.id)) schedulePeer(p.id, 1800);
        }
    }

    /* ====================== 配置读写 ====================== */

    private static final class Token {
        final String token;
        final String name;
        final long addedAt;

        Token(String token, String name, long addedAt) {
            this.token = token;
            this.name = name == null ? "" : name;
            this.addedAt = addedAt;
        }
    }

    private static final class Peer {
        final String id;
        final String name;
        final String ip;
        final int port;
        final long lastSeen;

        Peer(String id, String name, String ip, int port, long lastSeen) {
            this.id = id;
            this.name = name;
            this.ip = ip;
            this.port = port;
            this.lastSeen = lastSeen;
        }
    }

    private static final class HttpResult {
        final int status;
        final JSONObject data;

        HttpResult(int status, JSONObject data) {
            this.status = status;
            this.data = data;
        }
    }

    private static final class SyncResult {
        final String id;
        final String name;
        final boolean ok;
        final int changed;
        final String error;

        SyncResult(String id, String name, boolean ok, int changed, String error) {
            this.id = id;
            this.name = name;
            this.ok = ok;
            this.changed = changed;
            this.error = error;
        }
    }

    private void load() {
        wanted = prefs.getBoolean("enabled", false);
        deviceId = prefs.getString("deviceId", "");
        deviceName = prefs.getString("deviceName", "");
        tokens.clear();
        try {
            JSONObject ts = new JSONObject(prefs.getString("tokens", "{}"));
            JSONArray names = ts.names();
            if (names != null) {
                for (int i = 0; i < names.length(); i++) {
                    String id = names.getString(i);
                    JSONObject t = ts.optJSONObject(id);
                    if (t == null) continue;
                    String tok = t.optString("token", "");
                    if (tok.isEmpty()) continue;
                    tokens.put(id, new Token(tok, t.optString("name", "设备"), t.optLong("addedAt", 0)));
                }
            }
        } catch (Exception ignored) {
        }
        if (deviceId == null || deviceId.isEmpty()) deviceId = "android-" + randomHex(6);
        if (deviceName == null || deviceName.trim().isEmpty()) deviceName = defaultDeviceName();
        savePrefs();
    }

    private void savePrefs() {
        try {
            JSONObject ts = new JSONObject();
            for (Map.Entry<String, Token> e : tokens.entrySet()) {
                JSONObject t = new JSONObject();
                t.put("token", e.getValue().token);
                t.put("name", e.getValue().name);
                t.put("addedAt", e.getValue().addedAt);
                ts.put(e.getKey(), t);
            }
            prefs.edit()
                    .putBoolean("enabled", wanted)
                    .putString("deviceId", deviceId == null ? "" : deviceId)
                    .putString("deviceName", deviceName == null ? "" : deviceName)
                    .putString("tokens", ts.toString())
                    .apply();
        } catch (Exception ignored) {
        }
    }

    private String tokenFor(String peerId) {
        Token t = tokens.get(peerId);
        return t == null ? "" : t.token;
    }

    private boolean isTrusted(String peerId) {
        return peerId != null && tokens.containsKey(peerId);
    }

    private boolean isTokenValid(String token) {
        if (token == null || token.isEmpty()) return false;
        for (Token t : tokens.values()) {
            if (t.token.equals(token)) return true;
        }
        return false;
    }

    private static String newToken() {
        return randomHex(24);
    }

    private static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder(bytes * 2);
        for (byte x : b) sb.append(String.format(Locale.US, "%02x", x));
        return sb.toString();
    }

    private String defaultDeviceName() {
        try {
            if (Build.VERSION.SDK_INT >= 25) {
                String n = Settings.Global.getString(app.getContentResolver(), Settings.Global.DEVICE_NAME);
                if (n != null && !n.trim().isEmpty()) {
                    n = n.trim();
                    return n.length() > 40 ? n.substring(0, 40) : n;
                }
            }
        } catch (Exception ignored) {
        }
        String m = Build.MODEL == null ? "" : Build.MODEL.trim();
        if (m.isEmpty()) m = "安卓手机";
        return m.length() > 40 ? m.substring(0, 40) : m;
    }

    private String lanIp() {
        String fallback = "";
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (ni == null || !ni.isUp() || ni.isLoopback()) continue;
                String nn = ni.getName() == null ? "" : ni.getName().toLowerCase(Locale.US);
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                    String ip = a.getHostAddress();
                    if (ip == null || ip.startsWith("169.254.")) continue;
                    if (nn.startsWith("wlan") || nn.startsWith("eth") || nn.startsWith("ap")) return ip;
                    if (fallback.isEmpty()) fallback = ip;
                }
            }
        } catch (Exception ignored) {
        }
        return fallback;
    }

    /* ====================== 服务启停 ====================== */

    private void startServices() throws Exception {
        if (running) return;
        startUdp();
        try {
            startServer();
        } catch (Exception e) {
            stopUdp();
            throw e;
        }
        running = true;
        startTimers();
    }

    private void stopServices() {
        running = false;
        cancelTimers();
        for (ScheduledFuture<?> f : peerTimers.values()) f.cancel(false);
        peerTimers.clear();
        peers.clear();
        stopUdp();
        stopServer();
    }

    private void startUdp() throws Exception {
        MulticastSocket ds = new MulticastSocket(null);
        ds.setReuseAddress(true);
        ds.setBroadcast(true);
        try { ds.setTimeToLive(1); } catch (Exception ignored) {}
        ds.bind(new InetSocketAddress(SYNC_PORT));
        udp = ds;
        udpRunning = true;
        acquireMulticast(ds);
        udpThread = new Thread(this::udpLoop, "lan-udp");
        udpThread.setDaemon(true);
        udpThread.start();
    }

    private void acquireMulticast(MulticastSocket ds) {
        try {
            WifiManager wm = (WifiManager) app.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                mcastLock = wm.createMulticastLock("ybgx-lan");
                mcastLock.setReferenceCounted(false);
                mcastLock.acquire();
            }
        } catch (Exception ignored) {
        }
        try {
            InetAddress group = InetAddress.getByName(MULTICAST_ADDR);
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (ni == null || !ni.isUp() || ni.isLoopback() || !ni.supportsMulticast()) continue;
                try {
                    ds.joinGroup(new InetSocketAddress(group, SYNC_PORT), ni);
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void stopUdp() {
        udpRunning = false;
        MulticastSocket ds = udp;
        udp = null;
        if (ds != null) {
            try {
                ds.close();
            } catch (Exception ignored) {
            }
        }
        WifiManager.MulticastLock lock = mcastLock;
        mcastLock = null;
        if (lock != null) {
            try {
                lock.release();
            } catch (Exception ignored) {
            }
        }
    }

    private void startServer() throws Exception {
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress("0.0.0.0", SYNC_PORT));
        server = ss;
        serverRunning = true;
        acceptThread = new Thread(this::acceptLoop, "lan-http");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private void stopServer() {
        serverRunning = false;
        ServerSocket ss = server;
        server = null;
        if (ss != null) {
            try {
                ss.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void startTimers() {
        cancelTimers();
        announceTask = sched.scheduleAtFixedRate(() -> {
            if (running) announce();
        }, 0, ANNOUNCE_MS, TimeUnit.MILLISECONDS);
        pruneTask = sched.scheduleAtFixedRate(this::prunePeers, 3000, 3000, TimeUnit.MILLISECONDS);
    }

    private void cancelTimers() {
        if (announceTask != null) {
            announceTask.cancel(false);
            announceTask = null;
        }
        if (pruneTask != null) {
            pruneTask.cancel(false);
            pruneTask = null;
        }
    }

    /* ====================== UDP 发现 ====================== */

    private byte[] payload(boolean reply) {
        try {
            JSONObject o = new JSONObject();
            o.put("app", APP_TAG);
            o.put("v", PROTO_V);
            o.put("id", deviceId);
            o.put("name", deviceName);
            o.put("port", SYNC_PORT);
            o.put("reply", reply);
            return o.toString().getBytes(StandardCharsets.UTF_8);
        } catch (Exception e) {
            return new byte[0];
        }
    }

    private Set<String> broadcastTargets() {
        Set<String> out = new LinkedHashSet<>();
        out.add(MULTICAST_ADDR);
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (ni == null || !ni.isUp() || ni.isLoopback()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress b = ia.getBroadcast();
                    if (b instanceof Inet4Address) out.add(b.getHostAddress());
                }
            }
        } catch (Exception ignored) {
        }
        out.add("255.255.255.255");
        return out;
    }

    private void announce() {
        if (!udpRunning) return;
        byte[] data = payload(false);
        if (data.length == 0) return;
        for (String t : broadcastTargets()) {
            try {
                sendUdp(data, InetAddress.getByName(t), SYNC_PORT);
            } catch (Exception ignored) {
            }
        }
    }

    private void sendUdp(byte[] data, InetAddress addr, int port) {
        DatagramSocket ds = udp;
        if (ds == null || addr == null || port <= 0 || port > 65535) return;
        try {
            ds.send(new DatagramPacket(data, data.length, addr, port));
        } catch (Exception ignored) {
        }
    }

    private void udpLoop() {
        MulticastSocket ds = udp;
        if (ds == null) return;
        byte[] buf = new byte[4096];
        while (udpRunning && ds == udp) {
            try {
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                ds.receive(pkt);
                String txt = new String(pkt.getData(), pkt.getOffset(), pkt.getLength(), StandardCharsets.UTF_8);
                handleUdp(txt, pkt.getAddress(), pkt.getPort());
            } catch (Exception e) {
                if (!udpRunning) break;
            }
        }
    }

    private void handleUdp(String txt, InetAddress addr, int srcPort) {
        JSONObject o = parseObj(txt);
        if (o == null) return;
        if (!APP_TAG.equals(o.optString("app", ""))) return;
        if (o.optInt("v", 0) != PROTO_V) return;
        String id = o.optString("id", "");
        if (id.isEmpty() || id.equals(deviceId)) return;
        String name = o.optString("name", "未知设备");
        if (name.isEmpty()) name = "未知设备";
        if (name.length() > 40) name = name.substring(0, 40);
        int port = o.optInt("port", SYNC_PORT);
        if (port <= 0 || port > 65535) port = SYNC_PORT;
        String ip = addr == null ? "" : addr.getHostAddress();
        Peer prev = peers.get(id);
        Peer next = new Peer(id, name, ip, port, System.currentTimeMillis());
        peers.put(id, next);
        if (prev == null || !prev.name.equals(name) || !prev.ip.equals(ip) || prev.port != port) {
            emitStatus();
            for (Peer p : peers.values()) {
                if (isTrusted(p.id)) schedulePeer(p.id, 900);
            }
        }
        if (!o.optBoolean("reply", false)) {
            sendUdp(payload(true), addr, srcPort > 0 ? srcPort : SYNC_PORT);
        }
    }

    private void prunePeers() {
        long now = System.currentTimeMillis();
        boolean changed = false;
        for (Peer p : peers.values()) {
            if (now - p.lastSeen > PEER_TTL) {
                peers.remove(p.id);
                changed = true;
            }
        }
        if (changed) emitStatus();
    }

    /* ====================== 同步调度 ====================== */

    private void schedulePeer(final String peerId, long delayMs) {
        if (!wanted || !running) return;
        ScheduledFuture<?> prev = peerTimers.remove(peerId);
        if (prev != null) prev.cancel(false);
        ScheduledFuture<?> f = sched.schedule(() -> {
            peerTimers.remove(peerId);
            if (!wanted || !running || lanBusy) return;
            worker.execute(() -> doSync(peerId, false));
        }, delayMs, TimeUnit.MILLISECONDS);
        peerTimers.put(peerId, f);
    }

    private void doSync(final String peerId, final boolean manual) {
        List<Peer> targets = new ArrayList<>();
        synchronized (syncLock) {
            if (lanBusy) {
                if (manual) emitNotice(false, "同步失败：正在同步中");
                return;
            }
            if (!wanted || !running) {
                if (manual) emitNotice(false, "同步失败：局域网同步未开启");
                return;
            }
            boolean only = peerId != null && !peerId.isEmpty();
            if (only) {
                if (!isTrusted(peerId)) {
                    if (manual) emitNotice(false, "同步失败：" + errText("not_paired"));
                    return;
                }
                Peer p = peers.get(peerId);
                if (p == null) {
                    if (manual) emitNotice(false, "同步失败：" + errText("offline"));
                    return;
                }
                targets.add(p);
            } else {
                for (Peer p : peers.values()) {
                    if (isTrusted(p.id)) targets.add(p);
                }
            }
            if (targets.isEmpty()) {
                if (manual) emitNotice(false, "同步失败：没有在线的已配对设备");
                return;
            }
            lanBusy = true;
            emitStatus();
        }
        List<SyncResult> results = new ArrayList<>();
        try {
            for (Peer p : targets) results.add(syncPeer(p));
        } finally {
            lanBusy = false;
            emitStatus();
        }
        boolean okAny = false;
        int totalChanged = 0;
        for (SyncResult r : results) {
            if (r.ok) {
                okAny = true;
                totalChanged += r.changed;
                if (manual) {
                    emitNotice(true, "已与 " + r.name + " 同步" + (r.changed > 0 ? "，更新 " + r.changed + " 项" : "，已是最新"));
                }
            } else if (manual) {
                emitNotice(false, "与 " + r.name + " 同步失败：" + errText(r.error));
            }
        }
        if (okAny && totalChanged > 0 && !manual) {
            emitNotice(true, "已从局域网设备同步，更新 " + totalChanged + " 项");
        }
    }

    private SyncResult syncPeer(Peer p) {
        String token = tokenFor(p.id);
        String base = "http://" + p.ip + ":" + p.port;
        HttpResult r1;
        try {
            r1 = httpJson(base + "/state", "GET", token, null, 10000);
        } catch (Exception e) {
            return new SyncResult(p.id, p.name, false, 0, e instanceof SocketTimeoutException ? "timeout" : "network");
        }
        if (r1.status == 401) {
            tokens.remove(p.id);
            savePrefs();
            emitStatus();
            return new SyncResult(p.id, p.name, false, 0, "unauthorized");
        }
        JSONObject state = r1.data == null ? null : r1.data.optJSONObject("state");
        if (r1.status != 200 || state == null) {
            return new SyncResult(p.id, p.name, false, 0, "HTTP " + r1.status);
        }
        JSONObject merged = pageApply(state);
        if (merged == null) return new SyncResult(p.id, p.name, false, 0, "page");
        int changed = merged.optInt("changed", 0);
        try {
            JSONObject body = new JSONObject(merged.toString());
            body.put("deviceName", deviceName);
            httpJson(base + "/sync", "POST", token, body.toString(), 10000);
        } catch (Exception ignored) {
        }
        return new SyncResult(p.id, p.name, true, changed, "");
    }

    private void doPair(String peerId) {
        Peer p = peers.get(peerId);
        if (p == null) {
            emitNotice(false, "配对失败：设备不在线");
            return;
        }
        String base = "http://" + p.ip + ":" + p.port;
        HttpResult r;
        try {
            JSONObject req = new JSONObject();
            req.put("id", deviceId);
            req.put("name", deviceName);
            r = httpJson(base + "/pair/request", "POST", null, req.toString(), 60000);
        } catch (Exception e) {
            emitNotice(false, "配对失败：连不上对方（" + errText(e instanceof SocketTimeoutException ? "timeout" : "network") + "）");
            return;
        }
        if (r.status == 403) {
            emitNotice(false, "配对失败：对方拒绝了配对");
            return;
        }
        String token = r.data == null ? "" : r.data.optString("token", "");
        if (r.status != 200 || token.isEmpty()) {
            emitNotice(false, "配对失败（HTTP " + r.status + "）");
            return;
        }
        tokens.put(peerId, new Token(token, p.name, System.currentTimeMillis()));
        savePrefs();
        emitStatus();
        emitNotice(true, "配对成功");
        schedulePeer(peerId, 200);
    }

    /* ====================== HTTP 服务端 ====================== */

    private void acceptLoop() {
        ServerSocket ss = server;
        while (serverRunning && ss != null && !ss.isClosed()) {
            try {
                final Socket s = ss.accept();
                if (s == null) continue;
                httpPool.execute(() -> handleHttp(s));
            } catch (Exception e) {
                if (!serverRunning) break;
            }
        }
    }

    private void handleHttp(final Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(15000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();
            String reqLine = readLine(in);
            if (reqLine == null || reqLine.isEmpty()) return;
            String[] parts = reqLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0];
            String url = parts[1];
            int q = url.indexOf('?');
            if (q >= 0) url = url.substring(0, q);
            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int idx = line.indexOf(':');
                if (idx > 0) {
                    headers.put(line.substring(0, idx).trim().toLowerCase(Locale.US), line.substring(idx + 1).trim());
                }
            }
            int contentLength = 0;
            try {
                contentLength = Integer.parseInt(headers.getOrDefault("content-length", "0"));
            } catch (Exception ignored) {
            }
            if (contentLength < 0 || contentLength > MAX_BODY) {
                writeJson(out, 413, errObj("body too large"));
                return;
            }
            byte[] bodyBytes = new byte[contentLength];
            int read = 0;
            while (read < contentLength) {
                int n = in.read(bodyBytes, read, contentLength - read);
                if (n < 0) break;
                read += n;
            }
            String bodyStr = new String(bodyBytes, 0, read, StandardCharsets.UTF_8);

            if ("GET".equals(method) && "/ping".equals(url)) {
                JSONObject o = new JSONObject();
                o.put("app", APP_TAG);
                o.put("v", PROTO_V);
                o.put("deviceId", deviceId);
                o.put("name", deviceName);
                writeJson(out, 200, o);
                return;
            }
            if ("POST".equals(method) && "/pair/request".equals(url)) {
                JSONObject req = parseObj(bodyStr);
                String pid = req == null ? "" : req.optString("id", "");
                String pname = req == null ? "设备" : req.optString("name", "设备");
                if (pname.isEmpty()) pname = "设备";
                if (pname.length() > 40) pname = pname.substring(0, 40);
                if (pid.isEmpty()) {
                    writeJson(out, 400, errObj("missing id"));
                    return;
                }
                boolean ok = askPair(pname);
                if (!ok) {
                    writeJson(out, 403, errObj("denied"));
                    return;
                }
                String token = newToken();
                tokens.put(pid, new Token(token, pname, System.currentTimeMillis()));
                savePrefs();
                emitStatus();
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("token", token);
                writeJson(out, 200, o);
                return;
            }

            String auth = headers.getOrDefault("authorization", "");
            String token = "";
            if (auth.length() > 7 && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
                token = auth.substring(7).trim();
            }
            if (!isTokenValid(token)) {
                writeJson(out, 401, errObj("unauthorized"));
                return;
            }
            if ("GET".equals(method) && "/state".equals(url)) {
                JSONObject state = pageGetState();
                if (state == null) {
                    writeJson(out, 500, errObj("page not ready"));
                    return;
                }
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("state", state);
                writeJson(out, 200, o);
                return;
            }
            if ("POST".equals(method) && "/sync".equals(url)) {
                JSONObject remote = parseObj(bodyStr);
                if (remote == null) {
                    writeJson(out, 500, errObj("bad json"));
                    return;
                }
                JSONObject merged = pageApply(remote);
                if (merged == null) {
                    writeJson(out, 500, errObj("page not ready"));
                    return;
                }
                int changed = merged.optInt("changed", 0);
                if (changed > 0) {
                    String from = remote.optString("deviceName", "");
                    if (from.length() > 40) from = from.substring(0, 40);
                    if (from.isEmpty()) from = "其他设备";
                    emitNotice(true, "已同步「" + from + "」的更改，更新 " + changed + " 项");
                }
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("state", merged);
                writeJson(out, 200, o);
                return;
            }
            writeJson(out, 404, errObj("not found"));
        } catch (Exception ignored) {
        }
    }

    /** 对方发起配对时在手机上弹窗确认；只有本人点「允许」才发 token */
    private boolean askPair(String peerName) {
        final Activity act = activity;
        if (act == null || act.isFinishing()) return false;
        final boolean[] ok = {false};
        final CountDownLatch latch = new CountDownLatch(1);
        mainHandler.post(() -> {
            try {
                new AlertDialog.Builder(act)
                        .setTitle("局域网同步")
                        .setMessage("「" + peerName + "」请求与这台设备同步待办。\n\n允许后，对方可以查看并修改这台设备上的待办内容。只有在你认识这台设备时才点「允许」。")
                        .setPositiveButton("允许", (d, w) -> {
                            ok[0] = true;
                            latch.countDown();
                        })
                        .setNegativeButton("拒绝", (d, w) -> {
                            ok[0] = false;
                            latch.countDown();
                        })
                        .setCancelable(false)
                        .show();
            } catch (Exception e) {
                latch.countDown();
            }
        });
        try {
            latch.await(120, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        return ok[0];
    }

    private static String readLine(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int c;
        boolean any = false;
        while ((c = in.read()) != -1) {
            any = true;
            if (c == '\n') break;
            if (c != '\r') buf.write(c);
        }
        if (!any) return null;
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void writeJson(OutputStream out, int code, JSONObject obj) {
        try {
            byte[] body = obj.toString().getBytes(StandardCharsets.UTF_8);
            String head = "HTTP/1.1 " + code + " " + reasonPhrase(code) + "\r\n" +
                    "Content-Type: application/json; charset=utf-8\r\n" +
                    "Content-Length: " + body.length + "\r\n" +
                    "Cache-Control: no-store\r\n" +
                    "Connection: close\r\n\r\n";
            out.write(head.getBytes(StandardCharsets.UTF_8));
            out.write(body);
            out.flush();
        } catch (Exception ignored) {
        }
    }

    private static String reasonPhrase(int code) {
        switch (code) {
            case 200: return "OK";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 413: return "Payload Too Large";
            case 500: return "Internal Server Error";
            default: return "OK";
        }
    }

    private static JSONObject errObj(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", msg == null ? "error" : msg);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static JSONObject parseObj(String s) {
        if (s == null || s.isEmpty()) return null;
        try {
            return new JSONObject(s);
        } catch (Exception e) {
            return null;
        }
    }

    /* ====================== HTTP 客户端 ====================== */

    private HttpResult httpJson(String url, String method, String token, String body, int timeoutMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        try {
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setUseCaches(false);
            conn.setRequestMethod(method);
            if (token != null && !token.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + token);
            }
            if (body != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                }
            }
            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String txt = readAll(is);
            JSONObject data = null;
            if (txt != null && !txt.isEmpty()) {
                try {
                    data = new JSONObject(txt);
                } catch (Exception ignored) {
                }
            }
            return new HttpResult(code, data);
        } finally {
            conn.disconnect();
        }
    }

    private static String readAll(InputStream in) {
        if (in == null) return "";
        try (InputStream is = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) != -1) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    /* ====================== 页面数据读写 ====================== */

    private JSONObject pageGetState() {
        JSONObject v = pageEval("window.__lanGetState()", 15000);
        if (v == null || !(v.opt("tasks") instanceof JSONArray)) return null;
        return v;
    }

    private JSONObject pageApply(JSONObject remote) {
        if (remote == null) return null;
        JSONObject v = pageEval("window.__lanApply(JSON.parse(" + JSONObject.quote(remote.toString()) + "))", 15000);
        if (v == null || !(v.opt("tasks") instanceof JSONArray)) return null;
        return v;
    }

    private JSONObject pageEval(String expr, long timeoutMs) {
        final WebView wv = webView;
        if (wv == null) return null;
        int id = evalSeq.incrementAndGet();
        CompletableFuture<String> fut = new CompletableFuture<>();
        evalWaiters.put(id, fut);
        String js = "(function(){try{Promise.resolve().then(function(){return " + expr + ";})" +
                ".then(function(v){return JSON.stringify({ok:true,json:JSON.stringify(v===undefined?null:v)});}," +
                "function(e){return JSON.stringify({ok:false,error:String(e&&e.message||e)});})" +
                ".then(function(r){window.__lanNative&&window.__lanNative.done('" + id + "',r);});" +
                "}catch(e){try{window.__lanNative&&window.__lanNative.done('" + id + "',JSON.stringify({ok:false,error:String(e)}));}catch(_e){}}})();";
        mainHandler.post(() -> {
            try {
                wv.evaluateJavascript(js, null);
            } catch (Exception e) {
                fut.complete(null);
            }
        });
        try {
            String payload = fut.get(timeoutMs, TimeUnit.MILLISECONDS);
            if (payload == null) return null;
            JSONObject wrap = new JSONObject(payload);
            if (!wrap.optBoolean("ok", false)) return null;
            String inner = wrap.optString("json", "");
            if (inner.isEmpty() || "null".equals(inner)) return null;
            return new JSONObject(inner);
        } catch (Exception e) {
            return null;
        } finally {
            evalWaiters.remove(id);
        }
    }

    /* ====================== 状态与事件 ====================== */

    private JSONObject buildStatus() {
        JSONObject st = new JSONObject();
        try {
            Map<String, JSONObject> all = new LinkedHashMap<>();
            for (Map.Entry<String, Token> e : tokens.entrySet()) {
                JSONObject o = new JSONObject();
                o.put("id", e.getKey());
                String nm = e.getValue().name;
                o.put("name", nm == null || nm.isEmpty() ? "未知设备" : nm);
                o.put("ip", "");
                o.put("port", SYNC_PORT);
                o.put("online", false);
                o.put("trusted", true);
                all.put(e.getKey(), o);
            }
            for (Peer p : peers.values()) {
                JSONObject o = all.get(p.id);
                if (o == null) {
                    o = new JSONObject();
                    o.put("id", p.id);
                    o.put("trusted", false);
                    all.put(p.id, o);
                }
                o.put("name", p.name);
                o.put("ip", p.ip);
                o.put("port", p.port);
                o.put("online", true);
            }
            List<JSONObject> list = new ArrayList<>(all.values());
            Collections.sort(list, new Comparator<JSONObject>() {
                @Override
                public int compare(JSONObject a, JSONObject b) {
                    boolean ao = a.optBoolean("online"), bo = b.optBoolean("online");
                    if (ao != bo) return ao ? -1 : 1;
                    boolean at = a.optBoolean("trusted"), bt = b.optBoolean("trusted");
                    if (at != bt) return at ? -1 : 1;
                    return a.optString("name", "").compareTo(b.optString("name", ""));
                }
            });
            JSONArray arr = new JSONArray();
            for (JSONObject o : list) arr.put(o);
            st.put("available", true);
            st.put("enabled", running);
            st.put("wanted", wanted);
            st.put("syncing", lanBusy);
            st.put("error", lanError == null ? "" : lanError);
            st.put("port", SYNC_PORT);
            st.put("ip", lanIp());
            st.put("deviceId", deviceId);
            st.put("deviceName", deviceName);
            st.put("peers", arr);
        } catch (Exception ignored) {
        }
        return st;
    }

    private void emitStatus() {
        JSONObject p = new JSONObject();
        try {
            p.put("type", "status");
            p.put("status", buildStatus());
        } catch (Exception ignored) {
        }
        emitEvent(p);
    }

    private void emitNotice(boolean ok, String message) {
        JSONObject p = new JSONObject();
        try {
            p.put("type", "notice");
            p.put("ok", ok);
            p.put("message", message == null ? "" : message);
        } catch (Exception ignored) {
        }
        emitEvent(p);
    }

    private void emitEvent(JSONObject payload) {
        final WebView wv = webView;
        if (wv == null) return;
        final String js = "window.onSyncEvent && window.onSyncEvent(" + JSONObject.quote(payload.toString()) + ");";
        mainHandler.post(() -> {
            try {
                wv.evaluateJavascript(js, null);
            } catch (Exception ignored) {
            }
        });
    }

    private String errTextForBind(Exception e) {
        String msg = e == null ? "" : String.valueOf(e.getMessage());
        String low = msg == null ? "" : msg.toLowerCase(Locale.US);
        if (low.contains("eaddrinuse") || low.contains("address already in use") || low.contains("bind failed")) {
            return "端口 " + SYNC_PORT + " 被占用，请关闭占用它的程序后重试";
        }
        return msg == null || msg.isEmpty() ? "网络错误" : msg;
    }

    private String errText(String errOrCode) {
        String code = errOrCode == null ? "" : errOrCode;
        if (code.equals("not_paired")) return "尚未配对";
        if (code.equals("offline")) return "设备不在线";
        if (code.equals("timeout") || code.equals("aborted")) return "连接超时";
        if (code.equals("unauthorized")) return "配对已失效，请重新配对";
        if (code.equals("page")) return "应用页面还没准备好";
        if (code.equals("network")) return "网络错误";
        return code.isEmpty() ? "网络错误" : code;
    }
}
