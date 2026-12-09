package com.sheenlee.todolist;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.webkit.WebView;

import androidx.core.content.FileProvider;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * 应用内更新：拉版本清单 → 下载新包 → 交给系统安装器。
 *
 * 页面只决定"要不要更新"，这里负责三件脏活：
 * 1. 在后台线程发请求（页面 fetch 会撞跨域，而且拿不到下载进度）
 * 2. 把安装包下到应用专属目录，用 FileProvider 授权给系统安装器读
 * 3. 处理 Android 8+ 的「安装未知应用」权限
 *
 * 清单格式（一个静态 JSON，放哪都行，只要能 https 访问）：
 * {
 *   "versionCode": 76,
 *   "versionName": "1.5",
 *   "url": "https://.../一笔勾消-v1.5.apk",
 *   "size": 17520000,
 *   "notes": "这次改了什么"
 * }
 */
final class Updater {

    private static final int CONNECT_TIMEOUT = 15000;
    private static final int READ_TIMEOUT = 25000;
    private static final String DIR = "update";

    private Updater() {
    }

    /* ---------------- 版本信息 ---------------- */

    static JSONObject versionInfo(Context context) {
        JSONObject out = new JSONObject();
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            out.put("versionName", info.versionName == null ? "1.0" : info.versionName);
            out.put("versionCode", Build.VERSION.SDK_INT >= 28 ? (int) info.getLongVersionCode() : info.versionCode);
        } catch (Exception ignored) {
        }
        return out;
    }

    /* ---------------- 检查 ---------------- */

    static void check(final Activity act, final WebView wv, final String feedUrl, final int currentCode) {
        new Thread(() -> {
            try {
                if (feedUrl == null || feedUrl.trim().length() == 0) {
                    fail(wv, act, "check", "还没配置更新源");
                    return;
                }
                String body = httpGet(feedUrl.trim());
                JSONObject feed = new JSONObject(body);
                int code = feed.optInt("versionCode", 0);
                if (code <= 0) {
                    fail(wv, act, "check", "更新源返回的版本号不对");
                    return;
                }
                JSONObject payload = new JSONObject();
                payload.put("type", "check");
                payload.put("versionCode", code);
                payload.put("versionName", feed.optString("versionName", ""));
                payload.put("url", feed.optString("url", ""));
                payload.put("notes", feed.optString("notes", ""));
                payload.put("size", feed.optLong("size", 0));
                payload.put("newer", code > currentCode);
                emit(wv, act, payload);
            } catch (Exception error) {
                fail(wv, act, "check", readable(error));
            }
        }, "update-check").start();
    }

    /* ---------------- 下载并安装 ---------------- */

    static void downloadAndInstall(final Activity act, final WebView wv, final String apkUrl,
                                   final String fileName, final long expectedSize) {
        if (apkUrl == null || apkUrl.trim().length() == 0) {
            fail(wv, act, "download", "没有下载地址");
            return;
        }
        /* Android 8+ 必须用户单独授予「安装未知应用」，没给就先跳系统页 */
        if (!canInstall(act)) {
            try {
                JSONObject payload = new JSONObject();
                payload.put("type", "needPermission");
                emit(wv, act, payload);
            } catch (Exception ignored) {
            }
            openInstallSettings(act);
            return;
        }
        new Thread(() -> {
            File target = null;
            try {
                File dir = new File(updateDir(act), DIR);
                if (!dir.exists() && !dir.mkdirs()) throw new Exception("无法创建下载目录");
                cleanOld(dir);
                String name = safeName(fileName);
                target = new File(dir, name);

                HttpURLConnection conn = (HttpURLConnection) new URL(apkUrl.trim()).openConnection();
                conn.setConnectTimeout(CONNECT_TIMEOUT);
                conn.setReadTimeout(READ_TIMEOUT);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("User-Agent", "MyList-Updater");
                int code = conn.getResponseCode();
                if (code >= 400) throw new Exception("下载失败（HTTP " + code + "）");
                long total = conn.getContentLengthLong();
                if (total <= 0) total = expectedSize;

                InputStream in = new BufferedInputStream(conn.getInputStream(), 64 * 1024);
                FileOutputStream out = new FileOutputStream(target);
                byte[] buf = new byte[64 * 1024];
                long done = 0;
                int read;
                int lastPercent = -1;
                while ((read = in.read(buf)) > 0) {
                    out.write(buf, 0, read);
                    done += read;
                    if (total > 0) {
                        int percent = (int) (done * 100 / total);
                        if (percent != lastPercent && (percent % 2 == 0 || percent == 100)) {
                            lastPercent = percent;
                            progress(wv, act, percent, done, total);
                        }
                    }
                }
                out.flush();
                out.close();
                in.close();
                conn.disconnect();

                if (done < 100000L) throw new Exception("下载的文件太小，可能不是安装包");
                if (expectedSize > 0 && Math.abs(done - expectedSize) > 4096L) {
                    throw new Exception("下载的文件大小对不上，请重试");
                }
                if (!looksLikeApk(target)) throw new Exception("下载到的不是安装包");

                JSONObject payload = new JSONObject();
                payload.put("type", "ready");
                payload.put("name", name);
                payload.put("path", target.getAbsolutePath());
                emit(wv, act, payload);
                installApk(act, target);
            } catch (Exception error) {
                if (target != null && target.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    target.delete();
                }
                fail(wv, act, "download", readable(error));
            }
        }, "update-download").start();
    }

    /* ---------------- 安装 ---------------- */

    static boolean canInstall(Context context) {
        if (Build.VERSION.SDK_INT < 26) return true;
        try {
            return context.getPackageManager().canRequestPackageInstalls();
        } catch (Exception ignored) {
            return true;
        }
    }

    static void openInstallSettings(Activity act) {
        if (Build.VERSION.SDK_INT < 26) return;
        try {
            Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
            intent.setData(Uri.parse("package:" + act.getPackageName()));
            act.startActivity(intent);
        } catch (Exception error) {
            try {
                act.startActivity(new Intent(Settings.ACTION_SECURITY_SETTINGS));
            } catch (Exception ignored) {
            }
        }
    }

    /** 直接用系统选择器挑一个本地 APK 装上，不需要任何网络 */
    static void installFromFile(Activity act, Uri uri) {
        if (uri == null) return;
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(intent);
        } catch (Exception error) {
            toastBridge(act, "无法打开安装器，请确认这个文件是 APK");
        }
    }

    private static void installApk(Activity act, File apk) {
        try {
            Uri uri = FileProvider.getUriForFile(act, act.getPackageName() + ".fileprovider", apk);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            act.startActivity(intent);
        } catch (Exception error) {
            toastBridge(act, "打不开安装器：" + readable(error));
        }
    }

    /* ---------------- 杂项 ---------------- */

    private static File updateDir(Context context) {
        File base = context.getExternalFilesDir(null);
        if (base == null) base = context.getCacheDir();
        return base;
    }

    private static void cleanOld(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isFile() && f.getName().endsWith(".apk")) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    private static String safeName(String name) {
        String out = name == null ? "" : name.trim();
        out = out.replaceAll("[\\\\/:*?\"<>|]", "-");
        if (!out.toLowerCase().endsWith(".apk")) out = out + ".apk";
        return out.length() == 0 ? "update.apk" : out;
    }

    private static boolean looksLikeApk(File file) {
        try (InputStream in = new java.io.FileInputStream(file)) {
            int a = in.read();
            int b = in.read();
            return a == 'P' && b == 'K';
        } catch (Exception error) {
            return false;
        }
    }

    private static String httpGet(String url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(CONNECT_TIMEOUT);
        conn.setReadTimeout(READ_TIMEOUT);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "MyList-Updater");
        conn.setRequestProperty("Cache-Control", "no-cache");
        int code = conn.getResponseCode();
        InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        if (in == null) throw new Exception("连不上更新源（HTTP " + code + "）");
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int read;
        while ((read = in.read(buf)) > 0) out.write(buf, 0, read);
        in.close();
        conn.disconnect();
        if (code >= 400) throw new Exception("更新源返回 " + code);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String readable(Exception error) {
        String msg = error.getMessage();
        if (msg == null || msg.length() == 0) return "网络不通，请稍后再试";
        if (msg.contains("Unable to resolve host") || msg.contains("UnknownHost")) return "连不上更新源，检查网络或地址";
        if (msg.contains("timeout") || msg.contains("Timeout")) return "更新源响应超时";
        if (msg.contains("SSL") || msg.contains("Certificate")) return "更新源的证书有问题";
        return msg;
    }

    private static void progress(WebView wv, Activity act, int percent, long done, long total) {
        try {
            JSONObject payload = new JSONObject();
            payload.put("type", "progress");
            payload.put("percent", percent);
            payload.put("done", done);
            payload.put("total", total);
            emit(wv, act, payload);
        } catch (Exception ignored) {
        }
    }

    private static void fail(WebView wv, Activity act, String stage, String message) {
        try {
            JSONObject payload = new JSONObject();
            payload.put("type", "error");
            payload.put("stage", stage);
            payload.put("message", message);
            emit(wv, act, payload);
        } catch (Exception ignored) {
        }
    }

    private static void emit(WebView wv, Activity act, JSONObject payload) {
        if (wv == null || act == null || act.isFinishing()) return;
        final String js = "window.onUpdateEvent&&window.onUpdateEvent(" + JSONObject.quote(payload.toString()) + ")";
        act.runOnUiThread(() -> {
            try {
                wv.evaluateJavascript(js, null);
            } catch (Exception ignored) {
            }
        });
    }

    private static void toastBridge(Activity act, String message) {
        if (act == null || act.isFinishing()) return;
        final String js = "window.__updateToast&&window.__updateToast(" + JSONObject.quote(message) + ")";
        act.runOnUiThread(() -> {
            try {
                WebView wv = ((MainActivity) act).getBridge().getWebView();
                if (wv != null) wv.evaluateJavascript(js, null);
            } catch (Exception ignored) {
            }
        });
    }
}
