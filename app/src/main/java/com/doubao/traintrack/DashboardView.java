package com.doubao.traintrack;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;

import java.util.Locale;

/** 指针式速度表盘 */
class DashboardView extends View {
    private static final float START = 150f;
    private static final float SWEEP = 240f;

    private final Paint arcBg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arcFg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tick = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint needle = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint num = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint unit = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF arcRect = new RectF();

    private float max = 350f;
    private float value = 0f;

    DashboardView(Context c) {
        super(c);
        arcBg.setStyle(Paint.Style.STROKE);
        arcBg.setStrokeCap(Paint.Cap.ROUND);
        arcBg.setColor(0xFF1B222B);
        arcFg.setStyle(Paint.Style.STROKE);
        arcFg.setStrokeCap(Paint.Cap.ROUND);
        arcFg.setColor(Ui.ACCENT);
        glow.setStyle(Paint.Style.STROKE);
        glow.setStrokeCap(Paint.Cap.ROUND);
        glow.setColor(Ui.ACCENT);
        glow.setAlpha(55);
        tick.setColor(0xFF39424E);
        label.setColor(0xFF8C98A6);
        label.setTextAlign(Paint.Align.CENTER);
        needle.setColor(0xFFF2F6FA);
        needle.setStrokeCap(Paint.Cap.ROUND);
        num.setColor(Ui.ACCENT);
        num.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        num.setTextAlign(Paint.Align.CENTER);
        unit.setColor(0xFF6FD8CD);
        unit.setTextAlign(Paint.Align.CENTER);
    }

    void setMax(float v) {
        max = Math.max(20f, v);
        invalidate();
    }

    void setValue(float v) {
        value = Math.max(0f, v);
        invalidate();
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    /** 让主刻度落在整齐的数值上：160→20，250→50，350→50，1000→100（飞机档） */
    private float stepFor(float m) {
        if (m <= 100f) {
            return 10f;
        }
        if (m <= 180f) {
            return 20f;
        }
        if (m <= 260f) {
            return 50f;
        }
        if (m <= 600f) {
            return 50f;
        }
        return 100f;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        float cx = w / 2f;
        float cy = h * 0.47f;
        float r = Math.min(w * 0.42f, h * 0.46f);

        arcBg.setStrokeWidth(dp(12f));
        glow.setStrokeWidth(dp(16f));
        arcFg.setStrokeWidth(dp(12f));
        arcRect.set(cx - r, cy - r, cx + r, cy + r);
        canvas.drawArc(arcRect, START, SWEEP, false, arcBg);

        float frac = Math.min(1f, value / max);
        if (frac > 0.002f) {
            canvas.drawArc(arcRect, START, SWEEP * frac, false, glow);
            canvas.drawArc(arcRect, START, SWEEP * frac, false, arcFg);
        }

        // 刻度：小刻度 1/40 圈，主刻度按整齐步长
        float step = stepFor(max);
        int majorCount = Math.round(max / step);
        int minorPerMajor = 5;
        int ticks = majorCount * minorPerMajor;
        for (int i = 0; i <= ticks; i++) {
            float ang = (float) Math.toRadians(START + SWEEP * i / (float) ticks);
            boolean major = (i % minorPerMajor == 0);
            float cos = (float) Math.cos(ang);
            float sin = (float) Math.sin(ang);
            float inner = major ? r * 0.845f : r * 0.895f;
            tick.setColor(major ? 0xFF56656F : 0xFF2E3742);
            tick.setStrokeWidth(major ? dp(2f) : dp(1.3f));
            canvas.drawLine(cx + cos * inner, cy + sin * inner, cx + cos * r * 0.985f, cy + sin * r * 0.985f, tick);
        }
        label.setTextSize(Math.max(dp(9f), r * 0.098f));
        for (int i = 0; i <= majorCount; i++) {
            float ang = (float) Math.toRadians(START + SWEEP * i / (float) majorCount);
            float cos = (float) Math.cos(ang);
            float sin = (float) Math.sin(ang);
            float lr = r * 0.745f;
            canvas.drawText(String.format(Locale.CHINA, "%.0f", step * i),
                    cx + cos * lr, cy + sin * lr + label.getTextSize() * 0.35f, label);
        }

        // 指针
        float nAng = (float) Math.toRadians(START + SWEEP * frac);
        needle.setStrokeWidth(dp(3.2f));
        canvas.drawLine(cx, cy, cx + (float) Math.cos(nAng) * r * 0.78f,
                cy + (float) Math.sin(nAng) * r * 0.78f, needle);
        canvas.drawCircle(cx, cy, dp(6.5f), needle);

        // 数字
        num.setTextSize(r * 0.42f);
        canvas.drawText(value < 9.95f
                ? String.format(Locale.CHINA, "%.1f", value)
                : String.format(Locale.CHINA, "%.0f", value), cx, cy + r * 0.46f, num);
        unit.setTextSize(Math.max(dp(11f), r * 0.115f));
        canvas.drawText("公里/小时", cx, cy + r * 0.66f, unit);
    }
}
