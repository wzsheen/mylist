package com.sheenlee.todolist;

import android.Manifest;
import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.view.View;
import android.widget.RemoteViews;

import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 桌面小组件：今天还剩什么，点圆圈直接在桌面勾掉。
 *
 * 勾选走透明跳板 Activity 解冻进程后就地重绘，不跳 App——
 * 这是小组件最擅长的部分（真正做不到的只有「在桌面打字」，因为 RemoteViews 没有输入框）。
 */
public final class QuickWidget extends AppWidgetProvider {

    static final String ACTION_TICK = "com.sheenlee.todolist.widget.TICK";
    static final String ACTION_VOICE = "com.sheenlee.todolist.widget.VOICE";
    static final String ACTION_VOICE_STOP = "com.sheenlee.todolist.widget.VOICE_STOP";

    private static final int[] ROW_IDS = {
            R.id.widget_row1, R.id.widget_row2, R.id.widget_row3, R.id.widget_row4};
    static final int[] ROW_ICONS = {
            R.id.widget_row1_icon, R.id.widget_row2_icon, R.id.widget_row3_icon, R.id.widget_row4_icon};
    static final int[] ROW_CONTENTS = {
            R.id.widget_row1_content, R.id.widget_row2_content, R.id.widget_row3_content, R.id.widget_row4_content};
    static final int[] ROW_FX = {
            R.id.widget_row1_fx, R.id.widget_row2_fx, R.id.widget_row3_fx, R.id.widget_row4_fx};
    /** 滚动版槽行：id 逐槽唯一，适配器重绑/回收时演出不会串到别的行 */
    static final int[] S_ROWS = {
            R.id.widget_srow1, R.id.widget_srow2, R.id.widget_srow3, R.id.widget_srow4,
            R.id.widget_srow5, R.id.widget_srow6, R.id.widget_srow7, R.id.widget_srow8,
            R.id.widget_srow9, R.id.widget_srow10, R.id.widget_srow11, R.id.widget_srow12,
            R.id.widget_srow13, R.id.widget_srow14, R.id.widget_srow15, R.id.widget_srow16};
    static final int[] S_CONTENTS = {
            R.id.widget_scontent1, R.id.widget_scontent2, R.id.widget_scontent3, R.id.widget_scontent4,
            R.id.widget_scontent5, R.id.widget_scontent6, R.id.widget_scontent7, R.id.widget_scontent8,
            R.id.widget_scontent9, R.id.widget_scontent10, R.id.widget_scontent11, R.id.widget_scontent12,
            R.id.widget_scontent13, R.id.widget_scontent14, R.id.widget_scontent15, R.id.widget_scontent16};
    static final int[] S_ICONS = {
            R.id.widget_sicon1, R.id.widget_sicon2, R.id.widget_sicon3, R.id.widget_sicon4,
            R.id.widget_sicon5, R.id.widget_sicon6, R.id.widget_sicon7, R.id.widget_sicon8,
            R.id.widget_sicon9, R.id.widget_sicon10, R.id.widget_sicon11, R.id.widget_sicon12,
            R.id.widget_sicon13, R.id.widget_sicon14, R.id.widget_sicon15, R.id.widget_sicon16};
    static final int[] S_FX = {
            R.id.widget_sfx1, R.id.widget_sfx2, R.id.widget_sfx3, R.id.widget_sfx4,
            R.id.widget_sfx5, R.id.widget_sfx6, R.id.widget_sfx7, R.id.widget_sfx8,
            R.id.widget_sfx9, R.id.widget_sfx10, R.id.widget_sfx11, R.id.widget_sfx12,
            R.id.widget_sfx13, R.id.widget_sfx14, R.id.widget_sfx15, R.id.widget_sfx16};
    static final int[] S_TEXTS = {
            R.id.widget_stext1, R.id.widget_stext2, R.id.widget_stext3, R.id.widget_stext4,
            R.id.widget_stext5, R.id.widget_stext6, R.id.widget_stext7, R.id.widget_stext8,
            R.id.widget_stext9, R.id.widget_stext10, R.id.widget_stext11, R.id.widget_stext12,
            R.id.widget_stext13, R.id.widget_stext14, R.id.widget_stext15, R.id.widget_stext16};
    static final int[] S_DOTS = {
            R.id.widget_sdot1, R.id.widget_sdot2, R.id.widget_sdot3, R.id.widget_sdot4,
            R.id.widget_sdot5, R.id.widget_sdot6, R.id.widget_sdot7, R.id.widget_sdot8,
            R.id.widget_sdot9, R.id.widget_sdot10, R.id.widget_sdot11, R.id.widget_sdot12,
            R.id.widget_sdot13, R.id.widget_sdot14, R.id.widget_sdot15, R.id.widget_sdot16};
    private static final int[] ROW_TEXTS = {
            R.id.widget_row1_text, R.id.widget_row2_text, R.id.widget_row3_text, R.id.widget_row4_text};
    private static final int[] ROW_DOTS = {
            R.id.widget_row1_dot, R.id.widget_row2_dot, R.id.widget_row3_dot, R.id.widget_row4_dot};
    private static final int[] RIPPLE_VIEWS = {R.id.widget_ripple1, R.id.widget_ripple2};
    /** 四档预烘好的透明度圆环：RemoteViews 改不了 alpha，只能换图 */
    private static final int[] RIPPLE_FRAMES = {
            R.drawable.widget_ripple_1, R.drawable.widget_ripple_2,
            R.drawable.widget_ripple_3, R.drawable.widget_ripple_4};
    private static final int RIPPLE_STEPS = 8;

    /** 录音期间由 WidgetVoiceService 每 120ms 推一格，做出水面扩散的波纹 */
    static volatile int ripplePhase = 0;
    /** 同一拍推进整圈流光（12 格一圈） */
    static volatile int glowPhase = 0;

    /** 卡片宽度：组件最小宽 250dp 减去根容器左右各 2dp 的内边距 */
    /* 卡片实际宽度：格位约 288dp 减去根容器左右各 4dp 的留白（实测，真机随屏幕略有出入，
       fitXY 会做微调，光晕是柔光看不出来） */
    static final float CARD_WIDTH_DP = 280f;
    /** 滚动版视口首行：重绑归零后锚回这里，勾选时设为被点行上方两行 */
    static int scrollAnchor = 0;
    private static final float ROW_DP = 26f;
    /** 除任务行以外的固定高度：上下 padding 24 + 日期行 16 + 行间距 2 + 语音条(7+32) */
    private static final float FIXED_DP = 24f + 16f + 2f + 7f + 32f;

    @Override
    public void onUpdate(Context context, AppWidgetManager manager, int[] ids) {
        for (int id : ids) {
            manager.updateAppWidget(id, buildFor(context, id));
        }
        manager.notifyAppWidgetViewDataChanged(ids, R.id.widget_list);
    }

    @Override
    public void onAppWidgetOptionsChanged(Context context, AppWidgetManager manager, int id, android.os.Bundle options) {
        manager.updateAppWidget(id, buildFor(context, id));
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (ACTION_TICK.equals(intent.getAction())) {
            tick(context, intent.getStringExtra("id"));
            return;
        }
        if (ACTION_VOICE.equals(intent.getAction())) {
            startVoice(context, false);
            return;
        }
        if (ACTION_VOICE_STOP.equals(intent.getAction())) {
            startVoice(context, true);
            return;
        }
        super.onReceive(context, intent);
    }

    /** 勾选入口：广播和透明跳板 Activity 共用。任务还在就演四段，不在就按老路直接勾掉 */
    static void tick(Context context, String taskId) {
        if (WidgetTick.find(context, taskId) != null) {
            JSONArray ts = WidgetStore.tasks(context);
            for (int i = 0; i < ts.length(); i++) {
                JSONObject t = ts.optJSONObject(i);
                if (t != null && taskId.equals(t.optString("id"))) scrollAnchor = Math.max(0, i - 2);
            }
            WidgetTick.start(context, taskId);
            return;
        }
        if (WidgetStore.markDone(context, taskId)) {
            WidgetStore.enqueue(context, "done", taskId, null);
            renderAll(context);
        }
    }

    /**
     * 点语音条：确定能录才去起前台服务。
     *
     * 直接把语音条绑成 getForegroundService，一旦服务里提前 return（没麦克风权限 / 没配识别），
     * 就赶不上「5 秒内 startForeground」，系统会按 ForegroundServiceDidNotStartInTime 杀掉整个进程。
     * 所以在广播里先判断一次，条件不满足只改卡片上的提示。
     */
    static void startVoice(Context context, boolean stop) {
        if (!stop) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                hint(context, "先在 App 里允许麦克风");
                return;
            }
            if (!WidgetStore.speechReady(context)) {
                hint(context, "先在 App 里设置语音识别");
                return;
            }
        }
        Intent intent = new Intent(context, WidgetVoiceService.class)
                .setAction(stop ? WidgetVoiceService.ACTION_STOP : WidgetVoiceService.ACTION_START);
        try {
            ContextCompat.startForegroundService(context, intent);
        } catch (Exception error) {
            hint(context, "起不来录音，再点一下");
        }
    }

    /** 在卡片上留一句话，6 秒后自动恢复默认文案 */
    private static void hint(Context context, String message) {
        WidgetStore.setHint(context, message);
        renderAll(context);
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
            if (message.equals(WidgetStore.hint(context))) {
                WidgetStore.setHint(context, "");
                renderAll(context);
            }
        }, 6000L);
    }

    /** 上次通知列表刷新时的任务镜像，没变就不重载列表（聆听时每 120ms 重画一次） */
    private static String listedTasks = null;

    /** 重画桌面上所有本组件实例 */
    static void renderAll(Context context) {
        try {
            AppWidgetManager manager = AppWidgetManager.getInstance(context);
            int[] ids = manager.getAppWidgetIds(new ComponentName(context, QuickWidget.class));
            if (ids == null || ids.length == 0) return;
            for (int id : ids) manager.updateAppWidget(id, buildFor(context, id));
            String raw = WidgetStore.tasks(context).toString();
            if (!raw.equals(listedTasks)) {
                listedTasks = raw;
                manager.notifyAppWidgetViewDataChanged(ids, R.id.widget_list);
            }
        } catch (Exception error) {
            android.util.Log.w("QuickWidget", "renderAll 失败", error);
        }
    }

    /* 放得下就用原来的静态卡片（外形不变）；放不下才换成可滑动的列表版，
       日期行和语音条固定在列表外面，永远不会被挤掉。 */
    private static RemoteViews buildFor(Context context, int id) {
        int cap = capFor(context, id);
        int count = WidgetStore.tasks(context).length();
        if (count <= cap) return build(context, cap);
        int h = boxHeightDp(context, id);
        return buildScroll(context, id, h > 0 ? h : FIXED_DP + 3 * ROW_DP);
    }

    /** 格位放得下几行：竖屏真实高度是 MAX_HEIGHT，MIN_HEIGHT 是横屏的 */
    static int capFor(Context context, int id) {
        int h = boxHeightDp(context, id);
        return h > 0 ? Math.max(0, Math.min(ROW_IDS.length, (int) Math.floor((h - FIXED_DP) / ROW_DP))) : 3;
    }

    /** 竖屏下组件的真实高度是 MAX_HEIGHT，MIN_HEIGHT 是横屏的 */
    private static int boxHeightDp(Context context, int id) {
        try {
            android.os.Bundle opts = AppWidgetManager.getInstance(context).getAppWidgetOptions(id);
            if (opts == null) return 0;
            int min = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0);
            int max = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0);
            boolean landscape = context.getResources().getConfiguration().orientation
                    == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
            int h = landscape ? min : max;
            return h > 0 ? h : Math.max(min, max);
        } catch (Exception ignored) {
            return 0;
        }
    }

    /** 滚动版整卡：演出帧也走它——适配器重绑才会把相位画进 ListView 子视图，
        setScrollPosition 排在 setRemoteAdapter 之后，同一次更新里把视口锚回被点行 */
    static RemoteViews scrollViews(Context context, int widgetId, boolean bitmaps) {
        return buildScroll(context, widgetId, boxHeightDp(context, widgetId), bitmaps);
    }

    private static RemoteViews buildScroll(Context context, int widgetId, float heightDp) {
        return buildScroll(context, widgetId, heightDp, true);
    }

    private static RemoteViews buildScroll(Context context, int widgetId, float heightDp, boolean bitmaps) {
        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.quick_widget_scroll_v2);
        boolean listening = WidgetStore.listening(context);

        Intent adapter = new Intent(context, WidgetListService.class)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
                .setData(Uri.parse("mylist://list/" + widgetId));
        views.setRemoteAdapter(R.id.widget_list, adapter);
        int mutable = android.os.Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
        Intent tick = new Intent(context, WidgetTickActivity.class);
        views.setPendingIntentTemplate(R.id.widget_list, PendingIntent.getActivity(context, 400, tick,
                PendingIntent.FLAG_UPDATE_CURRENT | mutable));

        // 演出帧不带任何父卡 bitmap：同一次更新里父卡与行内两个 setImageViewBitmap 会串缓存，
        // 粒子槽会被皮肤图顶掉；皮肤/渐变/波纹沿用上一次整卡更新的值
        if (bitmaps) {
            views.setImageViewBitmap(R.id.widget_skin,
                    WidgetGlow.frame(context, listening ? glowPhase : WidgetGlow.STATIC, CARD_WIDTH_DP, heightDp));
            // 只有列表真的装不下、末行被裁掉时才铺渐变；装得下时铺了会留下一条多余的色带
            int visible = (int) Math.floor((heightDp - FIXED_DP) / ROW_DP);
            boolean clipped = WidgetStore.tasks(context).length() > visible;
            views.setImageViewBitmap(R.id.widget_list_fade,
                    clipped ? WidgetGlow.fade(context, CARD_WIDTH_DP - 28f) : null);
        }
        int count = WidgetStore.tasks(context).length();
        if (count > 0) {
            views.setScrollPosition(R.id.widget_list, Math.min(scrollAnchor, count - 1));
        }
        decorate(views, context, listening, bitmaps);
        return views;
    }

    /** 两种卡片共用：日期、件数、波纹、语音条 */
    private static void decorate(RemoteViews views, Context context, boolean listening, boolean bitmaps) {
        String hint = WidgetStore.hint(context);
        int open = WidgetStore.openCount(context);
        views.setTextViewText(R.id.widget_date, dateLabel());
        views.setTextViewText(R.id.widget_count, listening ? "聆听中" : (open > 0 ? open + " 件" : "已清空"));
        if (bitmaps) drawRipple(views, context, listening);
        views.setTextViewText(R.id.widget_voice_text,
                listening ? "正在聆听… 再点一下结束"
                        : (hint != null && hint.length() > 0 ? hint : "按一下说，说完自动记"));
        views.setOnClickPendingIntent(R.id.widget_voice_bar, voiceIntent(context, listening));
        views.setOnClickPendingIntent(R.id.widget_date, openAppIntent(context, 300));
        views.setOnClickPendingIntent(R.id.widget_count, openAppIntent(context, 300));
    }

    private static RemoteViews build(Context context, int cap) {
        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.quick_widget);

        boolean listening = WidgetStore.listening(context);
        JSONArray tasks = WidgetStore.tasks(context);

        int shown = 0;
        for (int i = 0; i < ROW_IDS.length; i++) {
            JSONObject task = i < cap ? tasks.optJSONObject(i) : null;
            String id = task == null ? "" : task.optString("id", "");
            if (task == null || id.length() == 0) {
                views.setViewVisibility(ROW_IDS[i], View.GONE);
                continue;
            }
            shown++;
            views.setViewVisibility(ROW_IDS[i], View.VISIBLE);
            views.setImageViewResource(ROW_ICONS[i], R.drawable.widget_ring);
            views.setTextViewText(ROW_TEXTS[i], title(task));
            views.setTextColor(ROW_TEXTS[i], rowColor(task));
            int dot = dotColor(task);
            if (dot != 0) {
                views.setViewVisibility(ROW_DOTS[i], View.VISIBLE);
                views.setInt(ROW_DOTS[i], "setColorFilter", dot);
            } else {
                views.setViewVisibility(ROW_DOTS[i], View.GONE);
            }
            views.setOnClickPendingIntent(ROW_IDS[i], tickIntent(context, id, 100 + i));
            views.setFloat(ROW_CONTENTS[i], "setScaleX", 1f);
            views.setFloat(ROW_CONTENTS[i], "setScaleY", 1f);
            views.setFloat(ROW_CONTENTS[i], "setTranslationX", 0f);
            views.setViewVisibility(ROW_CONTENTS[i], View.VISIBLE);
            views.setViewVisibility(ROW_FX[i], View.GONE);
            WidgetTick.applyStatic(context, views, i, task);
        }

        boolean empty = shown == 0;
        views.setViewVisibility(R.id.widget_empty, empty ? View.VISIBLE : View.GONE);
        if (empty) {
            views.setTextViewText(R.id.widget_empty,
                    WidgetStore.synced(context) ? "今天清空了，说一句记一条" : "打开 App 同步一次待办");
        }

        drawSkin(views, context, listening, shown);
        decorate(views, context, listening, true);
        return views;
    }

    /* ---------------- 聆听中的水波纹 ----------------
       桌面上没有动画引擎，只能靠服务每隔 120ms 重画一帧：
       两个圆环错开半个周期，边走边淡，看上去像从话筒扩散出去的水波。 */
    private static void drawRipple(RemoteViews views, Context context, boolean listening) {
        if (!listening) {
            for (int id : RIPPLE_VIEWS) views.setViewVisibility(id, View.GONE);
            return;
        }
        float density = context.getResources().getDisplayMetrics().density;
        int phase = ripplePhase;
        for (int k = 0; k < RIPPLE_VIEWS.length; k++) {
            int id = RIPPLE_VIEWS[k];
            int step = (phase + k * (RIPPLE_STEPS / 2)) % RIPPLE_STEPS;
            int pad = Math.round(step * 1.05f * density);
            int frame = Math.min(RIPPLE_FRAMES.length - 1, step * RIPPLE_FRAMES.length / RIPPLE_STEPS);
            views.setViewVisibility(id, View.VISIBLE);
            views.setImageViewResource(id, RIPPLE_FRAMES[frame]);
            views.setViewPadding(id, pad, pad, pad, pad);
        }
    }

    /* ---------------- 卡片皮肤：底色 + 聆听流光 ----------------
       卡片高度随内容变（空状态 / 1~4 条），位图按布局常量算出来的尺寸烘，
       底色和光弧画在同一张图里，fitXY 怎么拉伸都不会让光弧跟圆角错开。
       组件本身不再有 background，全靠这张图，所以非聆听态也要下发静态帧。 */
    private static void drawSkin(RemoteViews views, Context context, boolean listening, int shown) {
        views.setImageViewBitmap(R.id.widget_skin,
                WidgetGlow.frame(context, listening ? glowPhase : WidgetGlow.STATIC,
                        CARD_WIDTH_DP, contentHeightDp(shown)));
    }

    /** 卡片高度（dp）：固定部分 + 内容（空状态是 minHeight 26dp） */
    private static float contentHeightDp(int shown) {
        float rows = shown > 0 ? shown * ROW_DP : 26f;
        return FIXED_DP + rows;
    }

    static String title(JSONObject task) {
        String title = task.optString("title", "").trim();
        if (title.length() == 0) title = "（未命名）";
        return title;
    }

    /** 行文字颜色：逾期用淡黄（和 App 内一致），其余按截止热度白→暖橙→红 */
    static int rowColor(JSONObject task) {
        long due = task.optLong("due", 0);
        if (due <= 0) return 0xFFFFFFFF;
        long left = due - System.currentTimeMillis();
        if (left <= 0) return 0xFFEBD9A6;
        return heatColor(1 - left / 86400000.0);
    }

    /** 分类色点：解析页面推过来的 hex 颜色，无效 / 缺省返回 0（隐藏小点） */
    static int dotColor(JSONObject task) {
        String raw = task.optString("color", "").trim();
        if (raw.length() == 0) return 0;
        try {
            return Color.parseColor(raw);
        } catch (Exception e) {
            return 0;
        }
    }

    /** 剩余时间的热度：24 小时内从 0 升到 1，逾期为 1（和 App 内同一套算法） */
    private static double heat(JSONObject task) {
        long due = task.optLong("due", 0);
        if (due <= 0) return 0;
        long left = due - System.currentTimeMillis();
        if (left <= 0) return 1;
        return Math.max(0, Math.min(1, 1 - left / 86400000.0));
    }

    /** 0 保持白色，靠近截止转暖橙再转红；桌面小组件做不了闪烁，只能用颜色提醒 */
    private static int heatColor(double heat) {
        double h = Math.max(0, Math.min(1, heat));
        if (h <= 0.001) return 0xFFFFFFFF;
        int warm = 0xFFFFB86B;
        int hot = 0xFFFF5E6C;
        int from = h < 0.5 ? 0xFFFFFFFF : warm;
        int to = h < 0.5 ? warm : hot;
        double k = h < 0.5 ? h * 2 : (h - 0.5) * 2;
        int r = (int) Math.round(((from >> 16) & 0xFF) + (((to >> 16) & 0xFF) - ((from >> 16) & 0xFF)) * k);
        int g = (int) Math.round(((from >> 8) & 0xFF) + (((to >> 8) & 0xFF) - ((from >> 8) & 0xFF)) * k);
        int b = (int) Math.round((from & 0xFF) + ((to & 0xFF) - (from & 0xFF)) * k);
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    private static String dateLabel() {
        try {
            return new SimpleDateFormat("M月d日 · EEE", Locale.CHINA).format(new Date());
        } catch (Exception e) {
            return "今天";
        }
    }

    /* 走透明跳板 Activity 而不是广播：进程被缓存冻结时广播会被挂起，
       桌面上点勾选就毫无反应；起 Activity 会先把进程解冻。 */
    private static PendingIntent tickIntent(Context context, String id, int code) {
        Intent intent = new Intent(context, WidgetTickActivity.class)
                .setData(Uri.parse("mylist://task/" + id))
                .putExtra("id", id);
        return PendingIntent.getActivity(context, code, intent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private static PendingIntent voiceIntent(Context context, boolean listening) {
        // 走广播而不是直接起服务：先判断能不能录，避免被系统按「前台服务超时」杀掉
        Intent intent = new Intent(context, QuickWidget.class)
                .setData(Uri.parse("mylist://voice"))
                .setAction(listening ? ACTION_VOICE_STOP : ACTION_VOICE);
        return PendingIntent.getBroadcast(context, 200, intent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private static PendingIntent openAppIntent(Context context, int code) {
        Intent intent = new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(context, code, intent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }
}
