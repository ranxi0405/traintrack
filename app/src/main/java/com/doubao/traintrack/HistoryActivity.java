package com.doubao.traintrack;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 历史行程列表 */
public class HistoryActivity extends Activity {
    private LinearLayout list;
    private TextView empty;
    private TextView busy;
    private TrackDb db;
    private Map<Long, Place> placeMap;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        db = new TrackDb(this);
        setContentView(buildUi());
        // 老版本把里程算坏过（0.45 km 那种），列表里显示的是存量数字，所以这里一次性重算并回写
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    fixOldStats();
                    runOnUiThread(()->{ if(!isDestroyed()) reload(); });
                    fillPlaces(6);
                } catch (Throwable ignored) {
                }
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        busy.setVisibility(View.GONE);
                        reload();
                    }
                });
            }
        }, "tt-fix").start();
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
        bar.addView(Ui.tv(this, "历史行程", 20f, Ui.TEXT, true), Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(bar);

        busy = Ui.tv(this, "正在整理历史数据…", 12f, Ui.SUB, false);
        busy.setPadding(dp(4), dp(10), 0, 0);
        root.addView(busy);

        empty = Ui.tv(this, "还没有行程记录", 14f, Ui.SUB, false);
        empty.setPadding(dp(4), dp(40), 0, 0);
        empty.setVisibility(View.GONE);
        root.addView(empty);

        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        root.addView(list);
        return scroll;
    }

    /** 1.9.6 之前写进 trips 表的里程是旧口径算坏的（整条轨迹被清空过），这里按现口径重算回写，只跑一次 */
    private void fixOldStats() {
        SharedPreferences sp = getSharedPreferences("tt", 0);
        if (sp.getBoolean("statsFix."+TrackStats.REVISION, false)) {
            return;
        }
        List<Trip> trips = db.listTrips();
        boolean complete = true;
        for (Trip t : trips) {
            if (t.endTs <= 0 || (RecordService.running && t.id==RecordService.tripId)) {          // 还在录的行程不动它
                continue;
            }
            try {
                List<TrackPoint> ps = db.getPoints(t.id);
                if (ps.isEmpty()) {
                    continue;
                }
                TrackStats st = TrackStats.compute(ps, 5 * 60 * 1000L, db.getPlace(t.id).mode);
                if(st.points.size()<2) continue;
                int saved=st.flight ? 0:db.listStops(t.id).size();
                db.updateTrip(t.id, t.endTs, st.distance, st.maxKmh / 3.6f, st.avgKmh / 3.6f,
                        st.points.size(), st.movingMs, saved>0 ? saved:st.stopCount());
            } catch (RuntimeException ex) {
                complete = false;
                android.util.Log.w("TT", "stats retry " + t.id, ex);
            }
        }
        if (complete) sp.edit().putBoolean("statsFix."+TrackStats.REVISION, true).apply();
    }

    /** 给还没有起终点地名的行程补上，只补最近几段，避免一次打太多网络请求 */
    private void fillPlaces(int maxTrips) {
        Map<Long, Place> m = db.places();
        List<Trip> trips = db.listTrips();
        int done = 0;
        for (Trip t : trips) {
            if (done >= maxTrips) {
                break;
            }
            done++;   // 按"试过几段"计数，没网时不会被一堆失败请求拖住
            Place p = m.get(t.id);
            if (p != null && p.hasName()) {
                continue;
            }
            try {
                if(RecordService.running && t.id==RecordService.tripId) continue;
                List<TrackPoint> ps = db.getPoints(t.id);
                if(ps.isEmpty()) continue;
                TrackPoint a=ps.get(0);
                TrackPoint b = ps.get(ps.size() - 1);
                String sa = GeoName.lookup(a.lat, a.lon);
                String sb = GeoName.lookup(b.lat, b.lon);
                if (sa.length() > 0 || sb.length() > 0) {
                    db.setPlace(t.id,null,sa,sb);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        reload();
    }

    private void reload() {
        final int request=++loadRequest;
        new Thread(()->{
            List<Trip> trips=db.listTrips();
            Map<Long,Place> places=db.places();
            runOnUiThread(()->{
                if(request!=loadRequest || isFinishing() || isDestroyed()) return;
                renderTrips(trips,places);
            });
        },"trip-list").start();
    }

    private int loadRequest;
    private void renderTrips(List<Trip> trips,Map<Long,Place> places){
        list.removeAllViews();
        placeMap=places;
        empty.setVisibility(trips.isEmpty() ? View.VISIBLE : View.GONE);
        for (final Trip t : trips) {
            Place pl = placeMap.get(t.id);
            LinearLayout card = Ui.card(this);
            LinearLayout.LayoutParams lp = Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(12);
            card.setLayoutParams(lp);

            LinearLayout head = new LinearLayout(this);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            head.addView(Ui.tv(this, t.name == null ? "行程" : t.name, 16f, Ui.TEXT, true),
                    Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            // 出行方式：认得的直接显示，没记过的给一个「标方式」的入口，点一下就改
            final boolean known = pl != null && ("car".equals(pl.mode) || "train".equals(pl.mode) || "plane".equals(pl.mode));
            String tag = known ? ("car".equals(pl.mode) ? "汽车" : ("plane".equals(pl.mode) ? "飞机" : "火车")) : "标方式";
            TextView chip = Ui.tv(this, tag, 10f, known ? Ui.ACCENT : Ui.SUB, false);
            chip.setPadding(dp(8), dp(3), dp(8), dp(3));
            chip.setBackground(Ui.roundStroke(0xFF152238, dp(9), known ? 0xFF2A6B7A : 0xFF2A3B56, dp(1)));
            chip.setClickable(true);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    pickMode(t);
                }
            });
            head.addView(chip, Ui.lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            card.addView(head);

            TextView sub = Ui.tv(this, Ui.dayTime(t.startTs) + " — " + Ui.clock(t.endTs), 12f, Ui.SUB, false);
            sub.setPadding(0, dp(4), 0, pl != null && pl.hasName() ? dp(2) : dp(10));
            card.addView(sub);

            if (pl != null && pl.hasName()) {
                String a = pl.start.length() > 0 ? pl.start : "起点未知";
                String b = pl.end.length() > 0 ? pl.end : "终点未知";
                TextView line = Ui.tv(this, a + "  →  " + b, 12f, Ui.TEXT, false);
                line.setPadding(0, 0, 0, dp(10));
                card.addView(line);
            }

            LinearLayout nums = new LinearLayout(this);
            nums.setOrientation(LinearLayout.HORIZONTAL);
            nums.addView(numCell("里程", Ui.km(t.distance) + " km"));
            nums.addView(numCell("用时", Ui.duration(t.durationMs())));
            nums.addView(numCell("最高", Ui.kmh(t.maxSpeed * 3.6f) + " km/h"));
            card.addView(nums);

            card.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Intent i = new Intent(HistoryActivity.this, TripDetailActivity.class);
                    i.putExtra("trip_id", t.id);
                    startActivity(i);
                }
            });
            card.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    showMenu(t);
                    return true;
                }
            });
            list.addView(card);
        }
    }

    private LinearLayout numCell(String label, String value) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        c.setLayoutParams(lp);
        c.addView(Ui.tv(this, label, 11f, Ui.SUB, false));
        TextView v = Ui.tv(this, value, 14f, Ui.TEXT, true);
        v.setPadding(0, dp(2), 0, 0);
        c.addView(v);
        return c;
    }

    /** 点「标方式」/「火车」/「汽车」/「飞机」：就地改，不用重录一段行程 */
    private void changeMode(Trip t,String mode){
        if(RecordService.running && t.id==RecordService.tripId) {
            Toast.makeText(this,"请结束录制后再修改",Toast.LENGTH_SHORT).show();
            return;
        }
        db.setPlace(t.id,mode,null,null);
        new Thread(()->{
            TrackStats st=TrackStats.compute(db.getPoints(t.id),0,mode);
            if(st.points.size()>=2 && mode.equals(db.getPlace(t.id).mode)){
                int saved=st.flight ? 0 : db.listStops(t.id).size();
                db.updateTrip(t.id,t.endTs,st.distance,st.maxKmh/3.6f,st.avgKmh/3.6f,
                    st.points.size(),st.movingMs,saved>0?saved:st.stopCount());
            }
            runOnUiThread(()->{if(!isDestroyed()) reload();});
        },"trip-mode").start();
    }

    private void pickMode(final Trip t) {
        Place pl = placeMap == null ? null : placeMap.get(t.id);
        String cur = pl == null ? "" : pl.mode;
        final String[] labels = {"火车", "汽车", "飞机", "不标注"};
        int check = "train".equals(cur) ? 0 : ("car".equals(cur) ? 1 : ("plane".equals(cur) ? 2 : 3));
        new AlertDialog.Builder(this)
                .setTitle("这段行程是")
                .setSingleChoiceItems(labels, check, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        changeMode(t,which==0 ? "train":which==1 ? "car":which==2 ? "plane":"");
                        d.dismiss();
                        reload();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showMenu(final Trip t) {
        if(RecordService.running && RecordService.tripId==t.id) {
            Toast.makeText(this,"请先结束录制",Toast.LENGTH_SHORT).show();
            return;
        }
        final String[] items = {"设为火车", "设为汽车", "设为飞机", "不标注出行方式", "重命名", "删除行程"};
        new AlertDialog.Builder(this)
                .setTitle(t.name == null ? "行程" : t.name)
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        if (which == 0) {
                            changeMode(t,"train");
                        } else if (which == 1) {
                            changeMode(t,"car");
                        } else if (which == 2) {
                            changeMode(t,"plane");
                        } else if (which == 3) {
                            changeMode(t,"");
                        } else if (which == 4) {
                            askRename(t);
                        } else {
                            confirmDelete(t);
                        }
                    }
                }).show();
    }

    private void askRename(final Trip t) {
        final android.widget.EditText input = new android.widget.EditText(this);
        input.setSingleLine(true);
        input.setText(t.name == null ? "" : t.name);
        if (t.name != null) {
            input.setSelection(t.name.length());
        }
        new AlertDialog.Builder(this)
                .setTitle("重命名行程")
                .setView(input)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        String v = input.getText().toString().trim();
                        if (v.length() > 0) {
                            db.renameTrip(t.id, v);
                            reload();
                        }
                    }
                }).show();
    }

    private void confirmDelete(final Trip t) {
        new AlertDialog.Builder(this)
                .setTitle("删除行程")
                .setMessage("确定删除「" + (t.name == null ? "行程" : t.name) + "」及其轨迹数据吗？")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        db.deleteTrip(t.id);
                        Toast.makeText(HistoryActivity.this, String.format(Locale.CHINA, "已删除"), Toast.LENGTH_SHORT).show();
                        reload();
                    }
                })
                .show();
    }
}
