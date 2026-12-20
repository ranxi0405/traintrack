package com.doubao.traintrack;

import android.app.Activity;
import android.app.ProgressDialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 行程详情：统计、轨迹、曲线、分段、停靠事件、导出与分享 */
public class TripDetailActivity extends Activity {
    private Trip trip;
    private TrackStats stats;
    private TrackDb db;
    private boolean justNow;                 // 刚从"结束"跳进来：标题写"本次行程"

    @Override
    protected void onStart() {
        super.onStart();
        FloatingSpeed.onActivityStart(this);
    }

    @Override
    protected void onStop() {
        super.onStop();
        FloatingSpeed.onActivityStop();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        db = new TrackDb(this);
        justNow = getIntent().getBooleanExtra("just", false);
        long id = getIntent().getLongExtra("trip_id", -1L);
        TextView progress=Ui.tv(this,"正在整理行程…",16f,Ui.TEXT,false);
        progress.setGravity(android.view.Gravity.CENTER);
        progress.setBackgroundColor(Ui.BG);
        setContentView(progress);
        new Thread(()->{
            try { loadTrip(id); }
            catch(RuntimeException e) {
                android.util.Log.e("TT","trip load failed",e);
                runOnUiThread(()->{if(!isDestroyed()) progress.setText("读取行程失败，请返回重试");});
            }
        },"trip-detail").start();
    }

    private void loadTrip(long id) {
        trip = id > 0 ? db.getTrip(id) : null;
        if (trip == null) {
            runOnUiThread(()->{Toast.makeText(this,"行程不存在",Toast.LENGTH_SHORT).show(); finish();});
            return;
        }
        List<TrackPoint> pts = db.getPoints(trip.id);
        // 飞机行程的速度口径和车不一样（巡航 850、单帧 250 米），必须按出行方式算，否则最高速会被压成 350
        stats = TrackStats.compute(pts, 5 * 60 * 1000L, db.getPlace(trip.id).mode);
        // 停站以录制时落库的记录为准（带准确的停车/发车时刻）
        storedStops = stats.flight ? new java.util.ArrayList<StopRow>() : db.listStops(trip.id);
        boolean active=RecordService.running && RecordService.tripId==trip.id;
        if (!active && !stats.flight && storedStops.isEmpty()) {
            // 老行程录制时还没这张表：把轨迹里认出来的停站补落库，之后就都有记录了
            for (StopEvent e : stats.events) {
                if (e.kind != StopEvent.KIND_STOP) {
                    continue;
                }
                try {
                    long sid = db.addStop(trip.id, e.ts, e.lat, e.lon, "");
                    if (sid > 0) {
                        db.closeStop(sid, e.ts + e.durationMs);
                    }
                } catch (Throwable ignored) {
                }
            }
            storedStops = db.listStops(trip.id);
        }
        // 打开详情时按最新清洗规则回写统计，保证列表与详情一致
        if (!active && trip.endTs > 0 && stats.points.size() >= 2) {
            db.updateTrip(trip.id, trip.endTs, stats.distance,
                    stats.maxKmh / 3.6f, stats.avgKmh / 3.6f, stats.points.size(),
                    stats.movingMs, storedStops.isEmpty() ? stats.stopCount() : storedStops.size());
            trip = db.getTrip(trip.id);
        }
        runOnUiThread(()->{
            if(isDestroyed() || isFinishing() || trip==null) return;
            setContentView(buildUi());
            fillStopNames();
        });
    }

    private int dp(float v) {
        return Ui.dp(this, v);
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(18), dp(18), dp(28));
        scroll.addView(root);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = Ui.tv(this, "‹ 返回", 15f, Ui.ACCENT, false);
        back.setPadding(0, dp(8), dp(14), dp(8));
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        bar.addView(back);
        bar.addView(Ui.tv(this, justNow ? "本次行程" : "行程详情", 20f, Ui.TEXT, true),
                Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(bar);

        root.addView(Ui.tv(this, trip.name == null ? "行程" : trip.name, 17f, Ui.TEXT, true));
        TextView range = Ui.tv(this, Ui.dayTime(trip.startTs) + " — " + Ui.clock(trip.endTs), 12f, Ui.SUB, false);
        range.setPadding(0, dp(4), 0, dp(10));
        root.addView(range);

        // 出行方式：当时没记的（老行程）也能在这儿手动定，不用重录
        final TextView modeLine = Ui.tv(this, modeText(), 12f, Ui.ACCENT, false);
        modeLine.setPadding(0, 0, 0, dp(10));
        modeLine.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickMode(modeLine);
            }
        });
        root.addView(modeLine);

        // 起终点：从什么位置跑到什么位置（没查到就不占地方）
        try {
            Place pl = db.getPlace(trip.id);
            String a = pl.start == null ? "" : pl.start.trim();
            String b = pl.end == null ? "" : pl.end.trim();
            if (a.length() == 0 || b.length() == 0) {
                // 库里没地名（离线录的）：用离线车站库把首末点认成"XX站"，火车才认
                if ("train".equals(pl.mode) && !stats.points.isEmpty()) {
                    TrackPoint f = stats.points.get(0);
                    TrackPoint l = stats.points.get(stats.points.size() - 1);
                    if (a.length() == 0) {
                        a = StationLib.nearest(this, f.lat, f.lon, 1000.0);
                    }
                    if (b.length() == 0) {
                        b = StationLib.nearest(this, l.lat, l.lon, 1000.0);
                    }
                }
            }
            if (a.length() > 0 || b.length() > 0) {
                TextView line = Ui.tv(this,
                        (a.length() > 0 ? a : "起点未知") + "  →  " + (b.length() > 0 ? b : "终点未知"),
                        15f, Ui.ACCENT, true);
                line.setPadding(0, 0, 0, dp(4));
                root.addView(line);
            }
            if (a.length() > 0 && b.length() > 0 && a.equals(b)) {
                root.addView(Ui.tv(this, "起点与终点是同一站，可能这趟只绕了一小段", 11f, Ui.SUB, false));
            }
        } catch (Throwable ignored) {
        }

        // 途经站点：火车才有意义，后台算，算完才显示，没占到地方
        passedCard = Ui.card(this);
        passedCard.setVisibility(View.GONE);
        passedCard.addView(Ui.tv(this, "途经站点  （高速通过、没停车的）", 12f, Ui.SUB, false));
        passedList = new LinearLayout(this);
        passedList.setOrientation(LinearLayout.VERTICAL);
        passedList.setPadding(0, dp(6), 0, 0);
        passedCard.addView(passedList);
        LinearLayout.LayoutParams pclp = Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        pclp.topMargin = dp(12);
        root.addView(passedCard, pclp);
        fillPassedStations();

        // 统计
        LinearLayout card = Ui.card(this);
        LinearLayout r1 = new LinearLayout(this);
        r1.setOrientation(LinearLayout.HORIZONTAL);
        r1.addView(statCell("里程", Ui.km(stats.distance) + " km", true));
        r1.addView(statCell("用时", Ui.duration(stats.durationMs), true));
        card.addView(r1);
        LinearLayout r2 = new LinearLayout(this);
        r2.setOrientation(LinearLayout.HORIZONTAL);
        r2.setPadding(0, dp(14), 0, 0);
        r2.addView(statCell("最高速度", Ui.kmh(stats.maxKmh) + " km/h", true));
        r2.addView(statCell("平均速度", Ui.kmh(stats.movingAvgKmh > 0 ? stats.movingAvgKmh : stats.avgKmh) + " km/h", true));
        card.addView(r2);
        LinearLayout r3 = new LinearLayout(this);
        r3.setOrientation(LinearLayout.HORIZONTAL);
        r3.setPadding(0, dp(14), 0, 0);
        r3.addView(statCell("行驶时间", Ui.duration(stats.movingMs), true));
        if (!stats.flight) r3.addView(statCell("停站次数", String.valueOf(storedStops.isEmpty() ? stats.stopCount() : storedStops.size()), true));
        card.addView(r3);
        TextView breakdown=Ui.tv(this,"定位里程 "+Ui.km(stats.distance-stats.estimatedDistance)
            +" km  ·  断星推算 "+Ui.km(stats.estimatedDistance)+" km",13f,Ui.SUB,false);
        breakdown.setPadding(0,dp(12),0,0);
        card.addView(breakdown);
        TextView extra = Ui.tv(this, String.format(Locale.CHINA, "轨迹点 %d · 隧道补点 %d · 丢星段 %d",
                stats.points.size(), stats.interpCount, stats.gapCount), 11f, Ui.SUB, false);
        extra.setPadding(0, dp(12), 0, 0);
        card.addView(extra);

        LinearLayout.LayoutParams clp = Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(14);
        root.addView(card, clp);

        // 轨迹（带在线底图）
        LinearLayout mapCard = Ui.card(this);
        mapCard.setPadding(dp(10), dp(12), dp(10), dp(10));
        mapCard.addView(Ui.tv(this, "全程轨迹  （可拖动、双指缩放）", 12f, Ui.SUB, false));
        final MapTileView map = new MapTileView(this);
        map.setMode(getSharedPreferences("tt", MODE_PRIVATE).getInt("mapMode", 0));
        map.setNested(true);
        map.setPoints(stats.points);
        mapView = map;
        refreshMarks();
        mapCard.addView(map, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(320)));
        map.post(new Runnable() {
            @Override
            public void run() {
                map.fitBounds();
            }
        });
        LinearLayout.LayoutParams mclp = Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mclp.topMargin = dp(14);
        root.addView(mapCard, mclp);

        // 曲线
        LinearLayout chartCard = Ui.card(this);
        chartCard.addView(Ui.tv(this, "速度曲线", 12f, Ui.SUB, false));
        SpeedChartView chart = new SpeedChartView(this);
        chart.setPoints(stats.points);
        chart.setPeak(stats.maxKmh);
        chartCard.addView(chart, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(190)));
        LinearLayout.LayoutParams chlp = Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chlp.topMargin = dp(14);
        root.addView(chartCard, chlp);

        // 分段（区间速度表）
        LinearLayout segCard = Ui.card(this);
        segCard.addView(Ui.tv(this, "区间速度（5 分钟分段）", 12f, Ui.SUB, false));
        LinearLayout segList = new LinearLayout(this);
        segList.setOrientation(LinearLayout.VERTICAL);
        segList.setPadding(0, dp(8), 0, 0);
        segCard.addView(segList);
        int idx = 0;
        double segDist = 0;
        float segPeak = 0;
        long segMs = 0;
        for (Segment s : stats.segments) {
            if (s.endTs - s.startTs < 20000 && stats.segments.size() > 1) {
                continue;
            }
            idx++;
            segDist += s.distance;
            segPeak = Math.max(segPeak, s.maxKmh);
            segMs += Math.max(0, s.endTs - s.startTs);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, dp(5), 0, dp(5));
            TextView t = Ui.tv(this, String.format(Locale.CHINA, "%02d  %s-%s", idx,
                    Ui.clock(s.startTs), Ui.clock(s.endTs)), 12f, Ui.SUB, false);
            t.setTypeface(android.graphics.Typeface.MONOSPACE);
            row.addView(t, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f));
            TextView d = Ui.tv(this, String.format(Locale.CHINA, "%.1f km", s.distance / 1000.0), 12f, Ui.TEXT, false);
            d.setGravity(Gravity.CENTER);
            row.addView(d, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView v = Ui.tv(this, String.format(Locale.CHINA, "均 %.0f / 峰 %.0f", s.avgKmh, s.maxKmh), 12f, Ui.ACCENT, false);
            v.setGravity(Gravity.END);
            row.addView(v, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f));
            segList.addView(row);
        }
        if (idx > 0) {
            TextView sum = Ui.tv(this, String.format(Locale.CHINA, "合计  %d 段 · %.1f km · 均 %.0f / 峰 %.0f",
                    idx, segDist / 1000.0, segMs > 0 ? segDist / (segMs / 1000.0) * 3.6 : 0, segPeak),
                    12f, Ui.SUB, false);
            sum.setPadding(0, dp(8), 0, dp(2));
            segList.addView(sum);
        }
        LinearLayout.LayoutParams sglp = Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sglp.topMargin = dp(14);
        root.addView(segCard, sglp);

        // 停站（按位置自动起名，点一下可改）
        if (!storedStops.isEmpty()) {
            LinearLayout evCard = Ui.card(this);
            evCard.addView(Ui.tv(this, "停站  （蓝＝车站 / 橙＝中途停车，点一下可改）", 12f, Ui.SUB, false));
            LinearLayout evList = new LinearLayout(this);
            evList.setOrientation(LinearLayout.VERTICAL);
            evList.setPadding(0, dp(6), 0, 0);
            evCard.addView(evList);
            stopList = evList;
            renderStops();
            LinearLayout.LayoutParams evlp = Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            evlp.topMargin = dp(14);
            root.addView(evCard, evlp);
        }

        // 操作按钮
        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btn(btns, "GPX", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doGpx();
            }
        });
        btn(btns, "CSV", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doCsv();
            }
        });
        btn(btns, "分享长图", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doShare();
            }
        });
        LinearLayout.LayoutParams blp = Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        blp.topMargin = dp(18);
        root.addView(btns, blp);

        return scroll;
    }

    private String modeText() {
        Place pl = db.getPlace(trip.id);
        if ("train".equals(pl.mode)) {
            return "出行方式：火车  ·  点此修改";
        }
        if ("car".equals(pl.mode)) {
            return "出行方式：汽车  ·  点此修改";
        }
        if ("plane".equals(pl.mode)) {
            return "出行方式：飞机  ·  点此修改";
        }
        return "出行方式：未标注  ·  点此选择";
    }

    private void pickMode(final TextView line) {
        final String[] labels = {"火车", "汽车", "飞机", "不标注"};
        new android.app.AlertDialog.Builder(this)
                .setTitle("出行方式")
                .setItems(labels, new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        db.setPlace(trip.id,
                                which == 0 ? "train" : (which == 1 ? "car" : (which == 2 ? "plane" : "")), null, null);
                        // 速度口径跟着出行方式走（飞机的最高速不压到 350），整页按新方式重算重画
                        recreate();
                    }
                }).show();
    }

    private LinearLayout statCell(String label, String value, boolean weight) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setLayoutParams(Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        c.addView(Ui.tv(this, label, 11f, Ui.SUB, false));
        TextView v = Ui.tv(this, value, 18f, Ui.TEXT, true);
        v.setPadding(0, dp(3), 0, 0);
        c.addView(v);
        return c;
    }

    private LinearLayout stopList;
    private MapTileView mapView;
    private List<StopRow> storedStops = new java.util.ArrayList<>();
    private LinearLayout passedCard;
    private LinearLayout passedList;

    /**
     * 途经站点：沿着轨迹每 2 秒看一眼，速度 >20 km/h 且在车站 900 米内，就算"经过这一站"。
     * 停下来的站不算（那种已经在停站清单里，有到发时刻）。纯离线车站库，不联网。
     */
    private void fillPassedStations() {
        if (passedCard == null) {
            return;
        }
        final Place pl = db.getPlace(trip.id);
        if (!"train".equals(pl.mode)) {
            return;                       // 汽车行程没有"途经车站"这回事
        }
        final List<TrackPoint> pts = stats.points;
        if (pts == null || pts.size() < 5) {
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                final ArrayList<String> names = new ArrayList<>();
                final ArrayList<Long> times = new ArrayList<>();
                long lastCheck = 0L;
                try {
                    for (int i = 0; i < pts.size(); i++) {
                        TrackPoint p = pts.get(i);
                        if (lastCheck > 0 && p.ts - lastCheck < 2000L) {
                            continue;
                        }
                        lastCheck = p.ts;
                        if (p.kmh() < 20f) {
                            continue;         // 停着的站留给停站清单
                        }
                        String nm = StationLib.nearest(TripDetailActivity.this, p.lat, p.lon, 900.0);
                        if (nm == null || nm.length() == 0) {
                            continue;
                        }
                        if (names.contains(nm)) {
                            continue;
                        }
                        names.add(nm);
                        times.add(p.ts);
                        if (names.size() >= 28) {
                            break;
                        }
                    }
                } catch (Throwable ignored) {
                }
                android.util.Log.i("TT", "passed stations n=" + names.size());
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (names.isEmpty() || isFinishing()) {
                            return;
                        }
                        StringBuilder sb = new StringBuilder();
                        for (int i = 0; i < names.size(); i++) {
                            if (i > 0) {
                                sb.append(" · ");
                            }
                            sb.append(names.get(i)).append(' ').append(Ui.clock(times.get(i)));
                        }
                        TextView all = Ui.tv(TripDetailActivity.this,
                                String.format(Locale.CHINA, "全程途经 %d 站（按通过时刻）", names.size()), 12f, Ui.TEXT, true);
                        passedList.addView(all);
                        TextView line = Ui.tv(TripDetailActivity.this, sb.toString(), 12f, Ui.ACCENT, false);
                        line.setPadding(0, dp(4), 0, 0);
                        line.setLineSpacing(dp(4), 1f);
                        passedList.addView(line);
                        passedCard.setVisibility(View.VISIBLE);
                    }
                });
            }
        }, "tt-passed").start();
    }

    /** 把停站标点推给地图（车站蓝、中途停车橙） */
    private void refreshMarks() {
        if (mapView == null) {
            return;
        }
        mapView.setStops(db.marks(trip.id, db.getPlace(trip.id).mode));
    }

    /** 停站列表：有名就显示名字（自动起的名也能改），没名才标「车站 / 中途停车」 */
    private void renderStops() {
        if (stopList == null) {
            return;
        }
        stopList.removeAllViews();
        List<StopMark> marks = db.marks(trip.id, db.getPlace(trip.id).mode);
        String[] circle = {"①", "②", "③", "④", "⑤", "⑥", "⑦", "⑧", "⑨", "⑩"};
        for (int i = 0; i < storedStops.size(); i++) {
            final StopRow s = storedStops.get(i);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(0, dp(6), 0, dp(6));

            String idx = i < circle.length ? circle[i] : String.valueOf(i + 1);
            long stay = s.stayMs();
            String headText = s.ongoing()
                    ? String.format(Locale.CHINA, "%s %s 停 · 停 %s", idx, Ui.clockSec(s.arrTs), Ui.duration(stay))
                    : String.format(Locale.CHINA, "%s %s 停 → %s 发 · 停 %s", idx,
                    Ui.clockSec(s.arrTs), Ui.clockSec(s.depTs), Ui.duration(stay));
            TextView head = Ui.tv(this, headText, 13f, Ui.TEXT, true);
            head.setTypeface(android.graphics.Typeface.MONOSPACE);
            row.addView(head);

            String name = s.name == null ? "" : s.name.trim();
            if (name.length() == 0) {
                String grid = db.getStopName(s.lat, s.lon);
                name = grid == null ? "" : grid.trim();
            }
            if (name.length() == 0) {
                String lib = db.libStation(s.lat, s.lon);
                name = lib == null ? "" : lib.trim();
            }
            StopMark mk = i < marks.size() ? marks.get(i) : null;
            boolean station = mk != null && mk.kind == StopMark.KIND_STATION;
            String tag = station ? "车站" : "中途停车";
            String sub;
            if (name.length() > 0) {
                sub = tag + " · " + name + "  ·  点此改名";
            } else if (station) {
                sub = tag + " · 未命名，点此命名";
            } else {
                sub = tag + " · 附近没有站，点此命名";
            }
            TextView nm = Ui.tv(this, sub, 12f, station ? 0xFF4FB8FF : 0xFFFFA23A, false);
            nm.setPadding(0, dp(3), 0, 0);
            row.addView(nm);

            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    askStopName(s);
                }
            });
            stopList.addView(row);
        }
    }

    /** 打开详情就顺手把没名字的停站按位置补上，免得用户一条条自己敲 */
    private void fillStopNames() {
        if (storedStops.isEmpty()) {
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean changed = false;
                for (StopRow s : storedStops) {
                    if (s.name != null && s.name.trim().length() > 0) {
                        continue;
                    }
                    try {
                        // 先看本地车站库（离线、瞬时），库里没有才去查地名
                        String nm = db.libStation(s.lat, s.lon);
                        if (nm == null) {
                            nm = "";
                        }
                        if (nm.length() == 0) {
                            nm = GeoName.lookup(s.lat, s.lon);
                        }
                        if (nm.length() > 0 && db.autoNameStop(s.id, s.lat, s.lon, nm)) {
                            changed = true;
                        }
                    } catch (Throwable ignored) {
                    }
                }
                if (!changed) {
                    return;
                }
                final List<StopRow> fresh = db.listStops(trip.id);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        storedStops = fresh;
                        renderStops();
                    }
                });
            }
        }, "tt-stopfill").start();
    }

    private void askStopName(final StopRow s) {
        final android.widget.EditText input = new android.widget.EditText(this);
        input.setHint("例如：信阳站 / 潢川站");
        input.setSingleLine(true);
        String old = s.name == null ? "" : s.name.trim();
        if (old.length() == 0) {
            String grid = db.getStopName(s.lat, s.lon);
            old = grid == null ? "" : grid.trim();
        }
        if (old.length() > 0) {
            input.setText(old);
            input.setSelection(old.length());
        }
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
        new android.app.AlertDialog.Builder(this)
                .setTitle(String.format(Locale.CHINA, "%s 停车处命名", Ui.clockSec(s.arrTs)))
                .setView(input)
                .setNegativeButton("取消", null)
                .setNeutralButton("清除", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        db.nameStop(s, "");
                        s.name = "";
                        renderStops();
                        refreshMarks();
                    }
                })
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        String v = input.getText().toString().trim();
                        // 原样存：叫"信阳东站"就记住这是个车站，叫"工业大道"就是路名，不硬补"站"字
                        db.nameStop(s, v);
                        s.name = v;
                        renderStops();
                        refreshMarks();
                    }
                }).show();
    }

    private void btn(LinearLayout parent, String text, View.OnClickListener l) {        TextView t = Ui.tv(this, text, 14f, Ui.ACCENT, true);
        t.setGravity(Gravity.CENTER);
        t.setBackground(Ui.roundStroke(0xFF152238, dp(14), 0xFF2A3B56, dp(1)));
        LinearLayout.LayoutParams lp = Ui.lp(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        lp.rightMargin = dp(8);
        t.setLayoutParams(lp);
        t.setOnClickListener(l);
        parent.addView(t);
    }

    private void doGpx() { exportTrack(false); }
    private void doCsv() { exportTrack(true); }
    private boolean exporting;
    private void exportTrack(boolean csv) {
        if(exporting) return;
        exporting=true;
        Toast.makeText(this,"正在导出…",Toast.LENGTH_SHORT).show();
        new Thread(()->{
            String message;
            try {
                ExportUtil.Result result;
                if(csv){
                    List<TrackPoint> raw=db.getPoints(trip.id);
                    result=ExportUtil.exportCsv(this,trip,raw,storedStops,true);
                } else result=ExportUtil.exportGpx(this,trip,stats.points);
                message=result.ok ? "已导出："+result.display : "导出失败："+result.error;
            } catch(RuntimeException ex) {
                message="导出失败，请检查存储空间";
            }
            final String text=message;
            runOnUiThread(()->{
                exporting=false;
                if(!isDestroyed()) Toast.makeText(this,text,Toast.LENGTH_LONG).show();
            });
        },"trip-export").start();
    }

    private void doShare() {
        final ProgressDialog pd = new ProgressDialog(this);
        pd.setMessage("正在生成长图…");
        pd.show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final Bitmap bmp = ShareCard.render(TripDetailActivity.this, trip, stats);
                final ExportUtil.Result r = ExportUtil.saveShareImage(TripDetailActivity.this, bmp, trip);
                new Handler(Looper.getMainLooper()).post(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            pd.dismiss();
                        } catch (Exception ignored) {
                        }
                        if (r.ok && r.uri != null) {
                            ExportUtil.shareImage(TripDetailActivity.this, r.uri,
                                    trip.name + " · 里程 " + Ui.km(stats.distance) + " km · 最高 "
                                            + Ui.kmh(stats.maxKmh) + " km/h");
                        } else {
                            Toast.makeText(TripDetailActivity.this, "生成失败：" + r.error, Toast.LENGTH_LONG).show();
                        }
                    }
                });
            }
        }).start();
    }
}
