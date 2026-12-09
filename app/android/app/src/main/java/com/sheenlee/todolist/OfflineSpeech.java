package com.sheenlee.todolist;

import android.content.Context;
import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 离线中文识别模型（vosk-model-small-cn-0.22，解压后 65 MB）。
 *
 * 两条路：
 *  1. 主路走魔搭社区（ModelScope，阿里云国内 CDN）的复刻仓库，13 个文件逐个下载，
 *     每个文件按官方 zip 中央目录里的 CRC32 校验，实测整包 8~10 秒。
 *  2. 主路任何环节失败（仓库被删、文件被改、网络不通）就整段回退到 alphacephei 官方 zip，
 *     4 段并发 + 断点续传 + 整包 SHA-256 校验。
 *
 * 为什么不再只用官方源：官方在德国，国内单连接只有 100 KB/s 出头，44 MB 要跑 4~6 分钟，
 * 而且老实现一旦断流就删掉 .part 从头再来。
 */
final class OfflineSpeech {
    private static final String NAME = "vosk-model-small-cn-0.22";

    /* ---------------- 主源：魔搭社区镜像 ---------------- */

    private static final String MIRROR = "https://www.modelscope.cn/models/shuai1618/vosk-model-small-cn/resolve/master/";

    /** 与官方 zip 中央目录逐字节一致（CRC32 已核对）。path / 字节数 / crc32 */
    private static final Entry[] MIRROR_FILES = {
            new Entry("am/final.mdl", 15901896L, "921126f8"),
            new Entry("graph/Gr.fst", 26082259L, "f9a9b533"),
            new Entry("graph/HCLr.fst", 16158762L, "ba9c380a"),
            new Entry("ivector/final.ie", 9927287L, "8f1198bf"),
            new Entry("ivector/final.dubm", 168048L, "e2c6dcb6"),
            new Entry("ivector/final.mat", 44975L, "125d24a4"),
            new Entry("ivector/global_cmvn.stats", 1090L, "a4480510"),
            new Entry("conf/model.conf", 289L, "adb0ce38"),
            new Entry("graph/disambig_tid.int", 234L, "afc5feb4"),
            new Entry("conf/mfcc.conf", 153L, "ba7bc5b3"),
            new Entry("ivector/splice.conf", 35L, "c1955a83"),
            new Entry("graph/phones/word_boundary.int", 7161L, "7b7b4e6e"),
            new Entry("ivector/online_cmvn.conf", 0L, "00000000"),
    };
    private static final long MIRROR_BYTES = 68292189L;
    private static final int MIRROR_THREADS = 4;

    /* ---------------- 兜底：官方 zip ---------------- */

    private static final String SOURCE = "https://alphacephei.com/vosk/models/" + NAME + ".zip";
    private static final String SHA256 = "3af8b0e7e0f835ae9d414ce5df580237a3cfb08d586c9fbbb0f7ff29ad5b14ba";
    static final long ARCHIVE_BYTES = 43898754L;
    private static final int CHUNKS = 4;
    private static final int MAX_ATTEMPT = 4;

    private final File root;
    private volatile long stageTotal = MIRROR_BYTES;
    private volatile boolean paused;
    /** 在途连接：暂停时全部掐掉，工作线程才能立刻停下来 */
    private final Set<HttpURLConnection> live = Collections.synchronizedSet(new HashSet<HttpURLConnection>());

    OfflineSpeech(Context context) { root = new File(context.getFilesDir(), "speech-model"); }
    boolean ready() { return new File(root, "ready").isFile(); }

    /** 当前阶段要下的总字节数：走镜像 65 MB，回退官方 zip 44 MB，用于算剩余时间。 */
    long stageTotal() { return stageTotal; }

    /** 暂停：断开在途连接；已下分片全留着，下次下载从断点续。 */
    void pause() {
        paused = true;
        synchronized (live) {
            for (HttpURLConnection connection : live) {
                try { connection.disconnect(); } catch (Exception ignored) {}
            }
            live.clear();
        }
    }

    boolean isPaused() { return paused; }

    /** 用户主动暂停，不算失败，不能触发回退官方源那一套 */
    static final class Paused extends Exception {
        Paused() { super("已暂停"); }
    }

    private static final class Entry {
        final String path; final long size; final String crc;
        Entry(String path, long size, String crc) { this.path = path; this.size = size; this.crc = crc; }
    }

    /**
     * @param progress (百分比, 平均速度 字节/秒)
     */
    synchronized void download(BiConsumer<Integer, Long> progress) throws Exception {
        if (ready()) return;
        paused = false;
        if (!root.mkdirs() && !root.isDirectory()) throw new IOException("无法创建模型目录");

        File model = new File(root, NAME);
        try {
            downloadMirror(model, progress);
        } catch (Paused stop) {
            throw stop;
        } catch (Exception mirrorError) {
            // 镜像不可用不代表没网，清干净退回官方包，别让残留文件把校验搞乱
            android.util.Log.w("OfflineSpeech", "镜像下载失败，回退官方源", mirrorError);
            deleteTree(model);
            downloadArchive(progress);
            return;
        }
        if (!new File(root, "ready").createNewFile()) throw new IOException("无法保存模型状态");
        // 上一次回退 zip 时可能留下分片，别让它白占十几兆
        dropArchiveParts();
        new File(root, "model.zip").delete();
    }

    /* ================= 主路：镜像逐文件下载 ================= */

    private void downloadMirror(File model, BiConsumer<Integer, Long> progress) throws Exception {
        if (!model.mkdirs() && !model.isDirectory()) throw new IOException("无法创建模型目录");
        stageTotal = MIRROR_BYTES;

        final AtomicLong done = new AtomicLong();
        List<Entry> pending = new ArrayList<>();
        for (Entry entry : MIRROR_FILES) {
            File dest = new File(model, entry.path);
            if (dest.isFile() && dest.length() == entry.size && crcOf(dest).equals(entry.crc)) {
                done.addAndGet(entry.size);
                continue;
            }
            if (dest.isFile()) dest.delete();
            File part = new File(dest.getPath() + ".part");
            long have = part.isFile() ? part.length() : 0;
            if (have > entry.size) { part.delete(); have = 0; }
            done.addAndGet(have);
            pending.add(entry);
        }
        if (pending.isEmpty()) { progress.accept(99, 0L); return; }

        // 大文件先排队，4 条连接并跑，小文件只当零头
        pending.sort(new Comparator<Entry>() {
            @Override public int compare(Entry a, Entry b) { return Long.compare(b.size, a.size); }
        });

        final long begin = System.currentTimeMillis() - Math.max(1L, done.get() / 4000000L) * 1000L;
        final AtomicLong lastTick = new AtomicLong();
        final Runnable emit = () -> {
            long now = System.currentTimeMillis();
            long previous = lastTick.get();
            if (now - previous < 400 || !lastTick.compareAndSet(previous, now)) return;
            long bytes = Math.min(done.get(), MIRROR_BYTES);
            int percent = (int) Math.min(99, bytes * 100 / MIRROR_BYTES);
            progress.accept(percent, bytes * 1000L / Math.max(1L, now - begin));
        };
        progress.accept((int) Math.min(99, done.get() * 100 / MIRROR_BYTES), 0L);

        final List<Entry> queue = new ArrayList<>(pending);
        final Exception[] failure = new Exception[1];
        Thread[] workers = new Thread[Math.min(MIRROR_THREADS, queue.size())];
        for (int i = 0; i < workers.length; i++) {
            workers[i] = new Thread(() -> {
                while (true) {
                    synchronized (failure) { if (failure[0] != null) return; }
                    Entry next;
                    synchronized (queue) {
                        if (queue.isEmpty()) return;
                        next = queue.remove(0);
                    }
                    try {
                        fetchMirror(model, next, done, emit);
                    } catch (Exception error) {
                        synchronized (failure) { if (failure[0] == null) failure[0] = error; }
                        return;
                    }
                }
            }, "model-mirror-" + i);
            workers[i].start();
        }
        for (Thread worker : workers) worker.join();
        if (failure[0] != null) throw failure[0];
        progress.accept(99, 0L);
    }

    private void fetchMirror(File model, Entry entry, AtomicLong done, Runnable emit) throws Exception {
        File dest = new File(model, entry.path);
        File part = new File(dest.getPath() + ".part");
        File parent = part.getParentFile();
        // 4 条线程可能同时给同一个目录 mkdirs，抢输的那条会拿到 false，得复查目录是否已就绪
        if (parent != null && !parent.isDirectory()) {
            parent.mkdirs();
            if (!parent.isDirectory()) throw new IOException("无法创建目录 " + entry.path);
        }

        if (entry.size == 0) {
            if (!part.exists() && !part.createNewFile()) throw new IOException("无法写入 " + entry.path);
        } else {
            long have = part.isFile() ? Math.min(part.length(), entry.size) : 0;
            for (int attempt = 1; attempt <= MAX_ATTEMPT && have < entry.size; attempt++) {
                if (paused) throw new Paused();
                try {
                    have = streamInto(MIRROR + entry.path, part, have, entry.size, done, emit);
                } catch (Paused stop) {
                    throw stop;
                } catch (Exception error) {
                    if (paused) throw new Paused();
                    if (attempt == MAX_ATTEMPT) throw error;
                    Thread.sleep(400L * attempt);
                    have = part.isFile() ? Math.min(part.length(), entry.size) : 0;
                }
            }
            if (!part.isFile() || part.length() != entry.size) throw new IOException("文件不完整：" + entry.path);
        }

        if (!crcOf(part).equals(entry.crc)) {
            long written = part.length();
            part.delete();
            done.addAndGet(-written);
            throw new IOException("校验失败：" + entry.path);
        }
        if (!part.renameTo(dest)) {
            dest.delete();
            if (!part.renameTo(dest)) throw new IOException("无法保存 " + entry.path);
        }
    }

    /** 断点续传写单个文件，返回已写好字节数。 */
    private long streamInto(String url, File part, long have, long size, AtomicLong done, Runnable emit) throws Exception {
        HttpURLConnection connection = open(url, have);
        live.add(connection);
        try {
            int code = connection.getResponseCode();
            if (code != 200 && code != 206) throw new IOException("HTTP " + code);
            boolean restart = code == 200 && have > 0;  // 服务器不认 Range，只能重来
            try (InputStream in = connection.getInputStream();
                 RandomAccessFile out = new RandomAccessFile(part, "rw")) {
                if (restart) { out.setLength(0); done.addAndGet(-have); have = 0; }
                out.seek(have);
                byte[] buffer = new byte[65536];
                int n;
                while (have < size) {
                    if (paused) throw new Paused();
                    n = in.read(buffer, 0, (int) Math.min(buffer.length, size - have));
                    if (n == -1) break;
                    out.write(buffer, 0, n);
                    have += n;
                    done.addAndGet(n);
                    emit.run();
                }
            }
            if (paused) throw new Paused();
            return have;
        } finally {
            live.remove(connection);
            connection.disconnect();
        }
    }

    /* ================= 兜底：官方 zip ================= */

    private void downloadArchive(BiConsumer<Integer, Long> progress) throws Exception {
        stageTotal = ARCHIVE_BYTES;
        long[] ranges = new long[CHUNKS + 1];
        for (int i = 0; i <= CHUNKS; i++) ranges[i] = ARCHIVE_BYTES * i / CHUNKS;

        final AtomicLong done = new AtomicLong();
        for (int i = 0; i < CHUNKS; i++) {
            long limit = ranges[i + 1] - ranges[i];
            File part = archivePart(i);
            long have = part.isFile() ? part.length() : 0;
            if (have > limit) { part.delete(); have = 0; }
            done.addAndGet(have);
        }

        final long begin = System.currentTimeMillis() - Math.max(1L, done.get() / 120000L) * 1000L;
        final AtomicLong lastTick = new AtomicLong();
        final Runnable emit = () -> {
            long now = System.currentTimeMillis();
            long previous = lastTick.get();
            if (now - previous < 400 || !lastTick.compareAndSet(previous, now)) return;
            long bytes = Math.min(done.get(), ARCHIVE_BYTES);
            int percent = (int) Math.min(99, bytes * 100 / ARCHIVE_BYTES);
            progress.accept(percent, bytes * 1000L / Math.max(1L, now - begin));
        };
        progress.accept((int) Math.min(99, done.get() * 100 / ARCHIVE_BYTES), 0L);

        final Exception[] failure = new Exception[1];
        Thread[] workers = new Thread[CHUNKS];
        for (int i = 0; i < CHUNKS; i++) {
            final int index = i;
            final long from = ranges[i];
            final long to = ranges[i + 1];
            workers[i] = new Thread(() -> {
                try {
                    fetchChunk(index, from, to, done, emit);
                } catch (Exception error) {
                    synchronized (failure) { if (failure[0] == null) failure[0] = error; }
                }
            }, "offline-chunk-" + i);
            workers[i].start();
        }
        for (Thread worker : workers) worker.join();
        if (failure[0] != null) throw failure[0];

        File archive = new File(root, "model.zip");
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[65536];
        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(archive), 65536)) {
            for (int i = 0; i < CHUNKS; i++) {
                try (InputStream in = new BufferedInputStream(new FileInputStream(archivePart(i)), 65536)) {
                    for (int n; (n = in.read(buffer)) != -1; ) {
                        out.write(buffer, 0, n);
                        digest.update(buffer, 0, n);
                    }
                }
            }
        }
        if (archive.length() != ARCHIVE_BYTES) { archive.delete(); throw new IOException("模型大小不符"); }
        StringBuilder hash = new StringBuilder();
        for (byte value : digest.digest()) hash.append(String.format(Locale.ROOT, "%02x", value & 255));
        if (!hash.toString().equals(SHA256)) {
            archive.delete();
            dropArchiveParts();
            throw new IOException("模型校验失败");
        }

        progress.accept(99, 0L);
        File model = new File(root, NAME);
        deleteTree(model);
        try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(new FileInputStream(archive), 65536))) {
            String prefix = root.getCanonicalPath() + File.separator;
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                File file = new File(root, entry.getName()).getCanonicalFile();
                if (!file.getPath().startsWith(prefix)) throw new IOException("模型路径无效");
                if (entry.isDirectory()) {
                    file.mkdirs();
                } else {
                    file.getParentFile().mkdirs();
                    try (OutputStream out = new FileOutputStream(file)) {
                        for (int n; (n = zip.read(buffer)) != -1; ) out.write(buffer, 0, n);
                    }
                }
            }
        }
        if (!new File(root, "ready").createNewFile()) throw new IOException("无法保存模型状态");
        archive.delete();
        dropArchiveParts();
    }

    private File archivePart(int index) { return new File(root, "model.part" + index); }

    private void fetchChunk(int index, long from, long to, AtomicLong done, Runnable emit) throws Exception {
        File part = archivePart(index);
        long limit = to - from;
        for (int attempt = 1; attempt <= MAX_ATTEMPT; attempt++) {
            long have = part.isFile() ? part.length() : 0;
            if (have > limit) { part.delete(); done.addAndGet(-have); have = 0; }
            if (have == limit) return;
            if (paused) throw new Paused();

            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) new URL(SOURCE).openConnection();
                connection.setConnectTimeout(15000);
                connection.setReadTimeout(60000);
                connection.setRequestProperty("Range", "bytes=" + (from + have) + "-" + (to - 1));
                connection.setRequestProperty("User-Agent", "MyList-Android");
                connection.setUseCaches(false);
                live.add(connection);
                int code = connection.getResponseCode();
                if (code != 206 && !(code == 200 && from + have == 0)) throw new IOException("分块请求被拒绝(" + code + ")");

                byte[] buffer = new byte[32768];
                try (InputStream in = connection.getInputStream();
                     RandomAccessFile out = new RandomAccessFile(part, "rw")) {
                    out.seek(have);
                    int n;
                    while (have < limit) {
                        if (paused) throw new Paused();
                        n = in.read(buffer, 0, (int) Math.min(buffer.length, limit - have));
                        if (n == -1) break;
                        out.write(buffer, 0, n);
                        have += n;
                        done.addAndGet(n);
                        emit.run();
                    }
                }
            } catch (Paused stop) {
                throw stop;
            } catch (Exception error) {
                if (paused) throw new Paused();
                if (attempt == MAX_ATTEMPT) throw error;
                Thread.sleep(600L * attempt);
            } finally {
                if (connection != null) {
                    live.remove(connection);
                    connection.disconnect();
                }
            }
            if (part.isFile() && part.length() == limit) return;
            if (attempt == MAX_ATTEMPT) throw new IOException("下载中断，可重试");
        }
    }

    /* ================= 工具 ================= */

    /** 手动跟 302：HttpURLConnection 自动跟随会丢掉 Range 头，续传就白费了。 */
    private static HttpURLConnection open(String url, long from) throws IOException {
        String current = url;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection connection = (HttpURLConnection) new URL(current).openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(60000);
            connection.setUseCaches(false);
            connection.setRequestProperty("User-Agent", "MyList-Android");
            if (from > 0) connection.setRequestProperty("Range", "bytes=" + from + "-");
            int code = connection.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String location = connection.getHeaderField("Location");
                connection.disconnect();
                if (location == null) throw new IOException("重定向地址缺失");
                current = new URL(new URL(current), location).toString();
                continue;
            }
            return connection;
        }
        throw new IOException("重定向过多");
    }

    private static String crcOf(File file) throws IOException {
        CRC32 crc = new CRC32();
        byte[] buffer = new byte[65536];
        try (InputStream in = new BufferedInputStream(new FileInputStream(file), 65536)) {
            for (int n; (n = in.read(buffer)) != -1; ) crc.update(buffer, 0, n);
        }
        return String.format(Locale.ROOT, "%08x", crc.getValue());
    }

    private void dropArchiveParts() {
        for (int i = 0; i < CHUNKS; i++) archivePart(i).delete();
    }

    private static void deleteTree(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) deleteTree(child);
        }
        file.delete();
    }

    /* ================= 识别 ================= */

    String recognize(byte[] wav) throws Exception {
        if (!ready()) throw new IOException("请先下载离线中文模型");
        if (wav.length <= 44) throw new IOException("音频为空");
        try (Model model = new Model(new File(root, NAME).getPath());
             Recognizer recognizer = new Recognizer(model, 16000)) {
            StringBuilder text = new StringBuilder();
            for (int offset = 44; offset < wav.length; offset += 8000) {
                byte[] chunk = Arrays.copyOfRange(wav, offset, Math.min(offset + 8000, wav.length));
                if (recognizer.acceptWaveForm(chunk, chunk.length)) text.append(new JSONObject(recognizer.getResult()).optString("text"));
            }
            return text.append(new JSONObject(recognizer.getFinalResult()).optString("text")).toString().replace(" ", "");
        }
    }
}
