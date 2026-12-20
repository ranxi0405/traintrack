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

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 生成行程分享长图（宽 1080，高度随内容自适应：有停站/分段就往下接表格） */
class ShareCard {
    static final int W = 1080;
    /** 没有额外表格时的基础高度；表格每加一行就往上长 54 px */
    static final int BASE_H = 1920;

    private static final int MAX_STOP_ROWS = 8;
    private static final int MAX_SEG_ROWS = 8;
    private static final float ROW_H = 54f;

    static Bitmap render(Context ctx, Trip trip, TrackStats st) {
        TrackDb sdb = new TrackDb(ctx);
        List<StopRow> stops = new ArrayList<>();
        try {
            if(!st.flight) stops = sdb.listStops(trip.id);
        } catch (Throwable ignored) {
        }
        List<Segment> segs = new ArrayList<>();
        for (Segment s : st.segments) {
            if (s.endTs - s.startTs < 20000 && st.segments.size() > 1) {
                continue;
            }
            segs.add(s);
        }
        int stopRows = Math.min(MAX_STOP_ROWS, stops.size());
        int segRows = Math.min(MAX_SEG_ROWS, segs.size());
        int stopBlock = stopRows > 0 ? (int) (84f + stopRows * ROW_H) : 0;
        int segBlock = segRows > 0 ? (int) (84f + segRows * ROW_H) : 0;
        // 高度按"画到哪儿"算，别用 BASE_H 硬加：表格一多，页脚线会压到统计那行字上
        float baseCursor = 1338f + 330f + 24f;                 // 与下面 chartTop/chartH 的算式保持一致
        int tablesExtra = (stopBlock > 0 ? stopBlock + 24 : 0) + (segBlock > 0 ? segBlock + 24 : 0);
        int H = Math.max(BASE_H, (int) (baseCursor + tablesExtra + 210f));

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

        float cursor = chartTop + chartH + 24f;

        // 车站到发时刻表
        if (stopRows > 0) {
            c.drawRoundRect(new RectF(64f, cursor, W - 64f, cursor + stopBlock), 28f, 28f, cardBg);
            p.setColor(Ui.SUB);
            p.setTextSize(26f);
            c.drawText("车站到发", 96f, cursor + 44f, p);
            p.setColor(0xFF4E6480);
            p.setTextSize(22f);
            c.drawText("到", 648f, cursor + 44f, p);
            c.drawText("发", 790f, cursor + 44f, p);
            c.drawText("停留", 908f, cursor + 44f, p);
            for (int i = 0; i < stopRows; i++) {
                StopRow s = stops.get(i);
                float y = cursor + 84f + i * ROW_H + 34f;
                String nm = nameOf(sdb, s);
                if (nm.length() > 7) {
                    nm = nm.substring(0, 7) + "…";
                }
                p.setColor(s.ongoing() ? 0xFFFFA23A : Ui.TEXT);
                p.setTextSize(26f);
                p.setTypeface(Typeface.DEFAULT);
                c.drawText(String.format(Locale.CHINA, "%02d", i + 1), 96f, y, p);
                c.drawText(nm, 160f, y, p);
                p.setColor(0xFFB9C9DC);
                c.drawText(Ui.clockSec(s.arrTs), 630f, y, p);
                c.drawText(s.ongoing() ? "—" : Ui.clockSec(s.depTs), 782f, y, p);
                c.drawText(Ui.duration(s.stayMs()), 900f, y, p);
            }
            cursor += stopBlock + 24f;
        }

        // 区间（5 分钟分段）速度表
        if (segRows > 0) {
            c.drawRoundRect(new RectF(64f, cursor, W - 64f, cursor + segBlock), 28f, 28f, cardBg);
            p.setColor(Ui.SUB);
            p.setTextSize(26f);
            c.drawText("区间速度", 96f, cursor + 44f, p);
            p.setColor(0xFF4E6480);
            p.setTextSize(22f);
            c.drawText("里程", 600f, cursor + 44f, p);
            c.drawText("均 / 峰", 800f, cursor + 44f, p);
            for (int i = 0; i < segRows; i++) {
                Segment s = segs.get(i);
                float y = cursor + 84f + i * ROW_H + 34f;
                p.setColor(Ui.TEXT);
                p.setTextSize(26f);
                c.drawText(String.format(Locale.CHINA, "%02d", i + 1), 96f, y, p);
                p.setColor(0xFFB9C9DC);
                c.drawText(Ui.clock(s.startTs) + "-" + Ui.clock(s.endTs), 160f, y, p);
                c.drawText(String.format(Locale.CHINA, "%.1f km", s.distance / 1000.0), 592f, y, p);
                p.setColor(Ui.ACCENT);
                c.drawText(String.format(Locale.CHINA, "%.0f / %.0f", s.avgKmh, s.maxKmh), 800f, y, p);
            }
            if (segs.size() > segRows) {
                p.setColor(0xFF4E6480);
                p.setTextSize(22f);
                c.drawText(String.format(Locale.CHINA, "共 %d 段，这里列前 %d 段", segs.size(), segRows),
                        96f, cursor + segBlock - 12f, p);
            }
            cursor += segBlock + 24f;
        }

        // 补充信息
        p.setColor(Ui.SUB);
        p.setTextSize(26f);
        c.drawText(st.flight ? "轨迹点 " + st.points.size() + " 个" : stopRows > 0
                        ? String.format(Locale.CHINA, "轨迹点 %d 个 · 停站 %d 次 · 区间 %d 段", st.points.size(), stops.size(), segs.size())
                        : String.format(Locale.CHINA, "轨迹点 %d 个 · 停站 %d 次 · 隧道补点 %d 个",
                        st.points.size(), st.stopCount(), st.interpCount),
                64f, cursor + 40f, p);

        // 页脚（跟着内容走：cursor 已经是最后一块卡片的下沿）
        Paint foot = new Paint(Paint.ANTI_ALIAS_FLAG);
        foot.setColor(0xFF2A3B56);
        foot.setStrokeWidth(2f);
        c.drawLine(64f, cursor + 96f, W - 64f, cursor + 96f, foot);
        p.setColor(0xFF6B7F99);
        p.setTextSize(24f);
        c.drawText("生成于 " + Ui.dayTime(System.currentTimeMillis()), 64f, cursor + 142f, p);
        p.setColor(0xFF3F5470);
        c.drawText("列车轨迹 · 火车行程记录", 64f, cursor + 182f, p);

        return bmp;
    }

    /** 站名：记录里写的 → 位置网格里认过的 → 本地车站库 → 未命名 */
    private static String nameOf(TrackDb db, StopRow s) {
        String nm = s.name == null ? "" : s.name.trim();
        if (nm.length() > 0) {
            return nm;
        }
        String grid = db.getStopName(s.lat, s.lon);
        if (grid != null && grid.trim().length() > 0) {
            return grid.trim();
        }
        String lib = db.libStation(s.lat, s.lon);
        if (lib != null && lib.trim().length() > 0) {
            return lib.trim();
        }
        return "未命名";
    }
}
