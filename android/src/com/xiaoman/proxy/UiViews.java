package com.xiaoman.proxy;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.View;

import java.util.List;
import java.util.Random;

/**
 * 设计系统 tokens（先定系统再写组件；展示馆金铜 + X/Mobbin 调研公式）：
 * 配色：近黑底 #0D0F12（非纯黑）+ 唯一强调色哑光金铜 #C9A86A，
 *       状态色克制（已连=强调色/连接中=琥珀/断开=中性灰/错误才红）。
 * 玻璃卡：白 5% 半透明渐变 + 1px 内描边 + 顶部高光线（纯 Java 模拟 blur）。
 * 背景：一处缓慢漂移光晕 + 2-4% 细噪点。数字：等宽 tabular 不抖。
 * 间距：8px 网格（8/16/24/32）。圆角：卡 24 / 内嵌 16 / 胶囊全圆。
 * 动效：200-350ms 弹簧（按下 scale .97 + overshoot 回弹）。
 * 禁用：紫蓝渐变、emoji 图标、三卡片模板、过饱和发光描边。
 */
final class Theme {
    static final int BG = Color.rgb(0x0D, 0x0F, 0x12);
    static final int BG2 = Color.rgb(0x11, 0x14, 0x18);
    static final int SURFACE = Color.rgb(0x16, 0x19, 0x1D);
    static final int SURFACE2 = Color.rgb(0x1C, 0x20, 0x25);
    static final int SURFACE3 = Color.rgb(0x24, 0x29, 0x30);
    static final int INK = Color.rgb(0xF2, 0xF0, 0xEA);
    static final int INK2 = Color.argb(163, 0xF2, 0xF0, 0xEA);
    static final int INK3 = Color.argb(97, 0xF2, 0xF0, 0xEA);
    static final int LINE = Color.argb(20, 255, 255, 255);
    static final int LINE_HI = Color.argb(41, 255, 255, 255);
    static final int ACCENT = Color.rgb(0xC9, 0xA8, 0x6A);
    static final int ACCENT_INK = Color.rgb(0x1A, 0x15, 0x09);
    static final int SAGE = Color.rgb(0x9D, 0xB0, 0x8C);
    static final int CLAY = Color.rgb(0xC4, 0x7B, 0x5A);
    static final int RED = Color.rgb(0xD9, 0x6A, 0x5E);

    private Theme() {
    }

    static int withAlpha(int color, int alpha) {
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color));
    }

    static int latencyColor(long ms) {
        switch (Latency.grade(ms)) {
            case EXCELLENT:
                return SAGE;
            case GOOD:
                return ACCENT;
            case FAIR:
                return CLAY;
            case POOR:
                return RED;
            default:
                return INK3;
        }
    }
}

/** 全屏背景：暖黑渐变 + 三团慢漂移径向光晕 + 颗粒噪点。 */
final class GlowBackgroundView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float[] noiseX = new float[900];
    private final float[] noiseY = new float[900];
    private final long startMs = System.currentTimeMillis();

    GlowBackgroundView(Context context) {
        super(context);
        Random random = new Random(42);
        for (int i = 0; i < noiseX.length; i++) {
            noiseX[i] = random.nextFloat();
            noiseY[i] = random.nextFloat();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w == 0 || h == 0) {
            return;
        }
        paint.setShader(new LinearGradient(0, 0, 0, h, Theme.BG2, Theme.BG,
                Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, w, h, paint);
        paint.setShader(null);

        double t = (System.currentTimeMillis() - startMs) / 1000.0;
        // 只留一处缓慢漂移的金铜光晕（克制，不铺满）
        orb(canvas, (float) (w * 0.50 + Math.sin(t / 14.0) * w * 0.10),
                (float) (h * 0.30 + Math.cos(t / 17.0) * h * 0.04),
                w * 0.62f, Theme.ACCENT, 40);

        // 2-4% 细噪点压数码感
        paint.setColor(Color.argb(8, 255, 255, 255));
        for (int i = 0; i < noiseX.length; i++) {
            canvas.drawPoint(noiseX[i] * w, noiseY[i] * h, paint);
        }
        postInvalidateDelayed(50);
    }

    private void orb(Canvas canvas, float cx, float cy, float radius,
                     int color, int alpha) {
        paint.setShader(new RadialGradient(cx, cy, radius,
                Theme.withAlpha(color, alpha), Color.TRANSPARENT,
                Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, radius, paint);
        paint.setShader(null);
    }
}

/**
 * 呼吸光晕大开关：未连灰、连接中金色脉冲扩散环、已连金色呼吸光晕、
 * 出错陶土红。电源符号手绘，中心文案由 Activity 叠 TextView 不便对齐，
 * 故直接在 View 内绘制。
 */
final class PowerButtonView extends View {
    static final int STATE_IDLE = 0;
    static final int STATE_CONNECTING = 1;
    static final int STATE_CONNECTED = 2;
    static final int STATE_ERROR = 3;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int state = STATE_IDLE;
    private String label = "开启";
    private final long startMs = System.currentTimeMillis();

    PowerButtonView(Context context) {
        super(context);
        setClickable(true);
    }

    void setState(int newState, String newLabel) {
        state = newState;
        label = newLabel;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        float base = Math.min(getWidth(), getHeight()) / 2f;
        float discR = base * 0.72f; // 圆盘约占屏宽 46%
        double t = (System.currentTimeMillis() - startMs) / 1000.0;
        float density = getResources().getDisplayMetrics().density;

        int glowColor = state == STATE_CONNECTED || state == STATE_CONNECTING
                ? Theme.ACCENT
                : state == STATE_ERROR ? Theme.RED : Theme.INK3;

        // 外层呼吸光晕
        float breath = state == STATE_CONNECTED
                ? 0.92f + 0.08f * (float) Math.sin(t * 2.2)
                : state == STATE_CONNECTING
                ? 0.85f + 0.15f * (float) Math.sin(t * 5.0)
                : 0.55f;
        paint.setStyle(Paint.Style.FILL);
        paint.setShader(new RadialGradient(cx, cy, base,
                Theme.withAlpha(glowColor, (int) (64 * breath)),
                Color.TRANSPARENT, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, base, paint);
        paint.setShader(null);

        // 连接中：扩散脉冲环
        if (state == STATE_CONNECTING) {
            for (int i = 0; i < 2; i++) {
                float phase = (float) ((t * 0.7 + i * 0.5) % 1.0);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(2 * density);
                paint.setColor(Theme.withAlpha(Theme.ACCENT,
                        (int) (140 * (1 - phase))));
                canvas.drawCircle(cx, cy, discR + phase * base * 0.34f, paint);
            }
        }

        // 外圈细环：断开中性灰、已连强调色；已连再加一圈缓慢波纹
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.2f * density);
        paint.setColor(state == STATE_CONNECTED
                ? Theme.withAlpha(Theme.ACCENT, 130)
                : state == STATE_CONNECTING
                ? Theme.withAlpha(Theme.ACCENT, 70)
                : Theme.LINE_HI);
        canvas.drawCircle(cx, cy, discR + 10 * density, paint);
        if (state == STATE_CONNECTED) {
            float phase = (float) ((t * 0.35) % 1.0);
            paint.setColor(Theme.withAlpha(Theme.ACCENT,
                    (int) (70 * (1 - phase))));
            canvas.drawCircle(cx, cy,
                    discR + 10 * density + phase * base * 0.22f, paint);
        }
        // 连接中：弧形进度（旋转的琥珀弧）
        if (state == STATE_CONNECTING) {
            paint.setStrokeWidth(2.4f * density);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setColor(Theme.ACCENT);
            float ringR = discR + 10 * density;
            RectF ring = new RectF(cx - ringR, cy - ringR, cx + ringR, cy + ringR);
            canvas.drawArc(ring, (float) ((t * 260) % 360), 100, false, paint);
        }

        // 主圆盘：径向渐变 + 高光边 + 软阴影
        paint.setStyle(Paint.Style.FILL);
        paint.setShadowLayer(24 * density, 0, 10 * density,
                Color.argb(120, 0, 0, 0));
        // 玻璃圆盘：白 6% 半透明渐变，已连时透出金铜底色而非实心金块
        int discTop = state == STATE_CONNECTED
                ? Color.argb(215, 0xD9, 0xBE, 0x8A)
                : Color.argb(26, 255, 255, 255);
        int discBottom = state == STATE_CONNECTED
                ? Color.argb(225, 0x9A, 0x7C, 0x46)
                : Color.argb(13, 255, 255, 255);
        paint.setShader(new RadialGradient(
                cx - discR * 0.35f, cy - discR * 0.4f, discR * 1.5f,
                discTop, discBottom, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, discR, paint);
        paint.clearShadowLayer();
        paint.setShader(null);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.2f * density);
        paint.setColor(state == STATE_CONNECTED
                ? Theme.withAlpha(Color.WHITE, 90) : Theme.LINE_HI);
        canvas.drawCircle(cx, cy, discR - density, paint);
        // 顶部内高光弧（玻璃感）
        paint.setStrokeWidth(1.4f * density);
        paint.setColor(Theme.withAlpha(Color.WHITE,
                state == STATE_CONNECTED ? 110 : 55));
        float hlR = discR - 3 * density;
        canvas.drawArc(new RectF(cx - hlR, cy - hlR, cx + hlR, cy + hlR),
                195, 110, false, paint);

        // 电源符号
        int glyph = state == STATE_CONNECTED ? Theme.ACCENT_INK
                : state == STATE_CONNECTING ? Theme.ACCENT
                : state == STATE_ERROR ? Theme.RED : Theme.INK2;
        float glyphR = discR * 0.34f;
        float glyphCy = cy - discR * 0.16f;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeWidth(5 * density);
        paint.setColor(glyph);
        RectF arc = new RectF(cx - glyphR, glyphCy - glyphR,
                cx + glyphR, glyphCy + glyphR);
        canvas.drawArc(arc, -55, 290, false, paint);
        canvas.drawLine(cx, glyphCy - glyphR * 1.25f, cx, glyphCy - glyphR * 0.15f, paint);

        // 中心文案
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(glyph);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setFakeBoldText(true);
        paint.setTextSize(17 * density);
        canvas.drawText(label, cx, cy + discR * 0.52f, paint);
        paint.setFakeBoldText(false);

        if (state == STATE_CONNECTED || state == STATE_CONNECTING) {
            postInvalidateDelayed(33);
        }
    }
}

/** 延迟历史小曲线：金色折线 + 渐变填充，失败点红叉落在底部。 */
final class SparklineView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private List<Long> values;

    SparklineView(Context context) {
        super(context);
    }

    void setValues(List<Long> newValues) {
        values = newValues;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        float density = getResources().getDisplayMetrics().density;
        // 基线网格
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1);
        paint.setColor(Theme.LINE);
        for (int i = 1; i <= 2; i++) {
            float y = h * i / 3f;
            canvas.drawLine(0, y, w, y, paint);
        }
        if (values == null || values.size() < 2) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Theme.INK3);
            paint.setTextSize(11 * density);
            paint.setTextAlign(Paint.Align.CENTER);
            canvas.drawText("等待探测…", w / 2f, h / 2f + 4 * density, paint);
            return;
        }
        long max = 100;
        for (long v : values) {
            if (v > max) {
                max = v;
            }
        }
        float pad = 4 * density;
        float stepX = (w - pad * 2) / (Latency.HISTORY_MAX - 1);
        float startX = w - pad - stepX * (values.size() - 1);

        Path line = new Path();
        Path area = new Path();
        boolean started = false;
        float lastX = 0;
        float lastY = 0;
        for (int i = 0; i < values.size(); i++) {
            long v = values.get(i);
            float x = startX + stepX * i;
            if (v < 0) {
                // 失败：红叉
                float y = h - pad - 3 * density;
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(1.6f * density);
                paint.setColor(Theme.RED);
                float r = 3 * density;
                canvas.drawLine(x - r, y - r, x + r, y + r, paint);
                canvas.drawLine(x - r, y + r, x + r, y - r, paint);
                started = false;
                continue;
            }
            float y = h - pad - (h - pad * 2) * Math.min(1f, v / (float) max);
            if (!started) {
                line.moveTo(x, y);
                area.moveTo(x, h - pad);
                area.lineTo(x, y);
                started = true;
            } else {
                line.lineTo(x, y);
                area.lineTo(x, y);
            }
            lastX = x;
            lastY = y;
        }
        if (started) {
            area.lineTo(lastX, h - pad);
            area.close();
            paint.setStyle(Paint.Style.FILL);
            paint.setShader(new LinearGradient(0, 0, 0, h,
                    Theme.withAlpha(Theme.ACCENT, 70), Color.TRANSPARENT,
                    Shader.TileMode.CLAMP));
            canvas.drawPath(area, paint);
            paint.setShader(null);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2 * density);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setColor(Theme.ACCENT);
            canvas.drawPath(line, paint);
            paint.setStyle(Paint.Style.FILL);
            canvas.drawCircle(lastX, lastY, 3.2f * density, paint);
            paint.setColor(Theme.BG);
            canvas.drawCircle(lastX, lastY, 1.4f * density, paint);
        }
    }
}


/**
 * 玻璃卡背景：白 5% 半透明渐变 + 1px 内描边 + 顶部高光线。
 * 安卓纯 Java 无 backdrop blur，用半透明渐变让背景光晕透出来模拟。
 */
final class GlassDrawable extends android.graphics.drawable.Drawable {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float radiusPx;
    private final float density;

    GlassDrawable(float radiusPx, float density) {
        this.radiusPx = radiusPx;
        this.density = density;
    }

    @Override
    public void draw(Canvas canvas) {
        android.graphics.Rect bounds = getBounds();
        RectF rect = new RectF(bounds.left + density, bounds.top + density,
                bounds.right - density, bounds.bottom - density);
        paint.setStyle(Paint.Style.FILL);
        paint.setShader(new LinearGradient(0, rect.top, 0, rect.bottom,
                Color.argb(18, 255, 255, 255),
                Color.argb(10, 255, 255, 255), Shader.TileMode.CLAMP));
        canvas.drawRoundRect(rect, radiusPx, radiusPx, paint);
        paint.setShader(null);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(density);
        paint.setColor(Theme.LINE);
        canvas.drawRoundRect(rect, radiusPx, radiusPx, paint);
        // 顶部高光线
        paint.setColor(Color.argb(46, 255, 255, 255));
        RectF top = new RectF(rect.left + density, rect.top + density,
                rect.right - density, rect.bottom - density);
        canvas.drawArc(top, 180, 180, false, paint);
    }

    @Override
    public void setAlpha(int alpha) {
    }

    @Override
    public void setColorFilter(android.graphics.ColorFilter colorFilter) {
    }

    @Override
    public int getOpacity() {
        return android.graphics.PixelFormat.TRANSLUCENT;
    }
}
