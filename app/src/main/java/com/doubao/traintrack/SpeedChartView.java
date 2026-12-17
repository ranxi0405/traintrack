package com.doubao.traintrack;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.util.AttributeSet;
import android.view.View;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 自绘速度曲线（速度 - 时间） */
class SpeedChartView extends View {
    private final List<TrackPoint> pts = new ArrayList<>();
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);

    SpeedChartView(Context c) {
        super(c);
        init();
    }

    SpeedChartView(Context c, AttributeSet a) {
        super(c, a);
        init();
    }

    private void init() {
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(dp(2.4f));
        p.setStrokeJoin(Paint.Join.ROUND);
        p.setStrokeCap(Paint.Cap.ROUND);
        grid.setColor(0xFF23344F);
        grid.setStrokeWidth(dp(1f));
        txt.setColor(Ui.SUB);
        txt.setTextSize(dp(10f));
        txt.setTypeface(Typeface.DEFAULT);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    /** 峰值标注用统计口径的最高速（不再从点里现挑，免得把单帧毛刺又画上去） */
    void setPeak(float kmh) {
        peak = kmh;
        invalidate();
    }

    void setPoints(List<TrackPoint> list) {
        pts.clear();
        if (list != null) {
            pts.addAll(list);
        }
        invalidate();
    }

    private float peak = 0f;

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float left = dp(34f), right = getWidth() - dp(8f);
        float top = dp(12f), bottom = getHeight() - dp(20f);
        if (right <= left || bottom <= top) {
            return;
        }
        if (pts.size() < 2) {
            txt.setTextAlign(Paint.Align.CENTER);
            canvas.drawText("暂无速度数据", getWidth() / 2f, getHeight() / 2f, txt);
            return;
        }

        float max = peak > 0 ? peak : 0f;
        for (TrackPoint q : pts) {
            if (q.kmh() > max) {
                max = q.kmh();
            }
        }
        float upper = Math.max(20f, (float) (Math.ceil(max / 20.0) * 20.0));
        long t0 = pts.get(0).ts;
        long t1 = pts.get(pts.size() - 1).ts;
        float span = Math.max(1f, t1 - t0);

        // 横向网格 + Y 轴刻度
        for (int i = 0; i <= 2; i++) {
            float v = upper * i / 2f;
            float y = bottom - (bottom - top) * (v / upper);
            canvas.drawLine(left, y, right, y, grid);
            txt.setTextAlign(Paint.Align.RIGHT);
            canvas.drawText(String.format(Locale.CHINA, "%.0f", v), left - dp(6f), y + dp(3.5f), txt);
        }

        // 按时间窗"中值"来画：屏幕上横轴一格就是几十秒，取窗口内的中位速度才看得出"这一路跑多快"，
        // 1.9.8 用的平均值还是会被窗口里那几帧乱跳带高、被几帧 0 带低，屏幕上就是锯齿；中值两头都不吃
        int cols = Math.max(2, (int) (right - left));
        int cnt0 = pts.size();
        long perPxMs = (long) Math.max(1000L, span / cols);
        // 窗口取 4.5 个像素宽（手机上一格约 50 秒，合计近 2 分钟半），短行程按 span/6 收窄，别糊成一坨
        long halfWin = Math.max(30000L, (long) (perPxMs * 6.5));
        halfWin = Math.min(halfWin, Math.max(20000L, (long) (span / 5)));
        float cap = upper * 1.05f;
        float[] colV = new float[cols];
        float[] sample = new float[40];
        int lo = 0, hi = 0;
        for (int cx = 0; cx < cols; cx++) {
            long tc = t0 + (long) (span * (cx / (double) cols));
            while (lo < cnt0 && pts.get(lo).ts < tc - halfWin) {
                lo++;
            }
            if (hi < lo) {
                hi = lo;
            }
            while (hi < cnt0 && pts.get(hi).ts <= tc + halfWin) {
                hi++;
            }
            int cnt = hi - lo;
            if (cnt <= 0) {
                colV[cx] = cx > 0 ? colV[cx - 1] : 0f;
                continue;
            }
            // 窗内均匀取最多 40 个样本，够代表分布又不至于每列都排上千个数
            int take = Math.min(40, cnt);
            int k = 0;
            for (int s2 = 0; s2 < take; s2++) {
                int idx = lo + (int) ((long) (cnt - 1) * s2 / Math.max(1, take - 1));
                sample[k++] = Math.min(cap, pts.get(idx).kmh());
            }
            for (int s2 = 1; s2 < k; s2++) {         // 小样本插入排序
                float v = sample[s2];
                int j = s2 - 1;
                while (j >= 0 && sample[j] > v) {
                    sample[j + 1] = sample[j];
                    j--;
                }
                sample[j + 1] = v;
            }
            colV[cx] = sample[k / 2];
        }
        // 横着再压两次：单像素的突跳（比如恰好一帧抖到 180）不留台阶
        for (int pass = 0; pass < 3; pass++) {
            float prev = colV[0];
            for (int cx = 1; cx < cols - 1; cx++) {
                float cur = colV[cx];
                colV[cx] = (prev + cur * 2f + colV[cx + 1]) * 0.25f;
                prev = cur;
            }
        }
        Path line = new Path();
        Path fill = new Path();
        boolean started = false;
        for (int cx = 0; cx < cols; cx++) {
            float x = left + cx;
            float y = bottom - (bottom - top) * (Math.min(upper, colV[cx]) / upper);
            if (!started) {
                line.moveTo(x, y);
                fill.moveTo(x, bottom);
                fill.lineTo(x, y);
                started = true;
            } else {
                line.lineTo(x, y);
                fill.lineTo(x, y);
            }
        }
        fill.lineTo(right, bottom);
        fill.close();

        p.setStyle(Paint.Style.FILL);
        p.setShader(new LinearGradient(0, top, 0, bottom,
                Ui.alpha(Ui.ACCENT, 110), Ui.alpha(Ui.ACCENT, 0), Shader.TileMode.CLAMP));
        canvas.drawPath(fill, p);
        p.setShader(null);

        p.setStyle(Paint.Style.STROKE);
        p.setColor(Ui.ACCENT);
        canvas.drawPath(line, p);
        p.setStyle(Paint.Style.FILL);
        p.setShader(null);

        // 起点 / 终点时间
        txt.setTextAlign(Paint.Align.LEFT);
        canvas.drawText(Ui.clock(t0), left, getHeight() - dp(5f), txt);
        txt.setTextAlign(Paint.Align.RIGHT);
        canvas.drawText(Ui.clock(t1), right, getHeight() - dp(5f), txt);

        // 峰值标注（右上角，避免压住刻度）；数值走统计口径，别用曲线上的瞬时毛刺
        txt.setTextAlign(Paint.Align.RIGHT);
        txt.setColor(Ui.TEXT);
        float show = peak > 0 ? peak : max;
        canvas.drawText(String.format(Locale.CHINA, "峰值 %.0f km/h", show), right - dp(2f), top + dp(10f), txt);
        txt.setColor(Ui.SUB);
        txt.setTextAlign(Paint.Align.LEFT);
    }
}
