package com.sheenlee.todolist;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;

import androidx.core.content.ContextCompat;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 小组件上的语音记录：前台服务直接录音 + 云端识别，全程不弹任何界面。
 *
 * 小组件本身（RemoteViews）不能录也不能打字，但「按下麦克风 → 录音 → 识别 → 落库 → 重绘」
 * 这条链路可以在后台服务里完成，桌面卡片只需把自己画成「正在聆听」。
 */
public final class WidgetVoiceService extends Service {

    static final String ACTION_START = "com.sheenlee.todolist.widget.VOICE_START";
    static final String ACTION_STOP = "com.sheenlee.todolist.widget.VOICE_STOP";

    private static final String TAG = "WidgetVoice";
    private static final String CHANNEL = "widget_voice";
    private static final int NOTIFICATION_ID = 4310;

    /* 录音参数与 App 内一致：16kHz / 16bit / 单声道 */
    private static final int SAMPLE_RATE = 16000;
    private static final long MAX_RECORD_MS = 20000L;
    private static final long NO_SPEECH_TIMEOUT_MS = 8000L;
    private static final long SILENCE_STOP_MS = 1200L;
    private static final int SPEECH_RMS = 900;
    private static final int SILENCE_RMS = 500;

    private final AtomicBoolean recording = new AtomicBoolean(false);
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile AudioRecord recorder;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();

        // 已经按 startForegroundService 拉起来了，5 秒内不 startForeground 系统会直接杀进程，
        // 所以这一步放在所有分支之前，后面再判断能不能真的录
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) {
            startInForeground();
        }

        if (ACTION_STOP.equals(action)) {
            stopRecording();
            return START_NOT_STICKY;
        }
        if (recording.get()) return START_NOT_STICKY;

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            hint("先在 App 里允许麦克风");
            finish();
            return START_NOT_STICKY;
        }
        if (!WidgetStore.speechReady(this)) {
            hint("先在 App 里设置语音识别");
            finish();
            return START_NOT_STICKY;
        }

        WidgetStore.setHint(this, "");
        WidgetStore.setListening(this, true);
        QuickWidget.renderAll(this);
        startRecording();
        return START_NOT_STICKY;
    }

    /* ---------------- 前台通知 ---------------- */

    private void startInForeground() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null && Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL, getString(R.string.widget_channel), NotificationManager.IMPORTANCE_LOW);
            channel.setSound(null, null);
            channel.setShowBadge(false);
            manager.createNotificationChannel(channel);
        }

        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent tap = PendingIntent.getActivity(this, 210, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Notification notification = new Notification.Builder(this, CHANNEL)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(getString(R.string.widget_listening))
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentIntent(tap)
                .setOngoing(true)
                .build();

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    /* ---------------- 录音 ---------------- */

    private void startRecording() {
        if (!recording.compareAndSet(false, true)) return;
        new Thread(this::doRecord, "widget-voice").start();
        startRipple();
    }

    /* 聆听中的水波纹 + 边框流光：桌面上没有动画引擎，只能自己按帧重画。
       120ms 一帧 × 8 帧 ≈ 每秒一圈水波；流光 24 格，约 2.9 秒转一圈（刻意比水波慢）。 */
    private final Runnable rippleTick = new Runnable() {
        @Override
        public void run() {
            if (!recording.get()) return;
            QuickWidget.ripplePhase = (QuickWidget.ripplePhase + 1) % 8;
            QuickWidget.glowPhase = (QuickWidget.glowPhase + 1) % WidgetGlow.STEPS;
            QuickWidget.renderAll(WidgetVoiceService.this);
            main.postDelayed(this, 120);
        }
    };

    private void startRipple() {
        main.removeCallbacks(rippleTick);
        main.postDelayed(rippleTick, 120);
    }

    private void stopRipple() {
        main.removeCallbacks(rippleTick);
    }

    private void stopRecording() {
        if (!recording.get()) {
            finish();
            return;
        }
        AudioRecord ar = recorder;
        recording.set(false);
        if (ar != null) {
            try {
                ar.stop();
            } catch (Exception ignored) {
            }
        }
        stopRipple();
    }

    private void doRecord() {
        AudioRecord ar = null;
        ByteArrayOutputStream pcm = new ByteArrayOutputStream();
        try {
            int minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufSize = Math.max(minBuf, SAMPLE_RATE / 10);
            ar = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize * 4);
            if (ar.getState() != AudioRecord.STATE_INITIALIZED) {
                fail("麦克风被其他应用占用");
                return;
            }
            recorder = ar;
            ar.startRecording();

            short[] buf = new short[bufSize];
            long startMs = System.currentTimeMillis();
            long speechMs = 0;
            long lastVoiceMs = 0;
            boolean heardSpeech = false;

            while (recording.get()) {
                long now = System.currentTimeMillis();
                if (now - startMs >= MAX_RECORD_MS) break;
                int n = ar.read(buf, 0, buf.length);
                if (n <= 0) {
                    if (n == AudioRecord.ERROR_INVALID_OPERATION || n == AudioRecord.ERROR_BAD_VALUE) break;
                    continue;
                }

                int rms = rms(buf, n);
                if (rms >= SPEECH_RMS) {
                    heardSpeech = true;
                    lastVoiceMs = now;
                    speechMs += 100;
                } else if (heardSpeech && rms >= SILENCE_RMS) {
                    lastVoiceMs = now;
                }

                byte[] little = new byte[n * 2];
                for (int i = 0; i < n; i++) {
                    little[i * 2] = (byte) (buf[i] & 0xFF);
                    little[i * 2 + 1] = (byte) ((buf[i] >> 8) & 0xFF);
                }
                pcm.write(little, 0, little.length);

                if (!heardSpeech && now - startMs > NO_SPEECH_TIMEOUT_MS) break;
                if (heardSpeech && now - lastVoiceMs > SILENCE_STOP_MS) break;
            }

            byte[] pcmBytes = pcm.toByteArray();
            if (!heardSpeech || speechMs < 300 || pcmBytes.length < SAMPLE_RATE * 2 / 5) {
                fail("没听到说话，再试一次");
                return;
            }

            byte[] wav = AsrClient.pcmToWav(pcmBytes, SAMPLE_RATE, 1, 16);
            String base64 = Base64.encodeToString(wav, Base64.NO_WRAP);
            WidgetStore.setListening(this, false);
            WidgetStore.setHint(this, "正在识别…");
            QuickWidget.renderAll(this);
            recognize(base64);
        } catch (Throwable e) {
            Log.e(TAG, "record failed", e);
            fail("录音失败，再试一次");
        } finally {
            if (ar != null) {
                try { ar.stop(); } catch (Exception ignored) { }
                try { ar.release(); } catch (Exception ignored) { }
            }
            recorder = null;
            recording.set(false);
        }
    }

    private static int rms(short[] buf, int n) {
        long sum = 0;
        for (int i = 0; i < n; i++) {
            sum += (long) buf[i] * buf[i];
        }
        return (int) Math.sqrt((double) sum / Math.max(1, n));
    }

    /* ---------------- 识别 + 落库 ---------------- */

    private void recognize(String base64) {
        new Thread(() -> {
            try {
                String text = AsrClient.recognize(this, WidgetStore.provider(this),
                        WidgetStore.key(this), WidgetStore.secret(this), base64);
                if (text == null || text.trim().length() == 0) {
                    fail("没听懂，再说一次");
                    return;
                }
                String title = text.trim();
                String id = "w" + System.currentTimeMillis();
                WidgetStore.addLocal(this, id, title);
                WidgetStore.enqueue(this, "add", id, title);
                WidgetStore.setHint(this, "");
                main.post(() -> {
                    QuickWidget.renderAll(this);
                    finish();
                });
            } catch (Exception e) {
                String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                Log.e(TAG, "recognize failed", e);
                fail(msg.length() > 24 ? msg.substring(0, 24) + "…" : msg);
            }
        }, "widget-asr").start();
    }

    private void fail(String message) {
        main.post(() -> {
            WidgetStore.setListening(this, false);
            hint(message);
            finish();
        });
    }

    /** 在小组件上留一句话提示，6 秒后自动恢复默认文案 */
    private void hint(String message) {
        WidgetStore.setHint(this, message);
        QuickWidget.renderAll(this);
        main.postDelayed(() -> {
            if (message.equals(WidgetStore.hint(this))) {
                WidgetStore.setHint(this, "");
                QuickWidget.renderAll(this);
            }
        }, 6000);
    }

    private void finish() {
        stopRipple();
        QuickWidget.ripplePhase = 0;
        QuickWidget.glowPhase = 0;
        WidgetGlow.clear();
        WidgetStore.setListening(this, false);
        main.post(() -> {
            QuickWidget.renderAll(this);
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
            stopSelf();
        });
    }

    @Override
    public void onDestroy() {
        recording.set(false);
        AudioRecord ar = recorder;
        if (ar != null) {
            try { ar.stop(); } catch (Exception ignored) { }
            try { ar.release(); } catch (Exception ignored) { }
            recorder = null;
        }
        WidgetStore.setListening(this, false);
        WidgetGlow.clear();
        QuickWidget.ripplePhase = 0;
        QuickWidget.glowPhase = 0;
        super.onDestroy();
    }

    static void start(Context context) {
        Intent intent = new Intent(context, WidgetVoiceService.class).setAction(ACTION_START);
        ContextCompat.startForegroundService(context, intent);
    }
}
