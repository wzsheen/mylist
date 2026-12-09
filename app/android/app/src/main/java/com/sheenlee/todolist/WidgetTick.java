package com.sheenlee.todolist;

import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.Handler;
import android.os.Looper;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.View;
import android.widget.RemoteViews;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 桌面勾选的四段演出：对勾 → 放大1.05 → 抖动 → 粒子消散，演完才真正勾掉。
 *
 * RemoteViews 没有动画引擎，沿用波纹/流光的老办法：主线程 Handler 每 40ms 推一帧。
 * 静态卡走 partiallyUpdateAppWidget 只改被点行；滚动卡的 ListView 子视图吃不到 partial，
 * 改走整卡更新触发适配器重绑，把相位画进被点行，同一次更新里锚回视口。
 * 粒子不是截图来的：按行内同样的字号/颜色/位置自绘一份副本，再按 2dp 网格采样成粒子。
 */
final class WidgetTick {

    private static final long TICK_MS = 150;
    private static final long SCALE_MS = 180;
    private static final long SHAKE_MS = 300;
    private static final long DUST_MS = 520;
    private static final long TOTAL_MS = TICK_MS + SCALE_MS + SHAKE_MS + DUST_MS;
    private static final long FRAME_MS = 40;

    /** 行内容宽：卡片 280dp 减左右各 14dp 内边距，与两种布局一致 */
    private static final float ROW_W_DP = 252f;
    private static final float ROW_H_DP = 26f;
    private static final int MAX_PARTICLES = 460;

    private static final Map<String, Anim> ANIMS = new ConcurrentHashMap<>();
    private static final Handler HANDLER = new Handler(Looper.getMainLooper());
    private static Context appCtx;
    private static boolean running;

    private static final class Anim {
        final String id;
        final JSONObject task;
        final long start = System.currentTimeMillis();
        boolean seeded;
        int w, h, cell;
        float[] x, y, vx, vy, delay, life;
        int[] color;

        Anim(String id, JSONObject task) {
            this.id = id;
            this.task = task;
        }
    }

    private WidgetTick() {
    }

    static JSONObject find(Context context, String id) {
        if (id == null) return null;
        JSONArray tasks = WidgetStore.tasks(context);
        for (int i = 0; i < tasks.length(); i++) {
            JSONObject t = tasks.optJSONObject(i);
            if (t != null && id.equals(t.optString("id"))) return t;
        }
        return null;
    }

    static void start(Context context, String id) {
        if (id == null || id.length() == 0 || ANIMS.containsKey(id)) return;
        JSONObject task = find(context, id);
        if (task == null) return;
        appCtx = context.getApplicationContext();
        ANIMS.put(id, new Anim(id, task));
        if (!running) {
            running = true;
            HANDLER.postDelayed(FRAME, FRAME_MS);
        }
    }

    private static final Runnable FRAME = new Runnable() {
        @Override
        public void run() {
            frame();
        }
    };

    private static void frame() {
        Context context = appCtx;
        if (context == null) {
            running = false;
            return;
        }
        long now = System.currentTimeMillis();
        List<String> done = new ArrayList<>();
        for (Anim a : ANIMS.values()) {
            if (now - a.start >= TOTAL_MS) done.add(a.id);
        }
        for (String id : done) {
            ANIMS.remove(id);
            if (WidgetStore.markDone(context, id)) WidgetStore.enqueue(context, "done", id, null);
        }
        if (!done.isEmpty()) complete(context);
        push(context);
        if (ANIMS.isEmpty()) running = false;
        else HANDLER.postDelayed(FRAME, FRAME_MS);
    }

    /** 把当前相位推上桌面：静态卡 partial 只改被点行；滚动卡整卡重绑，视口锚在被点行 */
    private static void push(Context context) {
        if (ANIMS.isEmpty()) return;
        try {
            AppWidgetManager manager = AppWidgetManager.getInstance(context);
            int[] ids = manager.getAppWidgetIds(new ComponentName(context, QuickWidget.class));
            if (ids == null || ids.length == 0) return;
            JSONArray tasks = WidgetStore.tasks(context);
            int count = tasks.length();
            for (int widgetId : ids) {
                if (count > QuickWidget.capFor(context, widgetId)) {
                    // ListView 子视图吃不到 partial：整卡更新触发适配器重绑把相位画进被点行，
                    // 同一次更新里 setScrollPosition 排在适配器之后，把视口锚回被点行
                    manager.updateAppWidget(widgetId, QuickWidget.scrollViews(context, widgetId, false));
                    continue;
                }
                RemoteViews partial = new RemoteViews(context.getPackageName(), R.layout.quick_widget);
                boolean any = false;
                for (int i = 0; i < QuickWidget.ROW_ICONS.length && i < count; i++) {
                    JSONObject t = tasks.optJSONObject(i);
                    if (t == null) continue;
                    Anim a = ANIMS.get(t.optString("id"));
                    if (a == null) continue;
                    apply(context, partial, QuickWidget.ROW_ICONS[i],
                            QuickWidget.ROW_CONTENTS[i], QuickWidget.ROW_FX[i], a);
                    any = true;
                }
                if (any) manager.partiallyUpdateAppWidget(widgetId, partial);
            }
        } catch (Exception error) {
            android.util.Log.w("WidgetTick", "推帧失败", error);
        }
    }

    /** 演完收尾：整卡更新把勾掉后的新镜像和件数/渐变一次画齐，视口保持锚点 */
    private static void complete(Context context) {
        try {
            AppWidgetManager manager = AppWidgetManager.getInstance(context);
            int[] ids = manager.getAppWidgetIds(new ComponentName(context, QuickWidget.class));
            JSONArray tasks = WidgetStore.tasks(context);
            boolean anyStatic = false;
            List<Integer> scrollIds = new ArrayList<>();
            for (int widgetId : ids) {
                if (tasks.length() <= QuickWidget.capFor(context, widgetId)) {
                    anyStatic = true;
                    continue;
                }
                manager.updateAppWidget(widgetId, QuickWidget.scrollViews(context, widgetId, true));
                scrollIds.add(widgetId);
            }
            if (anyStatic) QuickWidget.renderAll(context);
            if (!scrollIds.isEmpty()) {
                int[] changed = new int[scrollIds.size()];
                for (int i = 0; i < changed.length; i++) changed[i] = scrollIds.get(i);
                manager.notifyAppWidgetViewDataChanged(changed, R.id.widget_list);
            }
        } catch (Exception error) {
            android.util.Log.w("WidgetTick", "收尾失败", error);
            QuickWidget.renderAll(context);
        }
    }

    /** 滚动列表槽行：无演出时复位（ListView 会回收复用行视图） */
    static void applySlot(Context context, RemoteViews row, int slot, String id) {
        Anim a = ANIMS.get(id);
        if (a == null) {
            row.setImageViewResource(QuickWidget.S_ICONS[slot], R.drawable.widget_ring);
            row.setViewVisibility(QuickWidget.S_CONTENTS[slot], View.VISIBLE);
            row.setViewVisibility(QuickWidget.S_FX[slot], View.GONE);
            row.setFloat(QuickWidget.S_CONTENTS[slot], "setScaleX", 1f);
            row.setFloat(QuickWidget.S_CONTENTS[slot], "setScaleY", 1f);
            row.setFloat(QuickWidget.S_CONTENTS[slot], "setTranslationX", 0f);
            return;
        }
        apply(context, row, QuickWidget.S_ICONS[slot], QuickWidget.S_CONTENTS[slot], QuickWidget.S_FX[slot], a);
    }

    /** 静态卡片行：整卡重画时也要带上演出相位 */
    static void applyStatic(Context context, RemoteViews views, int slot, JSONObject task) {
        Anim a = ANIMS.get(task.optString("id"));
        if (a == null) return;
        apply(context, views, QuickWidget.ROW_ICONS[slot],
                QuickWidget.ROW_CONTENTS[slot], QuickWidget.ROW_FX[slot], a);
    }

    private static void apply(Context context, RemoteViews views, int iconId, int contentId, int fxId, Anim a) {
        long t = System.currentTimeMillis() - a.start;
        float density = context.getResources().getDisplayMetrics().density;
        views.setImageViewResource(iconId, R.drawable.widget_check);
        views.setFloat(contentId, "setScaleX", scale(t));
        views.setFloat(contentId, "setScaleY", scale(t));
        views.setFloat(contentId, "setTranslationX", shake(t) * density);
        if (t < TICK_MS + SCALE_MS + SHAKE_MS) {
            views.setViewVisibility(contentId, View.VISIBLE);
            views.setViewVisibility(fxId, View.GONE);
        } else {
            views.setViewVisibility(contentId, View.INVISIBLE);
            views.setViewVisibility(fxId, View.VISIBLE);
            views.setImageViewBitmap(fxId, dust(context, a, t - (TICK_MS + SCALE_MS + SHAKE_MS)));
        }
    }

    private static float scale(long t) {
        if (t < TICK_MS) return 1f;
        if (t < TICK_MS + SCALE_MS) {
            float p = (t - TICK_MS) / (float) SCALE_MS;
            float e = 1f - (1f - p) * (1f - p) * (1f - p);
            return 1f + 0.05f * e;
        }
        return 1.05f;
    }

    /** 两个周期的衰减正弦，25fps 下不会采样混叠 */
    private static float shake(long t) {
        long s = t - TICK_MS - SCALE_MS;
        if (s < 0 || s >= SHAKE_MS) return 0f;
        double p = s / (double) SHAKE_MS;
        return (float) (Math.sin(p * Math.PI * 4) * 2.0 * (1 - p));
    }

    /* ---------------- 粒子 ---------------- */

    private static Bitmap dust(Context context, Anim a, long td) {
        if (!a.seeded) seed(context, a);
        float density = context.getResources().getDisplayMetrics().density;
        Bitmap bitmap = Bitmap.createBitmap(a.w, a.h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        float ts = td / 1000f;
        for (int i = 0; i < a.x.length; i++) {
            float p = (td - a.delay[i]) / a.life[i];
            if (p > 1f) continue;
            float alpha = p < 0f ? 1f : (float) Math.pow(1f - p, 1.35);
            float size = a.cell * (1f - 0.45f * Math.max(0f, p));
            float px = a.x[i] + a.vx[i] * ts;
            float py = a.y[i] + a.vy[i] * ts - 14f * density * ts * ts;
            paint.setColor(a.color[i]);
            paint.setAlpha(Math.round(alpha * 255));
            canvas.drawRect(px, py, px + size, py + size, paint);
        }
        return bitmap;
    }

    /** 自绘一份与行内一致的副本（对勾圆 + 分类点 + 标题），按网格采样成粒子 */
    private static void seed(Context context, Anim a) {
        float d = context.getResources().getDisplayMetrics().density;
        a.w = Math.max(16, Math.round(ROW_W_DP * d));
        a.h = Math.max(8, Math.round(ROW_H_DP * d));
        a.cell = Math.max(2, Math.round(2f * d));
        Bitmap src = Bitmap.createBitmap(a.w, a.h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(src);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        float oy = 4f * d;
        paint.setColor(0xFF7A4FD2);
        canvas.drawCircle(9f * d, oy + 9f * d, 8.1f * d, paint);
        paint.setColor(0xFFFFFFFF);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.9f * d);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        Path tick = new Path();
        tick.moveTo(5.2f * d, oy + 9.1f * d);
        tick.lineTo(7.9f * d, oy + 11.8f * d);
        tick.lineTo(12.8f * d, oy + 6.4f * d);
        canvas.drawPath(tick, paint);
        paint.setStyle(Paint.Style.FILL);

        int dot = QuickWidget.dotColor(a.task);
        if (dot != 0) {
            paint.setColor(dot);
            canvas.drawCircle(30.5f * d, 13f * d, 3.5f * d, paint);
        }

        TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        text.setTextSize(13f * d);
        text.setColor(QuickWidget.rowColor(a.task));
        CharSequence line = TextUtils.ellipsize(QuickWidget.title(a.task), text,
                a.w - 41f * d, TextUtils.TruncateAt.END);
        Paint.FontMetrics fm = text.getFontMetrics();
        canvas.drawText(line.toString(), 41f * d, a.h / 2f - (fm.ascent + fm.descent) / 2f, text);

        List<float[]> pos = new ArrayList<>();
        List<Integer> colors = new ArrayList<>();
        for (int y = a.cell / 2; y < a.h; y += a.cell) {
            for (int x = a.cell / 2; x < a.w; x += a.cell) {
                int px = src.getPixel(x, y);
                if ((px >>> 24) > 50) {
                    pos.add(new float[]{x, y});
                    colors.add(px);
                }
            }
        }
        src.recycle();

        int stride = Math.max(1, (int) Math.ceil(pos.size() / (double) MAX_PARTICLES));
        int n = (pos.size() + stride - 1) / stride;
        a.x = new float[n];
        a.y = new float[n];
        a.vx = new float[n];
        a.vy = new float[n];
        a.delay = new float[n];
        a.life = new float[n];
        a.color = new int[n];
        Random random = new Random(a.id.hashCode());
        int k = 0;
        for (int i = 0; i < pos.size(); i += stride) {
            float[] xy = pos.get(i);
            double ang = Math.atan2(xy[1] - a.h / 2f, xy[0] - a.w / 2f) + (random.nextFloat() - 0.5f) * 1.2;
            float speed = (16f + random.nextFloat() * 30f) * d;
            a.x[k] = xy[0];
            a.y[k] = xy[1];
            a.vx[k] = (float) Math.cos(ang) * speed;
            a.vy[k] = (float) Math.sin(ang) * speed * 0.7f - 10f * d;
            a.delay[k] = random.nextFloat() * 120f;
            a.life[k] = 240f + random.nextFloat() * 160f;
            a.color[k] = colors.get(i);
            k++;
        }
        a.seeded = true;
    }
}