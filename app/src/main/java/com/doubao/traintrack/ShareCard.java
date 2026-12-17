package com.doubao.traintrack;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;

import java.util.List;
import java.util.Locale;

/** 生成 1080x1920 的行程分享长图 */
class ShareCard {
    static final int W = 1080;
    static final int H = 1920;

    static Bitmap render(Context ctx, Trip trip, TrackStats st) {
        Bitmap bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);

        Paint bg = new Paint();
        bg.setShader(new LinearGradient(0, 0, 0, H, 0xFF0B1220, 0xFF060A14, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, W, H, bg);
        bg.setShader(null);

        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Ui.ACCENT);
        p.setTextSize(30f);
        p.setTypeface(Typeface.DEFAULT_BOLD);
        c.drawText("列车轨迹", 64f, 108f, p);

        p.setColor(Ui.TEXT);
        p.setTextSize(58f);
        String title = trip.name == null ? "行程" : trip.name;
        while (p.measureText(title) > W - 128f && p.getTextSize() > 34f) {
            p.setTextSize(p.getTextSize() - 2f);
        }
        c.drawText(title, 64f, 190f, p);

        p.setColor(Ui.SUB);
        p.setTextSize(28f);
        p.setTypeface(Typeface.DEFAULT);
        String range = Ui.dayTime(trip.startTs) + " — " + Ui.clock(trip.endTs);
        c.drawText(range, 64f, 240f, p);

        // 分隔线
        Paint line = new Paint();
        line.setColor(0xFF20314B);
        line.setStrokeWidth(2f);
        c.drawLine(64f, 276f, W - 64f, 282f, line);

        // 四项统计
        float cardY = 310f;
        float cardW = (W - 64f * 2 - 24f) / 2f;
        float cardH = 168f;
        String[][] stats = new String[][]{
                {"里程", Ui.km(st.distance) + " km"},
                {"用时", Ui.duration(st.durationMs)},
                {"最高速度", Ui.kmh(st.maxKmh) + " km/h"},
                {"平均速度", Ui.kmh(st.movingAvgKmh > 0 ? st.movingAvgKmh : st.avgKmh) + " km/h"}
        };
        Paint cardBg = new Paint();
        cardBg.setColor(0xFF152238);
        for (int i = 0; i < 4; i++) {
            float x = 64f + (i % 2) * (cardW + 24f);
            float y = cardY + (i / 2) * (cardH + 24f);
            c.drawRoundRect(new RectF(x, y, x + cardW, y + cardH), 24f, 24f, cardBg);
            p.setColor(Ui.SUB);
            p.setTextSize(26f);
            c.drawText(stats[i][0], x + 32f, y + 58f, p);
            p.setColor(Ui.TEXT);
            p.setTextSize(46f);
            p.setTypeface(Typeface.DEFAULT_BOLD);
            c.drawText(stats[i][1], x + 32f, y + 122f, p);
            p.setTypeface(Typeface.DEFAULT);
        }

        // 轨迹图（带底图）
        float mapTop = cardY + 2 * (cardH + 24f) + 16f;
        float mapH = 600f;
        c.drawRoundRect(new RectF(64f, mapTop, W - 64f, mapTop + mapH), 28f, 28f, cardBg);
        MapTileView map = new MapTileView(ctx);
        int mode = ctx.getSharedPreferences("tt", 0).getInt("mapMode", 0);
        map.setMode(mode == 2 ? TileLoader.MODE_VECTOR : mode);
        map.setPoints(st.points);
        map.measure(android.view.View.MeasureSpec.makeMeasureSpec((int) (W - 64f * 2), android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec((int) mapH, android.view.View.MeasureSpec.EXACTLY));
        map.layout(64, (int) mapTop, (int) (W - 64f), (int) (mapTop + mapH));
        map.fitBounds();
        map.loadTilesBlocking();
        Path clip = new Path();
        clip.addRoundRect(new RectF(64f, mapTop, W - 64f, mapTop + mapH), 28f, 28f, Path.Direction.CW);
        c.save();
        c.clipPath(clip);
        c.translate(map.getLeft(), map.getTop());
        map.draw(c);
        c.restore();

        // 速度曲线
        float chartTop = mapTop + mapH + 28f;
        float chartH = 330f;
        c.drawRoundRect(new RectF(64f, chartTop, W - 64f, chartTop + chartH), 28f, 28f, cardBg);
        p.setColor(Ui.SUB);
        p.setTextSize(26f);
        c.drawText("速度曲线", 96f, chartTop + 44f, p);
        SpeedChartView chart = new SpeedChartView(ctx);
        chart.setPoints(st.points);
        int chartW = (int) (W - 64f * 2 - 64f);
        chart.measure(android.view.View.MeasureSpec.makeMeasureSpec(chartW, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec((int) (chartH - 56f), android.view.View.MeasureSpec.EXACTLY));
        chart.layout((int) (64f + 32f), (int) (chartTop + 52f), (int) (64f + 32f + chartW), (int) (chartTop + 52f + chartH - 56f));
        c.save();
        c.translate(chart.getLeft(), chart.getTop());
        chart.draw(c);
        c.restore();

        // 补充信息
        float infoY = chartTop + chartH + 56f;
        p.setColor(Ui.SUB);
        p.setTextSize(26f);
        String info = String.format(Locale.CHINA, "轨迹点 %d 个 · 停站 %d 次 · 隧道补点 %d 个",
                st.points.size(), st.stopCount(), st.interpCount);
        StringBuilder names = new StringBuilder();
        TrackDb sdb = new TrackDb(ctx);
        for (StopEvent e : st.events) {
            if (e.kind != StopEvent.KIND_STOP) {
                continue;
            }
            String nm = sdb.getStopName(e.lat, e.lon);
            if (nm != null && nm.length() > 0) {
                if (names.length() > 0) {
                    names.append(" · ");
                }
                names.append(nm);
                if (names.length() > 22) {
                    break;
                }
            }
        }
        if (names.length() > 0) {
            info = String.format(Locale.CHINA, "轨迹点 %d 个 · 停站 %d 次 · 经停 %s",
                    st.points.size(), st.stopCount(), names);
        }
        c.drawText(info, 64f, infoY, p);

        // 页脚
        Paint foot = new Paint(Paint.ANTI_ALIAS_FLAG);
        foot.setColor(0xFF2A3B56);
        foot.setStrokeWidth(2f);
        c.drawLine(64f, H - 150f, W - 64f, H - 150f, foot);
        p.setColor(0xFF6B7F99);
        p.setTextSize(24f);
        c.drawText("生成于 " + Ui.dayTime(System.currentTimeMillis()), 64f, H - 104f, p);
        p.setColor(0xFF3F5470);
        c.drawText("列车轨迹 · 火车行程记录", 64f, H - 64f, p);

        return bmp;
    }

    private static String trim(String s) {
        return s.length() > 14 ? s.substring(0, 14) + "…" : s;
    }
}
