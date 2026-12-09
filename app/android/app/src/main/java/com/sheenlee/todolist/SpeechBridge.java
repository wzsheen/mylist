package com.sheenlee.todolist;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.BufferedReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 语音桥：负责录音 + 把音频转发给用户配置的云端语音识别 API。
 *
 * 识别不再内置模型，而是由用户在设置里选择服务商（阿里云/讯飞/OpenAI Whisper/腾讯云）
 * 并填写密钥。所有 HTTP 请求都在原生层发起，彻底避开 WebView 的 CORS 限制。
 *
 * 前端只认 __speechEvent 上的 audio / result / error / end 事件。
 */
public class SpeechBridge {

    private static final String TAG = "SpeechBridge";
    private static final int REQ_AUDIO = 2801;
    private static final int SAMPLE_RATE = 16000;
    // 云端「一句话识别」上限 60 秒，留 5 秒余量；录音到点自动收尾
    private static final long MAX_RECORD_MS = 55000L;

    private final OfflineSpeech offline;
    private final AtomicBoolean downloading = new AtomicBoolean();
    private volatile String modelStatus = "";
    private volatile Thread job;

    @JavascriptInterface
    public String offlineStatus() {
        return offline.ready() ? "已下载 · 可离线识别" : modelStatus;
    }

    @JavascriptInterface
    public boolean offlineReady() { return offline.ready(); }

    @JavascriptInterface
    public void downloadOffline() {
        if (offline.ready()) return;
        if (downloading.get()) {
            if (!offline.isPaused()) return;
            // 刚暂停的线程可能还在收尾，等它彻底放手，免得两条线程同时写同一批分片
            Thread old = job;
            if (old != null) {
                try { old.join(4000L); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
            if (downloading.get()) return;
        }
        if (!downloading.compareAndSet(false, true)) return;
        modelStatus = "正在下载 0%";
        Thread worker = new Thread(() -> {
            try {
                offline.download((percent, speed) -> modelStatus = describeModel(percent, speed));
                modelStatus = "已下载 · 可离线识别";
            } catch (OfflineSpeech.Paused stop) {
                modelStatus = "已暂停 · 点继续";
            } catch (Exception error) {
                Log.e(TAG, "离线模型下载失败", error);
                modelStatus = "下载失败，可重试";
            } finally {
                downloading.set(false);
            }
        }, "offline-model");
        job = worker;
        worker.start();
    }

    /** 暂停：断开在途连接、保留已下分片，再点下载就从断点续。 */
    @JavascriptInterface
    public void pauseOffline() {
        if (offline.ready() || !downloading.get()) return;
        offline.pause();
        modelStatus = "已暂停 · 点继续";
    }

    /** 模型包不小，光给百分比看着像卡住了，带上速度和剩余时间。 */
    private String describeModel(int percent, long speed) {
        String head = "正在下载 " + percent + "%";
        if (speed <= 0) return head;
        long left = Math.max(0L, offline.stageTotal() * (100L - percent) / 100L);
        long seconds = left / Math.max(1L, speed);
        String eta = seconds >= 60 ? (seconds / 60) + " 分 " + (seconds % 60) + " 秒" : Math.max(0L, seconds) + " 秒";
        String rate = speed >= 1048576L
                ? String.format(Locale.ROOT, "%.1f MB/s", speed / 1048576.0)
                : Math.max(1L, Math.round(speed / 1024.0)) + " KB/s";
        return head + " · " + rate + " · 剩余 " + eta;
    }

    private final Activity activity;
    private final WebView webView;
    private final Handler main = new Handler(Looper.getMainLooper());

    private volatile AudioRecord recorder;
    private volatile Thread worker;
    private final AtomicBoolean recording = new AtomicBoolean(false);
    private volatile boolean pendingStart = false;

    public SpeechBridge(Activity activity, WebView webView) {
        this.activity = activity;
        this.offline = new OfflineSpeech(activity);
        this.webView = webView;
    }

    /* ---------------- 向 JS 推送事件 ---------------- */

    private void emit(JSONObject obj) {
        final String js = "window.__speechEvent&&window.__speechEvent(" + obj.toString() + ");";
        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    webView.evaluateJavascript(js, null);
                } catch (Exception e) {
                    Log.w(TAG, "evaluateJavascript failed", e);
                }
            }
        });
    }

    private void emitError(String msg) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "error");
            o.put("message", msg);
            emit(o);
        } catch (Exception ignored) {
        }
    }

    private void emitResult(String text) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "result");
            o.put("text", text == null ? "" : text);
            emit(o);
        } catch (Exception ignored) {
        }
    }

    private void emitEnd() {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "end");
            emit(o);
        } catch (Exception ignored) {
        }
    }

    /* ---------------- 暴露给 JS 的接口 ---------------- */

    @JavascriptInterface
    public boolean available() {
        return true;
    }

    @JavascriptInterface
    public String engineName() {
        return "cloud-api";
    }

    /** 正在录音、或正在等麦克风权限弹窗：此时小组件浮卡不能因为失焦就关掉 */
    public boolean isBusy() {
        return recording.get() || pendingStart;
    }

    /** 开始录音。结束后通过 audio 事件回传 WAV base64。 */
    @JavascriptInterface
    public void startRecording() {
        main.post(new Runnable() {
            @Override
            public void run() {
                beginRecording();
            }
        });
    }

    /** 停止录音。 */
    @JavascriptInterface
    public void stopRecording() {
        recording.set(false);
        AudioRecord ar = recorder;
        if (ar != null) {
            try {
                ar.stop();
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * 把 WAV base64 交给云端识别。
     * @param provider  aliyun / xunfei / openai / tencent
     * @param key       AppKey / AppID / SecretId / API Key（按服务商含义不同）
     * @param secret    Secret / APISecret / API Key / SecretKey
     * @param base64    音频 WAV 的 base64（16kHz 16bit 单声道）
     */
    @JavascriptInterface
    public void recognize(final String provider, final String key, final String secret, final String base64) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String text = doRecognize(provider, key, secret, base64);
                    if (text != null && text.length() > 0) {
                        emitResult(text);
                    } else {
                        emitError("没有识别到内容");
                    }
                } catch (Throwable e) {
                    Log.e(TAG, "recognize failed", e);
                    emitError("识别失败：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
                }
            }
        }, "cloud-asr").start();
    }

    public void release() {
        recording.set(false);
        AudioRecord ar = recorder;
        if (ar != null) {
            try {
                ar.stop();
                ar.release();
            } catch (Exception ignored) {
            }
            recorder = null;
        }
        Thread t = worker;
        if (t != null) {
            t.interrupt();
            worker = null;
        }
    }

    public void onPermissionResult(int requestCode, int[] grantResults) {
        if (requestCode != REQ_AUDIO) return;
        boolean granted = grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (!granted) {
            pendingStart = false;
            emitError("没有麦克风权限，无法录音");
            return;
        }
        if (pendingStart) {
            pendingStart = false;
            main.post(new Runnable() {
                @Override
                public void run() {
                    startWorker();
                }
            });
        }
    }

    /* ---------------- 录音 ---------------- */

    private boolean hasAudioPermission() {
        return ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void beginRecording() {
        if (recording.get()) return;
        if (!hasAudioPermission()) {
            pendingStart = true;
            ActivityCompat.requestPermissions(
                    activity, new String[]{Manifest.permission.RECORD_AUDIO}, REQ_AUDIO);
            return;
        }
        startWorker();
    }

    private void startWorker() {
        if (recording.get()) return;
        recording.set(true);
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                doRecord();
            }
        }, "speech-recorder");
        worker.start();
    }

    private void doRecord() {
        AudioRecord ar = null;
        ByteArrayOutputStream pcm = new ByteArrayOutputStream();
        try {
            int minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufSize = Math.max(minBuf, SAMPLE_RATE / 10);
            ar = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    bufSize * 4);
            if (ar.getState() != AudioRecord.STATE_INITIALIZED) {
                emitError("麦克风初始化失败，可能被其他应用占用");
                return;
            }
            recorder = ar;
            ar.startRecording();

            short[] buf = new short[bufSize];
            long startMs = System.currentTimeMillis();
            while (recording.get()) {
                if (System.currentTimeMillis() - startMs >= MAX_RECORD_MS) break;
                int n = ar.read(buf, 0, buf.length);
                if (n <= 0) {
                    if (n == AudioRecord.ERROR_INVALID_OPERATION || n == AudioRecord.ERROR_BAD_VALUE) break;
                    continue;
                }
                byte[] little = new byte[n * 2];
                for (int i = 0; i < n; i++) {
                    little[i * 2] = (byte) (buf[i] & 0xFF);
                    little[i * 2 + 1] = (byte) ((buf[i] >> 8) & 0xFF);
                }
                pcm.write(little, 0, little.length);
            }

            byte[] pcmBytes = pcm.toByteArray();
            if (pcmBytes.length < SAMPLE_RATE * 2 / 5) { // 少于约 0.2 秒
                emitError("没有听到声音，请靠近麦克风再说一次");
                emitEnd();
                return;
            }
            byte[] wav = AsrClient.pcmToWav(pcmBytes, SAMPLE_RATE, 1, 16);
            String b64 = Base64.encodeToString(wav, Base64.NO_WRAP);
            try {
                JSONObject o = new JSONObject();
                o.put("type", "audio");
                o.put("base64", b64);
                o.put("sampleRate", SAMPLE_RATE);
                emit(o);
            } catch (Exception ignored) {
            }
        } catch (Throwable e) {
            Log.e(TAG, "record failed", e);
            emitError("录音失败：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
        } finally {
            if (ar != null) {
                try { ar.stop(); } catch (Exception ignored) { }
                try { ar.release(); } catch (Exception ignored) { }
            }
            recorder = null;
            recording.set(false);
            emitEnd();
        }
    }

    /* ---------------- 云端识别 ---------------- */

    private String doRecognize(String provider, String key, String secret, String base64) throws Exception {
        return AsrClient.recognize(activity, provider, key, secret, base64);
    }
}
