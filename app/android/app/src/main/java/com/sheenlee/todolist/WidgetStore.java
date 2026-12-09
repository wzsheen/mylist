package com.sheenlee.todolist;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 小组件的数据镜像。
 *
 * 真正的任务库在 WebView 的 IndexedDB 里，桌面小组件（RemoteViews）没法读它，
 * 所以页面每次数据变化都把「当前待办前几条」推到这里存一份；
 * 在桌面勾选/语音新增时，先改镜像让桌面立刻有反应，同时把操作写进 ops 队列，
 * 等 App 下次启动时由页面回放，保证两边最终一致。
 */
final class WidgetStore {

    private static final String PREFS = "mylist_widget";

    private WidgetStore() {
    }

    private static SharedPreferences sp(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /* ---------------- 任务镜像 ---------------- */

    static JSONArray tasks(Context context) {
        try {
            return new JSONArray(sp(context).getString("tasks", "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    static int openCount(Context context) {
        return sp(context).getInt("open", 0);
    }

    static boolean synced(Context context) {
        return sp(context).getBoolean("synced", false);
    }

    static void saveTasks(Context context, JSONArray tasks, int open) {
        // 滚动版只有 16 个槽行：镜像截到槽数，角标仍用页面给的真实总数
        JSONArray capped = new JSONArray();
        if (tasks != null) {
            for (int i = 0; i < tasks.length() && i < 16; i++) capped.put(tasks.opt(i));
        }
        sp(context).edit()
                .putString("tasks", capped.toString())
                .putInt("open", Math.max(0, open))
                .putBoolean("synced", true)
                .apply();
    }

    /* 当前分类色：页面每次同步推过来，桌面语音新增的任务先按它上色 */
    static void saveActiveColor(Context context, String color) {
        sp(context).edit().putString("active_color", color == null ? "" : color).apply();
    }

    static String activeColor(Context context) {
        return sp(context).getString("active_color", "");
    }

    /** 桌面勾掉一条：从镜像里移除，返回是否真有这条 */
    static synchronized boolean markDone(Context context, String id) {
        if (id == null || id.length() == 0) return false;
        JSONArray old = tasks(context);
        JSONArray next = new JSONArray();
        boolean hit = false;
        for (int i = 0; i < old.length(); i++) {
            JSONObject item = old.optJSONObject(i);
            if (item == null) continue;
            if (id.equals(item.optString("id"))) {
                hit = true;
                continue;
            }
            next.put(item);
        }
        if (!hit) return false;
        sp(context).edit()
                .putString("tasks", next.toString())
                .putInt("open", Math.max(0, openCount(context) - 1))
                .apply();
        return true;
    }

    /** 桌面语音新增：写进镜像最前面，页面回放后会拿到同一条 */
    static synchronized void addLocal(Context context, String id, String title) {
        JSONArray old = tasks(context);
        JSONArray next = new JSONArray();
        try {
            JSONObject item = new JSONObject();
            item.put("id", id);
            item.put("title", title == null ? "" : title);
            item.put("color", activeColor(context));
            next.put(item);
            for (int i = 0; i < old.length() && i < 49; i++) {
                JSONObject o = old.optJSONObject(i);
                if (o != null) next.put(o);
            }
        } catch (Exception ignored) {
        }
        sp(context).edit()
                .putString("tasks", next.toString())
                .putInt("open", openCount(context) + 1)
                .putBoolean("synced", true)
                .apply();
    }

    /* ---------------- 操作队列 ---------------- */

    static synchronized void enqueue(Context context, String op, String id, String title) {
        try {
            JSONArray ops = new JSONArray(sp(context).getString("ops", "[]"));
            JSONObject o = new JSONObject();
            o.put("op", op);
            o.put("id", id);
            if (title != null) o.put("title", title);
            o.put("at", System.currentTimeMillis());
            ops.put(o);
            sp(context).edit().putString("ops", ops.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /** 取走并清空队列（页面回放时调用） */
    static synchronized String takeOps(Context context) {
        String raw = sp(context).getString("ops", "[]");
        sp(context).edit().putString("ops", "[]").commit();
        return raw;
    }

    /* ---------------- 语音状态 ---------------- */

    static void setListening(Context context, boolean listening) {
        sp(context).edit().putBoolean("listening", listening).apply();
    }

    static void setHint(Context context, String hint) {
        sp(context).edit().putString("hint", hint == null ? "" : hint).apply();
    }

    static String hint(Context context) {
        return sp(context).getString("hint", "");
    }

    static boolean listening(Context context) {
        return sp(context).getBoolean("listening", false);
    }

    /* ---------------- 语音识别配置（页面同步过来的） ---------------- */

    static void saveSpeech(Context context, String provider, String key, String secret) {
        sp(context).edit()
                .putString("asr_provider", provider == null ? "" : provider)
                .putString("asr_key", key == null ? "" : key)
                .putString("asr_secret", secret == null ? "" : secret)
                .apply();
    }

    static String provider(Context context) {
        return sp(context).getString("asr_provider", "");
    }

    static String key(Context context) {
        return sp(context).getString("asr_key", "");
    }

    static String secret(Context context) {
        return sp(context).getString("asr_secret", "");
    }

    static boolean speechReady(Context context) {
        String provider = provider(context);
        if (provider.length() == 0) return false;
        if ("offline".equals(provider)) return true;
        return key(context).length() > 0 && secret(context).length() > 0;
    }
}
