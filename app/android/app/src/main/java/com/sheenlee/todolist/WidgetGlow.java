package com.sheenlee.todolist;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;

/**
 * 卡片的「皮肤」：底色 + 聆听时的整圈流光。
 *
 * 为什么底色要跟光弧画在同一张位图里：RemoteViews 拿不到卡片的真实像素尺寸，
 * 位图只能按估算的 dp 铺上去让 fitXY 拉伸。一旦卡片真实宽高比和估算不一致，
 * 位图就被非等比拉伸，圆角从正圆变成椭圆 —— 只画光弧的话，光弧的圆角和
 * drawable 背景的圆角就会错开，看着就是「光在圆角处不贴边」。
 * 底色和光弧同在一张图里，被拉伸时一起变形，两者永远严丝合缝。
 *
 * 于是布局里卡片不再自带 background，全部由这张图提供；非聆听态给静态帧。
 */
final class WidgetGlow {

    /** 一圈切成 24 格；服务 120ms 换一帧，约 2.9 秒转一圈 */
    static final int STEPS = 24;
    /** 只要底色、不画光弧的那一帧 */
    static final int STATIC = -1;

    /** 渲染分辨率系数：位图会被 fitXY 放大，流光本身是柔光，降采样看不出来 */
    private static final float SCALE = 0.45f;

    /** 和 res/drawable/widget_card.xml 的 corners 一致 */
    private static final float RADIUS_DP = 26f;
    /**
     * 光弧中心线离卡片边框多远（往内）。亮芯压在内边框上而不是骑在线中间，
     * 既贴边又不会把光撒进内容区。最外层描边半宽要小于它，光才不会溢出圆角。
     */
    private static final float IN_DP = 2.6f;

    /** 一次要烘的帧：24 格 + 静态底图 */
    private static Bitmap[] frames;
    private static Bitmap rest;
    private static int frameWidth, frameHeight;

    private WidgetGlow() {
    }

    /**
     * 取皮肤位图。同尺寸只烘一次，录完音要调 {@link #clear()} 放掉。
     *
     * @param phase  STATIC 表示纯底色；0..STEPS-1 是流光的角度
     * @param widthDp  卡片宽度（不含任何外溢，位图正好铺满卡片）
     * @param heightDp 卡片高度
     */
    static Bitmap frame(Context context, int phase, float widthDp, float heightDp) {
        float density = context.getResources().getDisplayMetrics().density * SCALE;
        int width = Math.max(32, Math.round(widthDp * density));
        int height = Math.max(32, Math.round(heightDp * density));
        if (frames == null || frameWidth != width || frameHeight != height) {
            frames = new Bitmap[STEPS];
            rest = null;
            frameWidth = width;
            frameHeight = height;
        }
        if (phase == STATIC) {
            if (rest == null) rest = render(width, height, STATIC, density);
            return rest;
        }
        int index = ((phase % STEPS) + STEPS) % STEPS;
        Bitmap bitmap = frames[index];
        if (bitmap == null) {
            bitmap = render(width, height, index, density);
            frames[index] = bitmap;
        }
        return bitmap;
    }

    /** 录音结束就放掉，别让二十几张位图一直占着内存 */
    static void clear() {
        frames = null;
        rest = null;
        fade = null;
        fadeWidth = 0;
        frameWidth = 0;
        frameHeight = 0;
    }

    private static Bitmap fade;
    private static int fadeWidth;

    /** 列表末行裁切处的溶解带：透明渐变到卡片底色，硬切口化成柔边 */
    static Bitmap fade(Context context, float widthDp) {
        float density = context.getResources().getDisplayMetrics().density * SCALE;
        int width = Math.max(32, Math.round(widthDp * density));
        int height = Math.max(8, Math.round(22f * density));
        if (fade == null || fadeWidth != width) {
            fadeWidth = width;
            fade = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(fade);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setDither(true);
            paint.setShader(new LinearGradient(0f, 0f, 0f, height,
                    new int[]{0x0050328B, 0x4D50328B, 0xA650328B, 0xCC50328B},
                    new float[]{0f, 0.4f, 0.75f, 1f}, Shader.TileMode.CLAMP));
            canvas.drawRect(0f, 0f, width, height, paint);
        }
        return fade;
    }

    private static Bitmap render(int width, int height, int index, float density) {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);

        float radius = RADIUS_DP * density;
        // 内缩半个像素，让 1dp 亮边完整落在画布内
        RectF body = new RectF(0.5f, 0.5f, width - 0.5f, height - 0.5f);

        // 底色：和 res/drawable/widget_card.xml 同一套渐变（angle=270 → 上亮下深）
        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setDither(true);
        fill.setShader(new LinearGradient(0f, 0f, 0f, height,
                new int[]{0xE0B18CF4, 0xB96E50AD, 0xC050328B},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawRoundRect(body, radius, radius, fill);

        if (index != STATIC) drawArc(canvas, width, height, index, radius, density);

        // 卡片自带的 1dp 亮边，压在渐变外沿
        Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
        edge.setStyle(Paint.Style.STROKE);
        edge.setStrokeWidth(Math.max(1f, density));
        edge.setColor(0xCCC8ACFF);
        canvas.drawRoundRect(body, radius, radius, edge);
        return bitmap;
    }

    private static void drawArc(Canvas canvas, int width, int height, int index,
                                float radius, float density) {
        // 和卡片同心：差值全部从半径里扣，圆角处才和边框平行
        float inset = IN_DP * density;
        RectF ring = new RectF(inset, inset, width - inset, height - inset);
        float ringRadius = Math.max(1f, radius - inset);

        float cx = width / 2f;
        float cy = height / 2f;
        // 从 3 点钟顺时针：尾巴慢慢亮起来 → 一小段近白的高光 → 迅速淡掉
        int[] colors = {0x00C9B4FF, 0x3DC9B4FF, 0xC4FFFFFF, 0xF2FFFFFF, 0x55D9C8FF, 0x00C9B4FF};
        float[] stops = {0f, 0.08f, 0.135f, 0.155f, 0.215f, 0.31f};
        Shader shader = new SweepGradient(cx, cy, colors, stops);
        Matrix matrix = new Matrix();
        matrix.setRotate(index * 360f / STEPS, cx, cy);
        shader.setLocalMatrix(matrix);

        Path path = new Path();
        path.addRoundRect(ring, ringRadius, ringRadius, Path.Direction.CW);

        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setStyle(Paint.Style.STROKE);
        paint.setShader(shader);

        // 由外向内四层：远晕 → 外晕 → 内晕 → 亮芯
        float[] strokes = {5f, 3.4f, 2f, 1f};
        int[] alphas = {20, 46, 110, 235};
        for (int i = 0; i < strokes.length; i++) {
            paint.setStrokeWidth(Math.max(1f, strokes[i] * density));
            paint.setAlpha(alphas[i]);
            canvas.drawPath(path, paint);
        }
    }
}
