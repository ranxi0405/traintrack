package com.doubao.traintrack;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.util.AttributeSet;
import android.view.View;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 自绘轨迹图：等比投影 + 按速度着色 + 起终点标记 + 比例尺 */
class TrackMapView extends View {
    private final List<TrackPoint> pts = new ArrayList<>();
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bar = new Paint(Paint.ANTI_ALIAS_FLAG);

    // 投影缓存
    private double midLat, minX, maxX, minY, maxY;
    private float scale;
    private float offX, offY;

    TrackMapView(Context c) {
        super(c);
        init();
    }

    TrackMapView(Context c, AttributeSet a) {
        super(c, a);
        init();
    }

    private void init() {
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(dp(3f));
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setStrokeJoin(Paint.Join.ROUND);
        text.setColor(Ui.SUB);
        text.setTextSize(dp(11f));
        text.setTypeface(Typeface.DEFAULT);
        bar.setColor(Ui.SUB);
        bar.setStrokeWidth(dp(2f));
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    void setPoints(List<TrackPoint> list) {
        pts.clear();
        if (list != null) {
            pts.addAll(list);
        }
        invalidate();
    }

    private void prepare() {
        if (pts.size() < 2) {
            return;
        }
        double minLat = 90, maxLat = -90, minLon = 180, maxLon = -180;
        for (TrackPoint p : pts) {
            if (p.lat < minLat) minLat = p.lat;
            if (p.lat > maxLat) maxLat = p.lat;
            if (p.lon < minLon) minLon = p.lon;
            if (p.lon > maxLon) maxLon = p.lon;
        }
        midLat = (minLat + maxLat) / 2.0;
        double kx = 111320.0 * Math.cos(Math.toRadians(midLat));
        double ky = 110540.0;
        minX = minLon * kx;
        maxX = maxLon * kx;
        minY = minLat * ky;
        maxY = maxLat * ky;

        float pad = dp(18f);
        float availW = Math.max(1f, getWidth() - pad * 2);
        float availH = Math.max(1f, getHeight() - pad * 2);
        double w = Math.max(1.0, maxX - minX);
        double h = Math.max(1.0, maxY - minY);
        // 轨迹过小（如刚起步/静止）时给一个最小视野，避免被放大到糊成一片
        double minSpan = 150.0;
        if (w < minSpan || h < minSpan) {
            double cx = (minX + maxX) / 2.0;
            double cy = (minY + maxY) / 2.0;
            double ww = Math.max(w, minSpan);
            double hh = Math.max(h, minSpan);
            minX = cx - ww / 2.0;
            maxX = cx + ww / 2.0;
            minY = cy - hh / 2.0;
            maxY = cy + hh / 2.0;
            w = ww;
            h = hh;
        }
        scale = (float) Math.min(availW / w, availH / h);
        float drawW = (float) (w * scale);
        float drawH = (float) (h * scale);
        offX = (getWidth() - drawW) / 2f;
        offY = (getHeight() - drawH) / 2f;
    }

    private float px(double lon) {
        return offX + (float) ((lon * 111320.0 * Math.cos(Math.toRadians(midLat)) - minX) * scale);
    }

    private float py(double lat) {
        return offY + (float) ((maxY - lat * 110540.0) * scale);
    }

    static int speedColor(float kmh) {
        if (kmh < 1f) return 0xFF6B7F99;
        if (kmh < 40f) return Ui.GREEN;
        if (kmh < 90f) return Ui.ACCENT;
        if (kmh < 160f) return 0xFFFFC857;
        return 0xFFFF7A59;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (pts.size() < 2) {
            text.setTextSize(dp(13f));
            text.setTextAlign(Paint.Align.CENTER);
            canvas.drawText("暂无轨迹", getWidth() / 2f, getHeight() / 2f, text);
            return;
        }
        prepare();

        int step = Math.max(1, pts.size() / 1500);
        Path tunnelPath = new Path();
        boolean tunneling = false;

        TrackPoint prev = pts.get(0);
        for (int i = 1; i < pts.size(); i++) {
            TrackPoint cur = pts.get(i);
            if (i % step != 0 && i != pts.size() - 1) {
                continue;
            }
            float x1 = px(prev.lon), y1 = py(prev.lat);
            float x2 = px(cur.lon), y2 = py(cur.lat);
            if (cur.interp) {
                if (!tunneling) {
                    tunnelPath.moveTo(x1, y1);
                    tunneling = true;
                }
                tunnelPath.lineTo(x2, y2);
            } else {
                tunneling = false;
                line.setColor(speedColor(cur.kmh()));
                line.setAlpha(90);
                line.setStrokeWidth(dp(6f));
                canvas.drawLine(x1, y1, x2, y2, line);
                line.setAlpha(255);
                line.setStrokeWidth(dp(2.6f));
                canvas.drawLine(x1, y1, x2, y2, line);
            }
            prev = cur;
        }

        // 隧道段（虚线）
        line.setColor(0xFF7B8CA6);
        line.setStrokeWidth(dp(2f));
        line.setPathEffect(new DashPathEffect(new float[]{dp(5f), dp(5f)}, 0));
        canvas.drawPath(tunnelPath, line);
        line.setPathEffect(null);

        // 起点 / 终点
        TrackPoint a = pts.get(0);
        TrackPoint b = pts.get(pts.size() - 1);
        dot.setColor(Ui.GREEN);
        canvas.drawCircle(px(a.lon), py(a.lat), dp(6f), dot);
        dot.setColor(Ui.WARN);
        canvas.drawCircle(px(b.lon), py(b.lat), dp(6f), dot);

        // 比例尺
        drawScale(canvas);
    }

    private void drawScale(Canvas canvas) {
        double metersPerPx = 1.0 / scale;
        double targetPx = dp(90f);
        double targetMeters = metersPerPx * targetPx;
        double nice = niceDistance(targetMeters);
        float lenPx = (float) (nice / metersPerPx);
        if (lenPx < dp(20f) || lenPx > getWidth() * 0.7f) {
            return;
        }
        float x0 = dp(16f);
        float y0 = getHeight() - dp(14f);
        canvas.drawLine(x0, y0, x0 + lenPx, y0, bar);
        canvas.drawLine(x0, y0 - dp(4f), x0, y0 + dp(4f), bar);
        canvas.drawLine(x0 + lenPx, y0 - dp(4f), x0 + lenPx, y0 + dp(4f), bar);
        text.setTextAlign(Paint.Align.LEFT);
        text.setTextSize(dp(11f));
        String label = nice >= 1000
                ? String.format(Locale.CHINA, "%.0f km", nice / 1000.0)
                : String.format(Locale.CHINA, "%.0f m", nice);
        canvas.drawText(label, x0, y0 - dp(8f), text);
    }

    private static double niceDistance(double meters) {
        double[] steps = {50, 100, 200, 500, 1000, 2000, 5000, 10000, 20000, 50000, 100000, 200000, 500000};
        for (double s : steps) {
            if (s >= meters) {
                return s;
            }
        }
        return 1000000;
    }
}
