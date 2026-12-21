package com.sheenlee.todolist;

import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.inputmethod.InputMethodManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import com.getcapacitor.BridgeActivity;

import org.json.JSONArray;
import org.json.JSONObject;

public class MainActivity extends BridgeActivity {

    private boolean backHandled = false;

    public class WidgetCapture {
        @JavascriptInterface
        public boolean compact() { return MainActivity.this instanceof QuickCaptureActivity; }

        @JavascriptInterface
        public void close() {
            if (compact()) runOnUiThread(() -> finish());
        }

        @JavascriptInterface
        public String take() { return ""; }

        @JavascriptInterface
        public void keyboard() {
            runOnUiThread(() -> {
                WebView view = getBridge().getWebView();
                view.requestFocus();
                getSystemService(InputMethodManager.class).showSoftInput(view, InputMethodManager.SHOW_IMPLICIT);
            });
        }
    }

    /**
     * 页面与桌面小组件之间的数据通道。
     *
     * 小组件画不了 WebView 里的 IndexedDB，所以页面把「前几条待办」推给原生存一份镜像；
     * 在桌面勾选/语音新增时先改镜像，桌面立刻有反应，操作写进队列等页面回放，最终一致。
     */
    public class WidgetBridge {
        @JavascriptInterface
        public void sync(String json) {
            try {
                JSONObject root = new JSONObject(json == null ? "{}" : json);
                JSONArray tasks = root.optJSONArray("tasks");
                int open = root.optInt("open", tasks == null ? 0 : tasks.length());
                WidgetStore.saveActiveColor(MainActivity.this, root.optString("activeColor", ""));
                WidgetStore.saveTasks(MainActivity.this, tasks == null ? new JSONArray() : tasks, open);
                runOnUiThread(() -> QuickWidget.renderAll(MainActivity.this));
            } catch (Exception ignored) {
            }
        }

        @JavascriptInterface
        public String takeOps() {
            return WidgetStore.takeOps(MainActivity.this);
        }

        @JavascriptInterface
        public void setSpeech(String provider, String key, String secret) {
            WidgetStore.saveSpeech(MainActivity.this, provider, key, secret);
        }
    }

    SpeechBridge speechBridge;
    SyncBridge syncBridge;
    private ImageFileChooser imageFileChooser;
    private WebView bridgeWebView;

    /* ---------------- 应用内更新的桥 ----------------
       页面决定"要不要更新"，这里只管拉清单、下安装包、把系统安装器叫起来。 */
    public class UpdateBridge {
        @JavascriptInterface
        public String version() {
            return Updater.versionInfo(MainActivity.this).toString();
        }

        @JavascriptInterface
        public void check(String feedUrl, int currentCode) {
            Updater.check(MainActivity.this, bridgeWebView, feedUrl, currentCode);
        }

        @JavascriptInterface
        public void install(String apkUrl, String fileName, long size) {
            Updater.downloadAndInstall(MainActivity.this, bridgeWebView, apkUrl, fileName, size);
        }

        @JavascriptInterface
        public boolean canInstall() {
            return Updater.canInstall(MainActivity.this);
        }

        @JavascriptInterface
        public void openInstallSettings() {
            runOnUiThread(() -> Updater.openInstallSettings(MainActivity.this));
        }
    }

    /* ---------------- 截止提醒的桥 ----------------
       业务判断全部在页面里做完（哪些任务、哪一轮、单条还是合并），
       这里只管三件事：收下批次、开系统权限、把通知带进来的任务 id 交给页面。 */
    private static volatile String openTaskId;
    private static final int REQ_NOTIFY = 1102;

    public class NotifyBridge {
        @JavascriptInterface
        public void sync(String json) {
            try {
                ReminderScheduler.sync(MainActivity.this, new JSONObject(json == null ? "{}" : json));
                /* 渠道早点建出来，用户才能在系统设置里单独看到「截止提醒」并调节 */
                ReminderReceiver.ensureChannel(MainActivity.this);
            } catch (Exception ignored) {
            }
        }

        @JavascriptInterface
        public boolean enabled() {
            return ReminderScheduler.enabled(MainActivity.this);
        }

        @JavascriptInterface
        public void setEnabled(boolean on) {
            ReminderScheduler.setEnabled(MainActivity.this, on);
        }

        /** 通知总开关是否允许（Android 13+ 要运行时授权） */
        @JavascriptInterface
        public boolean canNotify() {
            return ReminderReceiver.canPost(MainActivity.this);
        }

        /** 能不能排精确闹钟，没有就只能降级成不精确的 */
        @JavascriptInterface
        public boolean canExact() {
            return ReminderScheduler.canExact(MainActivity.this);
        }

        @JavascriptInterface
        public void askNotify() {
            runOnUiThread(() -> {
                if (ReminderReceiver.canPost(MainActivity.this)) {
                    openAppNotificationSettings();
                } else if (Build.VERSION.SDK_INT >= 33) {
                    requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFY);
                } else {
                    openAppNotificationSettings();
                }
            });
        }

        @JavascriptInterface
        public void openNotifySettings() {
            runOnUiThread(MainActivity.this::openAppNotificationSettings);
        }

        @JavascriptInterface
        public void openExactSettings() {
            runOnUiThread(MainActivity.this::openExactAlarmSettings);
        }

        /** 取走"通知点进来要定位的那条" */
        @JavascriptInterface
        public String takeOpenTask() {
            String id = openTaskId;
            openTaskId = null;
            return id == null ? "" : id;
        }
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        captureOpenTask(getIntent());

        WebView webView = getBridge().getWebView();
        bridgeWebView = webView;
        imageFileChooser = new ImageFileChooser(getBridge());
        webView.setWebChromeClient(imageFileChooser);
        webView.addJavascriptInterface(new WidgetCapture(), "WidgetCapture");
        webView.addJavascriptInterface(new WidgetBridge(), "NativeWidget");
        webView.addJavascriptInterface(new BackupBridge(), "NativeBackup");
        webView.addJavascriptInterface(new DeviceInfo(), "NativeDevice");
        webView.addJavascriptInterface(new NotifyBridge(), "NativeNotify");
        webView.addJavascriptInterface(new UpdateBridge(), "NativeUpdate");
        speechBridge = new SpeechBridge(this, webView);
        webView.addJavascriptInterface(speechBridge, "NativeSpeech");

        /* 局域网同步：只挂在主界面；小组件的透明输入窗（QuickCaptureActivity）继承本类，不参与 */
        if (!(this instanceof QuickCaptureActivity)) {
            syncBridge = SyncBridge.get(getApplicationContext());
            syncBridge.attach(this, webView);
            webView.addJavascriptInterface(syncBridge, "NativeSync");
            webView.addJavascriptInterface(syncBridge.callbackReceiver(), "__lanNative");
        }

        webView.getViewTreeObserver().addOnGlobalLayoutListener(this::updateSafeTop);
        webView.post(this::updateSafeTop);
        registerBackHandler();
    }

    private volatile int safeTopDp = -1;

    /* WebView 有时不把系统安全区透传给页面（env(safe-area-inset-top) 恒为 0），
       这里用真实 insets 算出「内容被状态栏压住的高度」，交给页面做顶部留白。 */
    private void updateSafeTop() {
        try {
            WebView wv = getBridge() == null ? null : getBridge().getWebView();
            if (wv == null || Build.VERSION.SDK_INT < 23) return;
            android.view.WindowInsets insets = wv.getRootWindowInsets();
            if (insets == null) return;
            int statusH = Build.VERSION.SDK_INT >= 30
                    ? insets.getInsets(android.view.WindowInsets.Type.statusBars() | android.view.WindowInsets.Type.displayCutout()).top
                    : insets.getSystemWindowInsetTop();
            int[] loc = new int[2];
            wv.getLocationOnScreen(loc);
            int extra = Math.max(0, statusH - loc[1]);
            int updated = (int) Math.ceil(extra / getResources().getDisplayMetrics().density);
            if (updated != safeTopDp) {
                safeTopDp = updated;
                wv.evaluateJavascript("document.documentElement.style.setProperty('--safe-top','" + updated + "px')", null);
            }
        } catch (Exception ignored) {
        }
    }

    private static final int SAVE_BACKUP = 4812;
    private String pendingBackup;

    public class BackupBridge {
        @JavascriptInterface
        public void save(String name, String json) {
            runOnUiThread(() -> {
                if (pendingBackup != null) return;
                pendingBackup = json;
                Intent picker = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                picker.addCategory(Intent.CATEGORY_OPENABLE);
                picker.setType("application/json");
                picker.putExtra(Intent.EXTRA_TITLE, name);
                try {
                    startActivityForResult(picker, SAVE_BACKUP);
                } catch (android.content.ActivityNotFoundException error) {
                    pendingBackup = null;
                    backupResult("无法打开系统文件选择器");
                }
            });
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != SAVE_BACKUP) return;
        String backup = pendingBackup;
        pendingBackup = null;
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            backupResult("已取消导出");
            return;
        }
        if (backup == null) {
            backupResult("请重新导出备份");
            return;
        }
        android.net.Uri uri = data.getData();
        new Thread(() -> {
            try {
                try (java.io.OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
                    if (out == null) throw new java.io.IOException("无法写入文件");
                    out.write(backup.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
                String name = null;
                try (android.database.Cursor cursor = getContentResolver().query(uri,
                        new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                    if (cursor != null && cursor.moveToFirst()) name = cursor.getString(0);
                } catch (RuntimeException ignored) {
                    // Some document providers do not expose a display name.
                }
                backupResult(name == null ? "备份已保存到所选位置" : "已保存到所选位置：" + name);
            } catch (Exception error) {
                backupResult("备份保存失败，请重试");
            }
        }, "save-backup").start();
    }

    private void backupResult(String message) {
        runOnUiThread(() -> {
            if (isDestroyed()) return;
            getBridge().getWebView().evaluateJavascript(
                    "window.onBackupResult&&window.onBackupResult(" + org.json.JSONObject.quote(message) + ")", null);
        });
    }

    public class DeviceInfo {

        @JavascriptInterface
        public int statusBarInset() {
            return safeTopDp;
        }
    }

    /* 返回键 / 返回手势：先交给页面按层级关闭，页面不处理才退出 */
    private void registerBackHandler() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBack);
        }
    }

    private void handleBack() {
        if (backHandled) return;
        backHandled = true;
        WebView wv = getBridge() == null ? null : getBridge().getWebView();
        if (wv == null) {
            finish();
            return;
        }
        wv.evaluateJavascript(
                "(function(){try{return (window.__appBack&&window.__appBack())?1:0}catch(e){return 0}})()",
                value -> runOnUiThread(() -> {
                    backHandled = false;
                    if (value == null || !value.contains("1")) finish();
                }));
    }

    @Override
    public void onBackPressed() {
        handleBack();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (speechBridge != null) {
            speechBridge.onPermissionResult(requestCode, grantResults);
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        if (!(this instanceof QuickCaptureActivity) && getBridge() != null) {
            WebView wv = getBridge().getWebView();
            wv.post(this::updateSafeTop);
            /* 回前台先把桌面上的勾选/语音记录回放进来，再重画，避免镜像把已勾掉的条目又推回去 */
            wv.evaluateJavascript("window.refreshWidgetTasks&&window.refreshWidgetTasks()", null);
            wv.evaluateJavascript("window.consumeOpenTask&&window.consumeOpenTask()", null);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        captureOpenTask(intent);
        if (!(this instanceof QuickCaptureActivity) && getBridge() != null) {
            WebView wv = getBridge().getWebView();
            if (wv != null) wv.evaluateJavascript("window.consumeOpenTask&&window.consumeOpenTask()", null);
        }
    }

    private void captureOpenTask(Intent intent) {
        if (intent == null) return;
        String id = intent.getStringExtra(ReminderReceiver.EXTRA_TASK);
        if (id != null && id.length() > 0) openTaskId = id;
    }

    private void openAppNotificationSettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            intent.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
            startActivity(intent);
        } catch (Exception error) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (Exception ignored) {
            }
        }
    }

    private void openExactAlarmSettings() {
        if (Build.VERSION.SDK_INT < 31) return;
        try {
            Intent intent = new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM);
            intent.setData(android.net.Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Exception error) {
            openAppNotificationSettings();
        }
    }

    @Override
    public void onDestroy() {
        if (imageFileChooser != null) {
            imageFileChooser.release();
            imageFileChooser = null;
        }
        if (speechBridge != null) {
            speechBridge.release();
            speechBridge = null;
        }
        super.onDestroy();
    }
}
