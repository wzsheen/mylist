package com.sheenlee.todolist;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 到点发提醒。
 *
 * A 单条：这一分钟只有一条任务到期 → 标题就是任务原文，带「完成」按钮。
 * B 合并：同一分钟有多条 → 合成一条收件箱，避免一次弹三四条。
 * 发之前会再过滤一遍"通知里已经点过完成"的任务，所以不会给做完的事再提醒一次。
 */
public class ReminderReceiver extends BroadcastReceiver {

    static final String ACTION_FIRE = "com.sheenlee.todolist.REMINDER_FIRE";
    static final String ACTION_DONE = "com.sheenlee.todolist.REMINDER_DONE";
    static final String EXTRA_KEY = "batch_key";
    static final String EXTRA_TASK = "task_id";
    static final String CHANNEL = "reminder";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        if (ACTION_DONE.equals(intent.getAction())) {
            handleDone(context, intent.getStringExtra(EXTRA_TASK));
        } else {
            handleFire(context, intent.getStringExtra(EXTRA_KEY));
        }
    }

    /* ---------------- 到点提醒 ---------------- */

    private void handleFire(Context context, String key) {
        if (key == null || key.length() == 0) return;
        JSONObject batch = ReminderScheduler.batch(context, key);
        if (batch == null) return;

        Set<String> done = ReminderScheduler.doneIds(context);
        List<JSONObject> live = new ArrayList<>();
        JSONArray items = batch.optJSONArray("items");
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) continue;
                String id = item.optString("id", "");
                if (id.length() == 0 || done.contains(id)) continue;
                live.add(item);
            }
        }
        if (live.isEmpty()) {
            ReminderScheduler.dropBatch(context, key);
            return;
        }
        if (!canPost(context)) {
            ReminderScheduler.dropBatch(context, key);
            return;
        }

        ensureChannel(context);
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null) return;

        int notifId = ReminderScheduler.notificationId(key);
        String head = batch.optString("head", "");
        boolean single = live.size() == 1;
        long when = batch.optLong("at", System.currentTimeMillis());

        Notification.Builder builder = builder(context)
                .setSmallIcon(R.drawable.ic_notify)
                .setAutoCancel(true)
                .setShowWhen(true)
                .setWhen(when)
                .setCategory(Notification.CATEGORY_REMINDER)
                .setColor(0xFF7041BC);

        if (single) {
            JSONObject only = live.get(0);
            String taskId = only.optString("id", "");
            String title = only.optString("title", "待办");
            String text = only.optString("text", "");
            builder.setContentTitle(title)
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setContentIntent(openIntent(context, taskId));
            builder.addAction(doneAction(context, taskId));
        } else {
            builder.setContentTitle(head.length() > 0 ? head : (live.size() + " 条待办"))
                    .setContentText(live.get(0).optString("title", ""))
                    .setContentIntent(openIntent(context, null));
            Notification.InboxStyle inbox = new Notification.InboxStyle();
            if (head.length() > 0) inbox.setBigContentTitle(head);
            int max = Math.min(live.size(), 4);
            for (int i = 0; i < max; i++) inbox.addLine(live.get(i).optString("title", ""));
            if (live.size() > max) inbox.addLine("还有 " + (live.size() - max) + " 条");
            builder.setStyle(inbox);
        }

        /* 同一条任务在通知栏里只留最新那条：这一轮发之前先把上一轮撤掉 */
        for (JSONObject item : live) {
            String id = item.optString("id", "");
            int previous = ReminderScheduler.notifIdOf(context, id);
            if (previous > 0 && previous != notifId) manager.cancel(previous);
            ReminderScheduler.setNotifId(context, id, notifId);
        }

        try {
            manager.notify(notifId, builder.build());
        } catch (Exception ignored) {
        }
        /* 响过就从批次表里去掉，重启时才不会被当成错过的批次再补一遍 */
        ReminderScheduler.dropBatch(context, key);
    }

    /* ---------------- 通知里点「完成」 ---------------- */

    private void handleDone(Context context, String taskId) {
        if (taskId == null || taskId.length() == 0) return;
        /* 先改桌面镜像，再排进队列：镜像只存前 16 条，所以不论改没改成都要入队，
           等页面下次启动回放时落到 IndexedDB。和小部件勾选走的是同一条路。 */
        WidgetStore.markDone(context, taskId);
        WidgetStore.enqueue(context, "done", taskId, null);
        ReminderScheduler.markDone(context, taskId);
        ReminderScheduler.cancelForTask(context, taskId);

        int notifId = ReminderScheduler.notifIdOf(context, taskId);
        if (notifId > 0) {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager != null) manager.cancel(notifId);
            ReminderScheduler.clearNotifId(context, taskId);
        }

        final Context app = context.getApplicationContext();
        new Handler(Looper.getMainLooper()).post(() -> QuickWidget.renderAll(app));
    }

    /* ---------------- 通知零件 ---------------- */

    private PendingIntent openIntent(Context context, String taskId) {
        Intent intent = new Intent(context, MainActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (taskId != null && taskId.length() > 0) intent.putExtra(EXTRA_TASK, taskId);
        int requestCode = taskId == null || taskId.length() == 0
                ? 910001
                : 910002 + (taskId.hashCode() & 0xFFFF);
        return PendingIntent.getActivity(context, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification.Action doneAction(Context context, String taskId) {
        Intent intent = new Intent(context, ReminderReceiver.class);
        intent.setAction(ACTION_DONE);
        intent.putExtra(EXTRA_TASK, taskId);
        PendingIntent pending = PendingIntent.getBroadcast(context,
                800000 + (taskId.hashCode() & 0xFFFF), intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_notify), "完成", pending).build();
    }

    @SuppressWarnings("deprecation")
    private static Notification.Builder builder(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return new Notification.Builder(context, CHANNEL);
        }
        return new Notification.Builder(context).setPriority(Notification.PRIORITY_HIGH);
    }

    static boolean canPost(Context context) {
        if (Build.VERSION.SDK_INT >= 33
                && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        return manager == null || manager.areNotificationsEnabled();
    }

    /** 渠道单独一条，和小组件语音那条分开，用户可以只关掉提醒 */
    static void ensureChannel(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null) return;
        if (manager.getNotificationChannel(CHANNEL) != null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL,
                context.getString(R.string.reminder_channel), NotificationManager.IMPORTANCE_HIGH);
        channel.setDescription(context.getString(R.string.reminder_channel_desc));
        channel.enableVibration(true);
        channel.setShowBadge(true);
        try {
            manager.createNotificationChannel(channel);
        } catch (Exception ignored) {
        }
    }
}
