package com.sheenlee.todolist;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 截止提醒的闹钟调度。
 *
 * 所有业务判断都在页面（JS）里完成：哪些任务该提醒、提前 2 小时 / 1 小时 / 逾期 3 小时、
 * 同一分钟里只有一条还是多条（决定发 A 单条还是 B 合并）。
 * 这里只做三件事：收批次 → 和上次排过的做 diff → 排 / 撤系统闹钟。
 * 以后改提醒规则只动 JS，不用重新编 Java。
 */
final class ReminderScheduler {

    private static final String PREFS = "mylist_reminders";
    private static final String K_BATCHES = "batches";
    private static final String K_KEYS = "scheduled";
    private static final String K_ENABLED = "enabled";
    private static final String K_DONE = "done_ids";
    private static final String K_NOTIF = "notif_of";

    /** 只排未来 7 天的闹钟：一条待办 3 轮，任务一多会顶满系统给单个应用的闹钟配额 */
    private static final long HORIZON = 7L * 24 * 3600 * 1000L;
    /** 错过的批次最多补发 2 个，避免开机后被一排通知糊脸 */
    private static final int CATCH_UP_MAX = 2;
    private static final long CATCH_UP_SPAN = 24L * 3600 * 1000L;

    private ReminderScheduler() {
    }

    private static SharedPreferences sp(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /* ---------------- 开关 ---------------- */

    static boolean enabled(Context context) {
        return sp(context).getBoolean(K_ENABLED, true);
    }

    static void setEnabled(Context context, boolean on) {
        sp(context).edit().putBoolean(K_ENABLED, on).apply();
        if (!on) cancelAll(context);
        else reconcile(context);
    }

    /* ---------------- 批次存取 ---------------- */

    static JSONArray batches(Context context) {
        try {
            return new JSONArray(sp(context).getString(K_BATCHES, "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    static JSONObject batch(Context context, String key) {
        JSONArray all = batches(context);
        for (int i = 0; i < all.length(); i++) {
            JSONObject item = all.optJSONObject(i);
            if (item != null && key.equals(item.optString("key"))) return item;
        }
        return null;
    }

    /**
     * 页面推过来的一整份提醒计划。
     * 页面永远是真相的来源，所以每次同步都清空"通知里点过完成"的本地记录。
     */
    static synchronized void sync(Context context, JSONObject root) {
        boolean enabled = root.optBoolean("enabled", true);
        JSONArray incoming = root.optJSONArray("batches");
        JSONArray keep = new JSONArray();
        long cutoff = System.currentTimeMillis() - CATCH_UP_SPAN;
        if (incoming != null) {
            for (int i = 0; i < incoming.length(); i++) {
                JSONObject item = incoming.optJSONObject(i);
                if (item == null) continue;
                /* 太旧的批次不必留着占地方，过了补发窗口就丢 */
                if (item.optLong("at", 0L) < cutoff) continue;
                keep.put(item);
            }
        }
        sp(context).edit()
                .putBoolean(K_ENABLED, enabled)
                .putString(K_BATCHES, keep.toString())
                .remove(K_DONE)
                .apply();
        if (!enabled) cancelAll(context);
        else reconcile(context);
    }

    /* ---------------- 排闹钟 ---------------- */

    /** 按当前存的批次表，把系统闹钟与之对齐。重启、改时间、改配置后都走这里。 */
    static synchronized void reconcile(Context context) {
        if (!enabled(context)) {
            cancelAll(context);
            return;
        }
        JSONArray all = batches(context);
        long now = System.currentTimeMillis();
        long horizon = now + HORIZON;

        Map<String, Long> plan = new LinkedHashMap<>();
        LinkedHashMap<Long, String> missed = new LinkedHashMap<>();
        for (int i = 0; i < all.length(); i++) {
            JSONObject item = all.optJSONObject(i);
            if (item == null) continue;
            String key = item.optString("key", "");
            long at = item.optLong("at", 0L);
            if (key.length() == 0 || at > horizon) continue;
            if (at > now + 2000L) {
                plan.put(key, at);
            } else if (at > now - CATCH_UP_SPAN) {
                /* 属于"刚刚错过"的批次：稍后补发，最多补最近两条 */
                missed.put(at, key);
            }
        }

        Set<String> previous = scheduledKeys(context);
        for (String old : previous) {
            if (!plan.containsKey(old) && !missed.containsValue(old)) cancel(context, old);
        }

        for (Map.Entry<String, Long> entry : plan.entrySet()) {
            schedule(context, entry.getKey(), entry.getValue());
        }

        if (!missed.isEmpty()) {
            Long[] times = missed.keySet().toArray(new Long[0]);
            java.util.Arrays.sort(times, java.util.Collections.reverseOrder());
            int sent = 0;
            for (Long at : times) {
                if (sent >= CATCH_UP_MAX) break;
                String key = missed.get(at);
                schedule(context, key, now + 4000L);
                sent++;
            }
        }

        saveScheduledKeys(context, plan.keySet());
    }

    private static void schedule(Context context, String key, long at) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pi = pendingIntent(context, key);
        try {
            if (canExact(context)) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            } else {
                /* 没有精确闹钟权限时降级：可能晚几分钟，但不会完全不响 */
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            }
        } catch (SecurityException denied) {
            try {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            } catch (Exception ignored) {
            }
        } catch (Exception ignored) {
        }
    }

    static synchronized void cancel(Context context, String key) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pi = pendingIntent(context, key);
        am.cancel(pi);
        pi.cancel();
    }

    static synchronized void cancelAll(Context context) {
        for (String key : scheduledKeys(context)) cancel(context, key);
        JSONArray all = batches(context);
        for (int i = 0; i < all.length(); i++) {
            JSONObject item = all.optJSONObject(i);
            if (item != null) cancel(context, item.optString("key", ""));
        }
        saveScheduledKeys(context, new HashSet<String>());
    }

    /** 某条任务被勾掉后，撤掉它剩下所有轮次 */
    static synchronized void cancelForTask(Context context, String taskId) {
        if (taskId == null || taskId.length() == 0) return;
        JSONArray all = batches(context);
        for (int i = 0; i < all.length(); i++) {
            JSONObject item = all.optJSONObject(i);
            if (item == null) continue;
            JSONArray items = item.optJSONArray("items");
            if (items == null) continue;
            for (int j = 0; j < items.length(); j++) {
                JSONObject one = items.optJSONObject(j);
                if (one != null && taskId.equals(one.optString("id"))) {
                    cancel(context, item.optString("key", ""));
                    break;
                }
            }
        }
    }

    /**
     * 一个批次响过之后就从表里删掉。
     * 否则重启时它会被当成「错过的批次」再补发一遍，同一件事提醒两次。
     */
    static synchronized void dropBatch(Context context, String key) {
        if (key == null || key.length() == 0) return;
        JSONArray all = batches(context);
        JSONArray keep = new JSONArray();
        for (int i = 0; i < all.length(); i++) {
            JSONObject item = all.optJSONObject(i);
            if (item == null) continue;
            if (key.equals(item.optString("key"))) continue;
            keep.put(item);
        }
        sp(context).edit().putString(K_BATCHES, keep.toString()).apply();
    }

    private static PendingIntent pendingIntent(Context context, String key) {
        Intent intent = new Intent(context, ReminderReceiver.class);
        intent.setAction(ReminderReceiver.ACTION_FIRE);
        /* 这条 extra 是接收器认批次用的，漏了就会"闹钟响了但什么都没发" */
        intent.putExtra(ReminderReceiver.EXTRA_KEY, key);
        /* 用 data 区分批次：requestCode 固定也能拿到各自独立的一条闹钟 */
        intent.setData(Uri.parse("mylist-reminder://" + Uri.encode(key)));
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(context, 0, intent, flags);
    }

    static boolean canExact(Context context) {
        if (Build.VERSION.SDK_INT < 31) return true;
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        return am != null && am.canScheduleExactAlarms();
    }

    /* ---------------- 已排记录 ---------------- */

    private static Set<String> scheduledKeys(Context context) {
        Set<String> out = new HashSet<>();
        try {
            JSONArray array = new JSONArray(sp(context).getString(K_KEYS, "[]"));
            for (int i = 0; i < array.length(); i++) out.add(array.optString(i));
        } catch (Exception ignored) {
        }
        return out;
    }

    private static void saveScheduledKeys(Context context, java.util.Collection<String> keys) {
        JSONArray array = new JSONArray();
        for (String key : keys) array.put(key);
        sp(context).edit().putString(K_KEYS, array.toString()).apply();
    }

    /* ---------------- 通知里点过完成的记录 ---------------- */

    static Set<String> doneIds(Context context) {
        Set<String> out = new HashSet<>();
        try {
            JSONArray array = new JSONArray(sp(context).getString(K_DONE, "[]"));
            for (int i = 0; i < array.length(); i++) out.add(array.optString(i));
        } catch (Exception ignored) {
        }
        return out;
    }

    static void markDone(Context context, String taskId) {
        if (taskId == null || taskId.length() == 0) return;
        Set<String> ids = doneIds(context);
        if (!ids.add(taskId)) return;
        JSONArray array = new JSONArray();
        for (String id : ids) array.put(id);
        sp(context).edit().putString(K_DONE, array.toString()).apply();
    }

    /* ---------------- 任务 → 当前挂着的那条通知 ---------------- */

    private static JSONObject notifMap(Context context) {
        try {
            return new JSONObject(sp(context).getString(K_NOTIF, "{}"));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    static int notifIdOf(Context context, String taskId) {
        return notifMap(context).optInt(taskId, 0);
    }

    static void setNotifId(Context context, String taskId, int notifId) {
        JSONObject map = notifMap(context);
        try {
            map.put(taskId, notifId);
        } catch (Exception ignored) {
        }
        sp(context).edit().putString(K_NOTIF, map.toString()).apply();
    }

    static void clearNotifId(Context context, String taskId) {
        JSONObject map = notifMap(context);
        map.remove(taskId);
        sp(context).edit().putString(K_NOTIF, map.toString()).apply();
    }

    /** 批次 key → 通知 id。同一批次重复触发会拿到同一个 id，不会在通知栏里叠两条 */
    static int notificationId(String key) {
        return 1000 + Math.abs(key.hashCode()) % 90000;
    }
}
