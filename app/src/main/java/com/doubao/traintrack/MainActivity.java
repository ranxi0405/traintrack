package com.doubao.traintrack;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 主界面：仪表盘 / 数字 / 地图 / 离线 / 设置 五个页签 */
public class MainActivity extends Activity {
    private static final int TAB_DASH = 0;
    private static final int TAB_NUM = 1;
    private static final int TAB_MAP = 2;
    private static final int TAB_OFF = 3;
    private static final int TAB_SET = 4;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private SharedPreferences sp;
    private TrackDb db;

    private FrameLayout pageHost;
    private final View[] pages = new View[5];
    private final TextView[] tabs = new TextView[5];
    private final List<TextView> recButtons = new ArrayList<>();
    private int tab = TAB_DASH;

    private TextView gpsText, histText;
    private DashboardView gauge;
    private TextView dashTime, dashDist, dashMax, dashAvg, dashStop, dashStopNow;

    private TextView numSpeed, numTotal, numTime, numDist, numMax, numAvg, numStop, numStopNow;

    private MapTileView map;
    private TextView mapNow, mapInfo;
    private boolean mapLoadedTrip = false;

    // 不记录时也定位，地图上随时能看到自己在哪
    private double selfLat, selfLon;
    private float selfAcc;
    private boolean selfHas;
    private long selfTs;
    private LocationManager selfLm;
    private LocationListener selfListener;
    private boolean selfLocating;

    private float gaugeMax = 350f;
    /** 用户在设置里选的量程；实际画表的量程会随车速临时放大，停车后再落回来 */
    private float gaugeBaseMax = 350f;
    private int mapMode = 0;
    /** 镜头三个旋钮：跟框半宽（屏宽占比）、每帧最大滑动米数、跟随缩放级别 */
    private double camFrame = 0.20;
    private double camStep = 40.0;
    private int camZoom = 15;
    private long lastPosSave = 0;

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            update();
            handler.postDelayed(this, 500);
        }
    };

    /** 测试用：从 adb 注入定位点（action com.doubao.traintrack.FIX，extra lat/lon/kmh） */
    private final android.content.BroadcastReceiver fixReceiver = new android.content.BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            android.util.Log.i("TT", "fix rx inst=" + (RecordService.INSTANCE != null));
            if (RecordService.INSTANCE == null) {
                return;
            }
            double la = i.getFloatExtra("lat", 0f);
            double lo = i.getFloatExtra("lon", 0f);
            float kmh = i.getFloatExtra("kmh", 0f);
            if (la != 0d) {
                RecordService.INSTANCE.debugFix(la, lo, kmh);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        final long boot=android.os.SystemClock.elapsedRealtime();
        installCrashGuard();
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= 21) {
            getWindow().setStatusBarColor(Ui.BG);
            getWindow().setNavigationBarColor(0xFF0F141A);
        }
        sp = getSharedPreferences("tt", Context.MODE_PRIVATE);
        db = new TrackDb(this);
        gaugeMax = sp.getFloat("gaugeMax", 350f);
        gaugeBaseMax = gaugeMax;
        mapMode = sp.getInt("mapMode", 0);
        camFrame = sp.getFloat("camFrame", 0.20f);
        camStep = sp.getFloat("camStep", 40f);
        camZoom = sp.getInt("camZoom", 15);

        setContentView(buildRoot());
        pageHost.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener(){
            public boolean onPreDraw(){
                pageHost.getViewTreeObserver().removeOnPreDrawListener(this);
                long ms=android.os.SystemClock.elapsedRealtime()-boot;
                android.util.Log.i("TT","first layout ms="+ms);
                pageHost.post(()->{
                    sp.edit().putLong("layoutMs",ms).apply();
                    StationLib.warmUp(getApplicationContext());
                });
                return true;
            }
        });
        requestBasicPermissions();

        // Only debug builds accept simulated locations.
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)==0) return;
        android.content.IntentFilter ff = new android.content.IntentFilter("com.doubao.traintrack.FIX");
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(fixReceiver, ff, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(fixReceiver, ff);
        }
    }

    private int dp(float v) {
        return Ui.dp(this, v);
    }

    /** 崩溃兜底：把堆栈写到 App 外部私有目录，方便排查；不影响正常使用 */
    private void installCrashGuard() {
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        final Context ctx = getApplicationContext();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread t, Throwable e) {
                try {
                    java.io.StringWriter sw = new java.io.StringWriter();
                    e.printStackTrace(new java.io.PrintWriter(sw));
                    java.io.File f = new java.io.File(ctx.getExternalFilesDir(null),
                            "crash-" + System.currentTimeMillis() + ".txt");
                    java.io.FileOutputStream fo = new java.io.FileOutputStream(f);
                    String head = "SDK " + Build.VERSION.SDK_INT + " / " + Build.MANUFACTURER
                            + " " + Build.MODEL + " / app 1.2.1\n\n";
                    fo.write(head.getBytes("UTF-8"));
                    fo.write(sw.toString().getBytes("UTF-8"));
                    fo.close();
                    android.util.Log.e("TT", "crash saved: " + f.getAbsolutePath(), e);
                } catch (Throwable ignore) {
                }
                if (prev != null) {
                    prev.uncaughtException(t, e);
                }
            }
        });
    }

    // ---------------- 骨架 ----------------

    private View buildRoot() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);

        // 顶部状态条
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(18), dp(14), dp(18), dp(6));

        gpsText = Ui.tv(this, "GPS: 未激活", 13f, Ui.SUB, false);
        gpsText.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openAppSettings();
            }
        });
        header.addView(gpsText, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        histText = Ui.tv(this, "历史行程 ›", 13f, Ui.ACCENT, false);
        histText.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, HistoryActivity.class));
            }
        });
        header.addView(histText);
        root.addView(header);

        pageHost = new FrameLayout(this);
        root.addView(pageHost, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        root.addView(buildTabBar(), Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(58)));
        showTab(TAB_DASH);
        return root;
    }

    private LinearLayout buildTabBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(0xFF0F141A);
        String[] names = {"仪表盘", "数字", "地图", "离线", "设置"};
        for (int i = 0; i < names.length; i++) {
            final int idx = i;
            TextView t = Ui.tv(this, names[i], 13.5f, Ui.SUB, false);
            t.setGravity(Gravity.CENTER);
            t.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showTab(idx);
                }
            });
            tabs[i] = t;
            bar.addView(t, Ui.lp(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        }
        return bar;
    }

    private void ensurePage(int idx) {
        if(pages[idx]!=null) return;
        if(idx==TAB_OFF) ensurePage(TAB_MAP);
        View v=idx==TAB_DASH ? buildDashPage() : idx==TAB_NUM ? buildNumPage()
            : idx==TAB_MAP ? buildMapPage() : idx==TAB_OFF ? buildOfflinePage() : buildSetPage();
        pages[idx]=v;
        v.setVisibility(View.GONE);
        pageHost.addView(v,new FrameLayout.LayoutParams(-1,-1));
    }

    private int mapRequest;
    private void showTab(int idx) {
        mapRequest++;
        ensurePage(idx);
        if(idx==TAB_SET) refreshSummary();
        tab = idx;
        for (int i = 0; i < pages.length; i++) {
            if (pages[i]!=null) pages[i].setVisibility(i == idx ? View.VISIBLE : View.GONE);
            if (i == idx) {
                tabs[i].setTextColor(Ui.ACCENT);
                tabs[i].setTypeface(Typeface.DEFAULT_BOLD);
                tabs[i].setBackground(Ui.round(0xFF16211F, dp(14)));
            } else {
                tabs[i].setTextColor(Ui.SUB);
                tabs[i].setTypeface(Typeface.DEFAULT);
                tabs[i].setBackground(null);
            }
        }
        if (idx == TAB_MAP) {
            if(RecordService.running) map.setFollow(true);
            mapLoadedTrip = false;
        }
        if (idx == TAB_OFF) {
            refreshOfflineStats();
            refreshOfflineProgress();
        }
        update();
    }

    // ---------------- 页面：仪表盘 ----------------

    private View buildDashPage() {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setPadding(dp(18), dp(6), dp(18), dp(14));

        gauge = new DashboardView(this);
        gauge.setMax(gaugeMax);
        LinearLayout.LayoutParams glp = Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(330));
        glp.topMargin = dp(4);
        p.addView(gauge, glp);

        View gap = new View(this);
        p.addView(gap, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        dashTime = addStat(row, "时间", true, 21f);
        dashDist = addStat(row, "距离 (km)", false, 21f);
        p.addView(row, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        dashMax = addStat(row2, "最高速度 (km/h)", true, 21f);
        dashAvg = addStat(row2, "平均 (km/h)", false, 21f);
        LinearLayout.LayoutParams r2lp = Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r2lp.topMargin = dp(6);
        p.addView(row2, r2lp);

        // 停站：跑了多久、停了几次、现在停着还是走着
        LinearLayout row3 = new LinearLayout(this);
        row3.setOrientation(LinearLayout.HORIZONTAL);
        dashStop = addStat(row3, "停站", true, 21f);
        dashStopNow = addStat(row3, "状态", false, 21f);
        LinearLayout.LayoutParams r3lp = Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r3lp.topMargin = dp(6);
        p.addView(row3, r3lp);
        dashStop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showStops();
            }
        });
        dashStopNow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showStops();
            }
        });

        TextView btn = pillButton("开始");
        recButtons.add(btn);
        LinearLayout.LayoutParams blp = Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(56));
        blp.topMargin = dp(16);
        p.addView(btn, blp);
        return p;
    }

    // ---------------- 页面：数字 ----------------

    private View buildNumPage() {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setPadding(dp(18), dp(10), dp(18), dp(14));

        numSpeed = Ui.tv(this, "0", 108f, Ui.ACCENT, true);
        numSpeed.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        numSpeed.setGravity(Gravity.CENTER);
        numSpeed.setIncludeFontPadding(false);
        p.addView(numSpeed, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView unit = Ui.tv(this, "公里/小时", 14f, Ui.ACCENT_DIM, false);
        unit.setGravity(Gravity.CENTER);
        p.addView(unit, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        numTotal = Ui.tv(this, "总里程 - 0.0 公里", 13f, Ui.SUB, false);
        numTotal.setGravity(Gravity.CENTER);
        numTotal.setPadding(0, dp(8), 0, 0);
        p.addView(numTotal, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        numTime = addStat(row1, "时间", true, 20f);
        numDist = addStat(row1, "距离 (km)", false, 20f);
        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        numMax = addStat(row2, "最高速度 (km/h)", true, 20f);
        numAvg = addStat(row2, "平均 (km/h)", false, 20f);

        LinearLayout.LayoutParams rlp = Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(18);
        p.addView(row1, rlp);
        LinearLayout.LayoutParams rlp2 = Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp2.topMargin = dp(10);
        p.addView(row2, rlp2);

        LinearLayout row3 = new LinearLayout(this);
        row3.setOrientation(LinearLayout.HORIZONTAL);
        numStop = addStat(row3, "停站", true, 20f);
        numStopNow = addStat(row3, "状态", false, 20f);
        LinearLayout.LayoutParams rlp3 = Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp3.topMargin = dp(10);
        p.addView(row3, rlp3);
        numStop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showStops();
            }
        });
        numStopNow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showStops();
            }
        });

        View spacer = new View(this);
        p.addView(spacer, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView btn = pillButton("开始");
        recButtons.add(btn);
        p.addView(btn, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));
        return p;
    }

    // ---------------- 自身定位（不记录时也能看到自己在哪） ----------------

    private void startSelfLocation() {
        if (selfLocating) {
            return;
        }
        try {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                    != PackageManager.PERMISSION_GRANTED) {
                return;
            }
            if (selfLm == null) {
                selfLm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
            }
            if (selfLm == null) {
                return;
            }
            if (selfListener == null) {
                selfListener = new LocationListener() {
                    @Override
                    public void onLocationChanged(Location l) {
                        applySelfFix(l);
                    }

                    @Override
                    public void onStatusChanged(String provider, int status, Bundle extras) {
                    }

                    @Override
                    public void onProviderEnabled(String provider) {
                    }

                    @Override
                    public void onProviderDisabled(String provider) {
                    }
                };
            }
            try {
                selfLm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 2000L, 0f,
                        selfListener, Looper.getMainLooper());
            } catch (Throwable ignored) {
            }
            try {
                selfLm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5000L, 0f,
                        selfListener, Looper.getMainLooper());
            } catch (Throwable ignored) {
            }
            try {
                Location last = selfLm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
                if (last == null) {
                    last = selfLm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
                }
                if (last != null) {
                    applySelfFix(last);
                }
            } catch (Throwable ignored) {
            }
            selfLocating = true;
        } catch (Throwable ignored) {
        }
    }

    private void applySelfFix(Location l) {
        if (l == null) {
            return;
        }
        if (l.getLatitude() == 0 && l.getLongitude() == 0) {
            return;
        }
        double nl = l.getLatitude();
        double np = l.getLongitude();
        double nacc = l.hasAccuracy() ? l.getAccuracy() : 0f;
        long nowMs = System.currentTimeMillis();
        // 基站/WiFi 定位经常偏出几百米，这种点不能拿来挪蓝点，更不能拿来挪镜头
        if (nacc > 80f) {
            return;
        }
        if (!selfHas) {
            selfLat = nl;
            selfLon = np;
        } else {
            double dm0 = Geo.distance(selfLat, selfLon, nl, np);
            // 5 秒内跳 300 米以上一定是 GPS 打偏（真实车速到不了），丢掉别让它拽着地图走
            double maxStep="plane".equals(sp.getString("mode","train")) ? 330:139;
            if (dm0 > Math.max(300,maxStep*(nowMs-selfTs)/1000.0+80) && nowMs - selfTs < 5000L) {
                return;
            }
            // 和记录时同一套逻辑：站着不动就别跟着 GPS 的十几米漂移抽，动了才平滑跟进
            double dm = dm0;
            double lim = Math.max(12.0, Math.min(nacc * 1.2, 40.0));
            float sp = l.hasSpeed() ? l.getSpeed() : -1f;
            boolean still = dm < lim && (sp < 0f || sp < 1.2f);
            if (!still) {
                selfLat += (nl - selfLat) * 0.45;
                selfLon += (np - selfLon) * 0.45;
            }
        }
        selfAcc = (float) nacc;
        selfHas = true;
        selfTs = nowMs;
        // 录制中地图只认 RecordService 那一路（它是整条轨迹用的同一个平滑点）。
        // 原来这里也往地图写一遍，两路各自平滑、互相差几十米，一秒内来回覆盖，
        // 地图就成了"跳出去又跳回来"的一抽一抽
        if (RecordService.running) {
            return;
        }
        if (map == null) return;
        map.setSelf(selfLat, selfLon, selfAcc);
        if (map.isFollow()) {
            map.setCenter(selfLat, selfLon);
        }
        if (!mapLoadedTrip && !RecordService.running) {
            mapLoadedTrip = true;
            map.setCenterNow(selfLat, selfLon);
            if(map!=null) map.setFollow(true);
        }
        if (!RecordService.running && gpsText != null) {
            gpsText.setText(String.format(Locale.CHINA, "GPS "+quality(selfAcc)+" ±%.0f m", selfAcc));
            gpsText.setTextColor(Ui.ACCENT);
        }
    }

    /** 地图右上角的圆形小按钮 */
    private TextView mapToolBtn(String label) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextSize(17f);
        b.setTextColor(0xFFFFFFFF);
        b.setGravity(Gravity.CENTER);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(Ui.round(0xE6151A21, dp(21)));
        b.setClickable(true);
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(42), dp(42)));
        return b;
    }

    // ---------------- 页面：地图 ----------------

    private View buildMapPage() {
        FrameLayout f = new FrameLayout(this);
        map = new MapTileView(this);
        map.setMode(mapMode);
        map.setCamParams(camFrame, camStep, camZoom);
        float llat = sp.getFloat("lastLat", 0f);
        float llon = sp.getFloat("lastLon", 0f);
        if (llat != 0f && llon != 0f) {
            if(map!=null) map.setCenterNow(llat, llon);
        }
        if(selfHas) map.setCenterNow(selfLat,selfLon);
        f.addView(map, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.round(0xF8151A21, dp(18)));
        card.setPadding(dp(16), dp(12), dp(16), dp(12));

        LinearLayout spdRow = new LinearLayout(this);
        spdRow.setOrientation(LinearLayout.HORIZONTAL);
        spdRow.setGravity(Gravity.BOTTOM);
        mapNow = Ui.tv(this, "0", 34f, Ui.ACCENT, true);
        mapNow.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        spdRow.addView(mapNow);
        TextView unit = Ui.tv(this, " km/h", 13f, Ui.SUB, false);
        LinearLayout.LayoutParams ulp = Ui.lp(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        ulp.leftMargin = dp(8);
        ulp.bottomMargin = dp(6);
        spdRow.addView(unit, ulp);
        card.addView(spdRow);

        mapInfo = Ui.tv(this, "距离 0 km · 时间 00:00:00 · 平均 0 · 最高 0", 12f, Ui.SUB, false);
        LinearLayout.LayoutParams ilp = Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        ilp.topMargin = dp(2);
        card.addView(mapInfo, ilp);

        TextView btn = pillButton("开始");
        recButtons.add(btn);
        LinearLayout.LayoutParams blp = Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        blp.topMargin = dp(12);
        card.addView(btn, blp);

        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.gravity = Gravity.BOTTOM;
        clp.setMargins(dp(14), 0, dp(14), dp(14));
        f.addView(card, clp);

        // 右上角工具：放大 / 缩小 / 回到我的位置
        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.VERTICAL);
        tools.setGravity(Gravity.CENTER);
        final TextView zin = mapToolBtn("＋");
        final TextView zout = mapToolBtn("－");
        final TextView zloc = mapToolBtn("◎");
        tools.addView(zin);
        LinearLayout.LayoutParams tlp1 = new LinearLayout.LayoutParams(dp(42), dp(42));
        tlp1.topMargin = dp(8);
        tools.addView(zout, tlp1);
        LinearLayout.LayoutParams tlp2 = new LinearLayout.LayoutParams(dp(42), dp(42));
        tlp2.topMargin = dp(8);
        tools.addView(zloc, tlp2);

        FrameLayout.LayoutParams toolsLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        toolsLp.gravity = Gravity.TOP | Gravity.END;
        toolsLp.topMargin = dp(12);
        toolsLp.rightMargin = dp(12);
        f.addView(tools, toolsLp);

        zin.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                map.zoomIn();
            }
        });
        zout.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                map.zoomOut();
            }
        });
        zloc.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startSelfLocation();
                if (map.centerOnSelf()) {
                    mapLoadedTrip = true;
                } else {
                    Toast.makeText(MainActivity.this,
                            "还没定位到，等几秒再点一下，或到室外开阔处", Toast.LENGTH_SHORT).show();
                }
            }
        });

        startSelfLocation();
        return f;
    }

    // ---------------- 页面：离线地图 ----------------

    private int offMode = 0;
    private int offLevel = 1;
    private int offWidthIdx = 1;
    private int offKind = 0;          // 0=视野矩形 1=轨迹走廊 2=整片（半径） 3=全国
    private int offBigLevel = 1;      // 整片下载的层级档
    private double[] offPts;          // 交错 GCJ 经纬度
    private double[] offRect;         // minLat,minLon,maxLat,maxLon（GCJ）
    private String offLabel = "未选择范围";
    private TextView offRangeText, offEstimateText, offProgressText, offStatsText, offStartBtn;
    private ProgressBar offBar;
    private int offPlanCount = -1;
    private int offPlanZmin = 8, offPlanZmax = 14;
    private String offProgressKey = "";

    private View buildOfflinePage() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setPadding(dp(18), dp(6), dp(18), dp(24));
        scroll.addView(p);

        LinearLayout tip = Ui.card(this);
        TextView t1 = Ui.tv(this, "记录全程不需要网络", 14f, Ui.TEXT, true);
        tip.addView(t1);
        TextView t2 = Ui.tv(this, "测速、轨迹、停站全靠 GPS 卫星，飞行模式也能录。只有地图底图需要联网，"
                + "提前下载后即可完全离线看图；下载好的底图存在手机里，不会被系统清理。", 12f, Ui.SUB, false);
        t2.setPadding(0, dp(8), 0, 0);
        t2.setLineSpacing(dp(4), 1f);
        tip.addView(t2);
        p.addView(tip, marginTop(8));

        p.addView(sectionTitle("底图类型"));
        p.addView(segmented(new String[]{"矢量", "卫星"}, offMode, new OnSelect() {
            @Override
            public void onSelect(int index) {
                offMode = index;
                offPlanCount = -1;
                estimateOffline();
            }
        }));

        p.addView(sectionTitle("下载范围"));
        LinearLayout rangeCard = Ui.card(this);
        offRangeText = Ui.tv(this, "未选择范围", 13f, Ui.TEXT, false);
        offRangeText.setLineSpacing(dp(3), 1f);
        rangeCard.addView(offRangeText);

        TextView pickTrip = Ui.tv(this, "沿历史行程下载整条线路 ›", 13f, Ui.ACCENT, false);
        pickTrip.setPadding(0, dp(10), 0, 0);
        pickTrip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                chooseTripForOffline();
            }
        });
        rangeCard.addView(pickTrip);

        TextView useView = Ui.tv(this, "用地图当前视野 ›（先在地图页缩放到要覆盖的范围）", 13f, Ui.ACCENT, false);
        useView.setPadding(0, dp(8), 0, 0);
        useView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                useMapView();
            }
        });
        rangeCard.addView(useView);

        TextView bigRange = Ui.tv(this, "整片区域下载 ›（半径 100 km～全国，不按当前位置的小范围）",
                13f, Ui.ACCENT, true);
        bigRange.setPadding(0, dp(10), 0, 0);
        bigRange.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                chooseBigRange();
            }
        });
        rangeCard.addView(bigRange);
        p.addView(rangeCard, marginTop(12));

        p.addView(sectionTitle("整片下载的层级（半径/全国时生效）"));
        p.addView(segmented(new String[]{"z5-9 概览", "z6-10 标准", "z6-11 详细", "z8-12 城市"}, offBigLevel,
                new OnSelect() {
                    @Override
                    public void onSelect(int index) {
                        offBigLevel = index;
                        if (offKind == 2 || offKind == 3) {
                            int[] r = bigLevelRange();
                            offPlanZmin = r[0];
                            offPlanZmax = r[1];
                        }
                        estimateOffline();
                    }
                }));

        p.addView(sectionTitle("走廊宽度（沿行程时生效）"));
        p.addView(segmented(new String[]{"10 km", "25 km", "50 km"}, offWidthIdx, new OnSelect() {
            @Override
            public void onSelect(int index) {
                offWidthIdx = index;
                estimateOffline();
            }
        }));

        p.addView(sectionTitle("精细程度（沿行程时生效）"));
        p.addView(segmented(new String[]{"粗略 z8-12", "标准 z8-14", "精细 z8-16"}, offLevel, new OnSelect() {
            @Override
            public void onSelect(int index) {
                offLevel = index;
                estimateOffline();
            }
        }));

        offEstimateText = Ui.tv(this, "选择范围后显示预计张数与体积", 12f, Ui.SUB, false);
        offEstimateText.setPadding(dp(4), dp(14), 0, 0);
        offEstimateText.setLineSpacing(dp(3), 1f);
        p.addView(offEstimateText);

        offStartBtn = Ui.tv(this, "开始下载", 16f, 0xFF0B0F14, true);
        offStartBtn.setGravity(Gravity.CENTER);
        offStartBtn.setBackground(Ui.round(0xFFFFFFFF, dp(26)));
        offStartBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                android.util.Log.i("TT", "click offline btn running=" + OfflineService.running + " plan=" + offPlanCount);
                if (OfflineService.running) {
                    stopOfflineDownload();
                } else {
                    startOfflineDownload();
                }
            }
        });
        // 开始下载按钮放在底部固定栏，不随内容滚动

        offBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        offBar.setMax(100);
        offBar.setProgress(0);
        offBar.setBackground(Ui.round(0xFF1C232C, dp(3)));
        try {
            offBar.setProgressTintList(android.content.res.ColorStateList.valueOf(Ui.ACCENT));
            offBar.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFF232C36));
        } catch (Throwable ignored) {
        }
        LinearLayout.LayoutParams blp = Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(6));
        blp.topMargin = dp(14);


        offProgressText = Ui.tv(this, "", 12f, Ui.SUB, false);
        offProgressText.setPadding(dp(2), dp(8), 0, 0);


        p.addView(sectionTitle("已下载底图"));
        LinearLayout statCard = Ui.card(this);
        offStatsText = Ui.tv(this, "", 13f, Ui.TEXT, false);
        offStatsText.setLineSpacing(dp(3), 1f);
        statCard.addView(offStatsText);
        TextView clearOff = Ui.tv(this, "清理离线底图", 13f, Ui.WARN, true);
        clearOff.setPadding(0, dp(12), 0, 0);
        clearOff.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmClearOffline();
            }
        });
        TextView rescan=Ui.tv(this,"重新统计占用空间",14f,Ui.ACCENT,true);
        rescan.setPadding(0,dp(12),0,dp(8));
        rescan.setOnClickListener(v->{OfflineTiles.invalidate(this);refreshOfflineStats();});
        statCard.addView(rescan);
        statCard.addView(clearOff);
        p.addView(statCard, marginTop(12));

        p.addView(sectionTitle("离线偏好"));
        boolean onlyOff = sp.getBoolean("offlineOnly", false);
        p.addView(segmented(new String[]{"离线优先（缺图联网补）", "严格离线"}, onlyOff ? 1 : 0, new OnSelect() {
            @Override
            public void onSelect(int index) {
                boolean only = index == 1;
                sp.edit().putBoolean("offlineOnly", only).apply();
                TileLoader.offlineOnly = only;
                if(map!=null) map.invalidate();
                Toast.makeText(MainActivity.this, only ? "严格离线：没下过的图会显示空白" : "离线优先：本地没有的图自动联网补",
                        Toast.LENGTH_SHORT).show();
            }
        }));



        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setPadding(dp(18), dp(8), dp(18), dp(10));
        bottom.setBackgroundColor(Ui.BG);
        offProgressText.setPadding(dp(2), 0, 0, dp(8));
        bottom.addView(offProgressText);
        bottom.addView(offBar, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(5)));
        LinearLayout.LayoutParams btnLp = Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        btnLp.topMargin = dp(8);
        bottom.addView(offStartBtn, btnLp);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.addView(scroll, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(bottom, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return root;
    }

    private boolean scanning,scanFailed;
    private void displayTiles(String text) {
        if(offStatsText!=null) offStatsText.setText(text);
        if(setOffInfo!=null) setOffInfo.setText(text);
    }

    private void refreshOfflineStats() {
        String cached=sp.getString("tileSummary",null);
        boolean dirty=sp.getBoolean("tilesDirty",true);
        displayTiles(cached==null ? "等待统计…" : cached+(dirty ? "（待更新）":""));
        if(scanning || OfflineService.running || OfflineTiles.clearing || (!dirty && cached!=null)) return;
        scanning=true;
        scanFailed=false;
        final int generation=OfflineTiles.generation;
        OfflineTiles.disk.execute(()->{
            try {
                String text=OfflineTiles.measure(getApplicationContext());
                runOnUiThread(()->{
                    scanning=false;
                    if(OfflineService.running || OfflineTiles.clearing) return;
                    if(generation!=OfflineTiles.generation){
                        if(!isDestroyed()) refreshOfflineStats();
                        return;
                    }
                    sp.edit().putBoolean("tilesDirty",false).putString("tileSummary",text).apply();
                    if(!isDestroyed()) displayTiles(text);
                });
            } catch(Exception e) {
                runOnUiThread(()->{scanning=false; scanFailed=true; displayTiles("统计失败，请重新统计");});
            }
        });
    }

    private void refreshSummary(){
        refreshOfflineStats();
        new Thread(()->{
            List<Trip> trips=db.listTrips();
            double sum=0;
            for(Trip t:trips) sum+=t.distance;
            String text=String.format(Locale.CHINA,"总里程 %.1f 公里 · %d 段行程 · 首屏布局 %d ms",
                    sum/1000,trips.size(),sp.getLong("layoutMs",0));
            runOnUiThread(()->{if(!isDestroyed()) setTag.setText(text);});
        },"trip-summary").start();
    }

    private int[] offLevelRange() {
        if (offLevel == 0) {
            return new int[]{8, 12};
        }
        if (offLevel == 2) {
            return new int[]{8, 16};
        }
        return new int[]{8, 14};
    }

    private double offBuffer() {
        return offWidthIdx == 0 ? 10000 : (offWidthIdx == 1 ? 25000 : 50000);
    }

    private void chooseTripForOffline() {
        new Thread(()->{
            List<Trip> trips=db.listTrips();
            runOnUiThread(()->{if(!isDestroyed() && !isFinishing()) showOfflineRoutes(trips);});
        },"offline-list").start();
    }

    private void showOfflineRoutes(List<Trip> trips) {
        if (trips.isEmpty()) {
            Toast.makeText(this, "还没有行程记录，先去录一段", Toast.LENGTH_SHORT).show();
            return;
        }
        final String[] items = new String[trips.size()];
        for (int i = 0; i < trips.size(); i++) {
            Trip t = trips.get(i);
            items[i] = String.format(Locale.CHINA, "%s · %.1f km", t.name, t.distance / 1000.0);
        }
        new AlertDialog.Builder(this)
                .setTitle("选择行程（按该线路缓存底图）")
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        loadTripForOffline(trips.get(which));
                    }
                }).show();
    }

    private void loadTripForOffline(Trip trip) {
        new Thread(()->{
            List<TrackPoint> raw=db.getPoints(trip.id);
            runOnUiThread(()->{ if(!isDestroyed()) setOfflineRoute(trip,raw); });
        },"offline-route").start();
    }

    private void setOfflineRoute(Trip trip,List<TrackPoint> raw) {
        if (raw.size() < 2) {
            Toast.makeText(this, "这段行程没有轨迹点", Toast.LENGTH_SHORT).show();
            return;
        }
        int step = Math.max(1, raw.size() / 500);
        List<Double> buf = new ArrayList<>();
        for (int i = 0; i < raw.size(); i += step) {
            double[] gcj = Geo.wgs2gcj(raw.get(i).lat, raw.get(i).lon);
            buf.add(gcj[0]);
            buf.add(gcj[1]);
        }
        TrackPoint last = raw.get(raw.size() - 1);
        double[] gcj = Geo.wgs2gcj(last.lat, last.lon);
        buf.add(gcj[0]);
        buf.add(gcj[1]);

        offPts = new double[buf.size()];
        for (int i = 0; i < buf.size(); i++) {
            offPts[i] = buf.get(i);
        }
        offRect = null;
        offKind = 1;
        offLabel = trip.name;
        offRangeText.setText(String.format(Locale.CHINA, "沿行程「%s」走廊下载\n全长 %.1f km，两侧各 %.0f km",
                trip.name, trip.distance / 1000.0, offBuffer() / 1000.0));
        estimateOffline();
    }

    private void useMapView() {
        double[] b = map.getBounds();
        offRect = b;
        offPts = null;
        offKind = 0;
        offPlanZmin = Math.max(4, map.getZoom() - 1);
        offPlanZmax = Math.min(17, map.getZoom() + 2);
        offLabel = "地图视野";
        offRangeText.setText(String.format(Locale.CHINA,
                "地图当前视野\n%.3f,%.3f ～ %.3f,%.3f\n层级 z%d–z%d（跟随当前缩放）",
                b[0], b[1], b[2], b[3], offPlanZmin, offPlanZmax));
        estimateOffline();
    }

    private void chooseBigRange() {
        final String[] items = {
                "半径 100 km（一个城市及近郊）",
                "半径 300 km（跨两三个城市）",
                "半径 1000 km（半个省到一个省）",
                "半径 2000 km（大区）",
                "全国（中国全境，一整块矩形）"
        };
        new AlertDialog.Builder(this)
                .setTitle("整片下载（以地图中心为圆心）")
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        useBigRange(which);
                    }
                }).show();
    }

    /** 给刚停过的站点命名：同名位置下次再停会自动带出这个名字 */
    /** 停站明细：停在哪一站、几点停下、几点发车、停了多久，点一行可以命名 */
    private void showStops() {
        if (!RecordService.running) {
            Toast.makeText(this, "开始记录后，这里会逐条列出每次停站", Toast.LENGTH_SHORT).show();
            return;
        }
        final List<StopRow> rows = db.listStops(RecordService.tripId);
        if (rows.isEmpty()) {
            Toast.makeText(this, "还没有停站。车速低于 3 km/h 连续 90 秒才记一次", Toast.LENGTH_LONG).show();
            return;
        }
        java.text.SimpleDateFormat hm = new java.text.SimpleDateFormat("HH:mm:ss", Locale.CHINA);
        int pad = (int) (getResources().getDisplayMetrics().density * 16);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, pad / 2);
        box.setBackgroundColor(0xFF14161A);
        String[] circle = {"①", "②", "③", "④", "⑤", "⑥", "⑦", "⑧", "⑨", "⑩"};
        final AlertDialog[] holder = new AlertDialog[1];
        for (int i = 0; i < rows.size(); i++) {
            final StopRow s = rows.get(i);
            String idx = i < circle.length ? circle[i] : String.valueOf(i + 1);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(0, pad / 2, 0, pad / 2);
            String head = s.ongoing()
                    ? String.format(Locale.CHINA, "%s %s 停车中 · 已停 %s", idx, hm.format(new java.util.Date(s.arrTs)), Ui.duration(s.stayMs()))
                    : String.format(Locale.CHINA, "%s %s 停 → %s 发 · 停 %s", idx,
                    hm.format(new java.util.Date(s.arrTs)), hm.format(new java.util.Date(s.depTs)), Ui.duration(s.stayMs()));
            TextView t1 = Ui.tv(this, head, 13f, Ui.TEXT, true);
            t1.setTypeface(android.graphics.Typeface.MONOSPACE);
            row.addView(t1);
            String nm = s.name == null ? "" : s.name.trim();
            TextView t2 = Ui.tv(this, nm.length() > 0 ? nm : "（点一下给这站命名）",
                    12f, nm.length() > 0 ? Ui.ACCENT : Ui.SUB, false);
            t2.setPadding(0, pad / 6, 0, 0);
            row.addView(t2);
            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    askStopName(s, holder[0]);
                }
            });
            box.addView(row);
        }
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(box);
        holder[0] = new AlertDialog.Builder(this)
                .setTitle("停站明细")
                .setView(sv)
                .setPositiveButton("好", null)
                .show();
    }

    /** 给某一站命名：写进这条记录，也写进位置网格，下次停同一处自动带上 */
    private void askStopName(final StopRow s, final AlertDialog list) {
        final android.widget.EditText et = new android.widget.EditText(this);
        et.setText(s.name == null ? "" : s.name);
        et.setHint("站名，比如「光山」");
        et.setSingleLine(true);
        new AlertDialog.Builder(this)
                .setTitle(String.format(Locale.CHINA, "%s 停的这站",
                        new java.text.SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(new java.util.Date(s.arrTs))))
                .setView(et)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        String v = et.getText().toString().trim();
                        db.nameStop(s, v);
                        if (s.lat == RecordService.lastStopLat && s.lon == RecordService.lastStopLon) {
                            RecordService.lastStopName = v;
                        }
                        if (list != null) {
                            list.dismiss();
                        }
                        update();
                        showStops();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void useBigRange(int idx) {
        double[] b = map.getBounds();
        double cLat = (b[0] + b[2]) / 2.0;
        double cLon = (b[1] + b[3]) / 2.0;
        if (idx == 4) {
            offRect = new double[]{17.0, 73.0, 54.0, 136.0};
            offKind = 3;
            offLabel = "全国";
        } else {
            double km = idx == 0 ? 100 : (idx == 1 ? 300 : (idx == 2 ? 1000 : 2000));
            double dLat = km / 111.0;
            double cos = Math.max(0.2, Math.cos(Math.toRadians(cLat)));
            double dLon = km / (111.0 * cos);
            offRect = new double[]{cLat - dLat, cLon - dLon, cLat + dLat, cLon + dLon};
            offKind = 2;
            offLabel = "半径" + (int) km + "km";
        }
        offPts = null;
        int[] r = bigLevelRange();
        offPlanZmin = r[0];
        offPlanZmax = r[1];
        offRangeText.setText(String.format(Locale.CHINA,
                "%s\n中心 %.3f, %.3f\n范围 %.2f, %.2f ～ %.2f, %.2f\n层级 z%d–z%d",
                idx == 4 ? "全国（中国全境）" : "整片 · " + offLabel,
                cLat, cLon, offRect[0], offRect[1], offRect[2], offRect[3], r[0], r[1]));
        estimateOffline();
    }

    private int[] bigLevelRange() {
        if (offBigLevel == 0) {
            return new int[]{5, 9};
        }
        if (offBigLevel == 2) {
            return new int[]{6, 11};
        }
        if (offBigLevel == 3) {
            return new int[]{8, 12};
        }
        return new int[]{6, 10};
    }

    private int planRequest;
    private Thread planning;
    private void estimateOffline() {
        int request=++planRequest;
        if(planning!=null) planning.interrupt();
        offPlanCount=-1;
        if (offKind == 1 && offPts == null) {
            return;
        }
        if (offKind != 1 && offRect == null) {
            return;
        }
        if (offKind == 1) {
            int[] r = offLevelRange();
            offPlanZmin = r[0];
            offPlanZmax = r[1];
        } else if (offKind == 2 || offKind == 3) {
            int[] r = bigLevelRange();
            offPlanZmin = r[0];
            offPlanZmax = r[1];
        }
        offEstimateText.setText("正在计算范围…");
        final int kind = offKind;
        final double[] pts = offPts;
        final double[] rect = offRect;
        final int zmin = offPlanZmin, zmax = offPlanZmax;
        final double buffer = offBuffer();
        final int mode = offMode;
        planning=new Thread(new Runnable() {
            @Override
            public void run() {
                final List<int[]> plan = kind == 1
                        ? OfflinePlan.path(zmin, zmax, pts, buffer)
                        : OfflinePlan.view(zmin, zmax, rect[0], rect[1], rect[2], rect[3]);
                final int n = plan.size();
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if(request!=planRequest || isDestroyed()) return;
                        offPlanCount = n;
                        if(n>400000){offEstimateText.setText("超过 40 万张，请缩小范围或降低层级");return;}
                        if (n == 0) {
                            offEstimateText.setText("该范围没有可用瓦片，请换一个范围");
                            return;
                        }
                        long bytes = OfflinePlan.estimateBytes(n, mode);
                        String warn = n > 400000 ? "\n超过单次上限（40 万张），请降低层级或缩小范围。"
                                : (n > 60000 ? "\n张数较多，建议连着 WiFi 下载。" : "");
                        offEstimateText.setText(String.format(Locale.CHINA,
                                "预计 %d 张 · 约 %s（z%d–z%d）%s", n, OfflineTiles.human(bytes), zmin, zmax, warn));
                    }
                });
            }
        },"tile-estimate");
        planning.start();
    }

    private void startOfflineDownload() {
        if(OfflineTiles.clearing || offPlanCount>400000) {
            Toast.makeText(this,OfflineTiles.clearing ? "正在清理，请稍后再试":"请缩小下载范围",Toast.LENGTH_SHORT).show();
            return;
        }
        if (offPlanCount <= 0) {
            Toast.makeText(this, "请先选择下载范围", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!TileLoader.netOkCached(this)) {
            Toast.makeText(this, "当前没有网络，下载需要联网", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent i = new Intent(this, OfflineService.class);
        i.setAction(OfflineService.ACTION_START);
        i.putExtra("mode", offMode);
        i.putExtra("zmin", offPlanZmin);
        i.putExtra("zmax", offPlanZmax);
        i.putExtra("kind", offKind);
        i.putExtra("label", offLabel);
        if (offKind == 1) {
            i.putExtra("pts", offPts);
            i.putExtra("buffer", offBuffer());
        } else {
            i.putExtra("lat1", offRect[0]);
            i.putExtra("lon1", offRect[1]);
            i.putExtra("lat2", offRect[2]);
            i.putExtra("lon2", offRect[3]);
        }
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(i);
        } else {
            startService(i);
        }
        Toast.makeText(this, "已开始下载，可锁屏或切后台", Toast.LENGTH_SHORT).show();
    }

    private void stopOfflineDownload() {
        Intent i = new Intent(this, OfflineService.class);
        i.setAction(OfflineService.ACTION_CANCEL);
        startService(i);
        Toast.makeText(this, "正在停止下载", Toast.LENGTH_SHORT).show();
    }

    private void confirmClearOffline() {
        String[] options={"当前地图范围内的完整瓦片（两种底图）","全部矢量地图","全部卫星地图","全部离线地图"};
        new AlertDialog.Builder(this).setTitle("选择清理范围").setItems(options,(dialog,index)->{
            double[] bounds=index==0 ? map.getBounds():null;
            if(index==0 && (map.getWidth()==0 || bounds==null)) {
                Toast.makeText(this,"请先打开地图并选择范围",Toast.LENGTH_LONG).show();return;
            }
            String area=bounds==null ? "" : String.format(Locale.CHINA,"\n%.3f, %.3f 至 %.3f, %.3f",bounds[0],bounds[1],bounds[2],bounds[3]);
            new AlertDialog.Builder(this).setTitle("确认清理？").setMessage(options[index]+area+"\n删除后不可恢复。")
                .setNegativeButton("取消",null).setPositiveButton("清理",(d,i)->{
                    if(OfflineService.running || OfflineTiles.clearing) {
                        Toast.makeText(this,"请等下载或清理完成",Toast.LENGTH_SHORT).show();return;
                    }
                    OfflineTiles.clearing=true;
                    OfflineTiles.invalidate(this);
                    displayTiles("正在清理…");
                    OfflineTiles.disk.execute(()->{
                        String result;
                        try { result="已删除 "+OfflineTiles.clear(this,index==1?0:index==2?1:-1,bounds)+" 个文件"; }
                        catch(Exception e){result="部分文件未能清理";}
                        final String message=result;
                        runOnUiThread(()->{
                            OfflineTiles.clearing=false;
                            OfflineTiles.invalidate(this);
                            if(!isDestroyed()){
                                refreshOfflineStats();
                                Toast.makeText(this,message,Toast.LENGTH_LONG).show();
                            }
                        });
                    });
                }).show();
        }).show();
    }

    private void refreshOfflineProgress() {
        if (offProgressText == null) {
            return;
        }
        boolean running = OfflineService.running;
        if (running && OfflineService.total==0){
            offProgressText.setText("正在准备下载…");
            offStartBtn.setText("停止下载");
            offProgressKey="planning";
            return;
        }
        if (running) {
            String want = String.format(Locale.CHINA, "run:%d:%d:%d:%d", OfflineService.done,
                    OfflineService.total, OfflineService.failed, OfflineService.bytes);
            if (want.equals(offProgressKey)) {
                return;
            }
            offProgressKey = want;
            int pct = OfflineService.percent();
            offBar.setProgress(pct);
            offProgressText.setText(String.format(Locale.CHINA,
                    "正在下载 %d%% · %d/%d 张 · 已存 %s · 失败 %d",
                    pct, OfflineService.done, OfflineService.total,
                    OfflineTiles.human(OfflineService.bytes), OfflineService.failed));
            offStartBtn.setText("停止下载");
            offStartBtn.setTextColor(0xFFFFFFFF);
            offStartBtn.setBackground(Ui.round(0xFFE5484D, dp(26)));
        } else {
            String wantIdle = "idle:" + OfflineService.done + ":" + OfflineService.failed
                    + ":" + OfflineService.finishedOk + ":" + OfflineService.cancelled
                    + ":" + (OfflineService.error == null ? "" : OfflineService.error);
            if (wantIdle.equals(offProgressKey)) {
                return;
            }
            offProgressKey = wantIdle;
            offStartBtn.setText("开始下载");
            offStartBtn.setTextColor(0xFF0B0F14);
            offStartBtn.setBackground(Ui.round(0xFFFFFFFF, dp(26)));
            if (OfflineService.finishedOk) {
                String add = OfflineService.bytes > 0
                        ? "新增 " + OfflineTiles.human(OfflineService.bytes)
                        : "本次无新增（这些瓦片之前已下载过）";
                offProgressText.setText(String.format(Locale.CHINA,
                        "下载完成：成功 %d 张 · 失败 %d 张 · %s",
                        OfflineService.done, OfflineService.failed, add));
                offBar.setProgress(100);
                refreshOfflineStats();
            } else if (OfflineService.error != null) {
                offProgressText.setText("下载中止：" + OfflineService.error);
            } else if (OfflineService.cancelled && OfflineService.done > 0) {
                offProgressText.setText(String.format(Locale.CHINA,
                        "已停止，完成 %d 张（下次继续会自动跳过已下载部分）", OfflineService.done));
                refreshOfflineStats();
            }
        }
    }

    // ---------------- 页面：设置 ----------------

    private View buildSetPage() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setPadding(dp(18), dp(6), dp(18), dp(24));
        scroll.addView(p);

        p.addView(sectionTitle("出行方式"));
        String md0 = sp.getString("mode", "train");
        int mdi = "car".equals(md0) ? 1 : ("plane".equals(md0) ? 2 : 0);
        p.addView(segmented(new String[]{"火车 / 高铁", "自己开车", "坐飞机"}, mdi, new OnSelect() {
            @Override
            public void onSelect(int index) {
                sp.edit().putString("mode", index == 0 ? "train" : (index == 1 ? "car" : "plane")).apply();
            }
        }));
        android.widget.TextView modeTip = Ui.tv(this, "开车把停站窗口收紧：30 秒不动、走出 60 米算一站，红绿灯也能记成一次停；火车仍是 90 秒 / 80 米。"
                + "坐飞机不判停站（滑行、空中等待不该算「停」），判假上限放到 1100，最高速不再被压到 350。", 12f, Ui.SUB, false);
        modeTip.setPadding(dp(4), dp(8), dp(4), 0);
        p.addView(modeTip);

        p.addView(sectionTitle("车型（决定表盘量程）"));
        String[] profiles = {"普速 160", "动车 250", "高铁 350", "飞机 1000"};
        int current = gaugeBaseMax >= 1000f ? 3 : (gaugeBaseMax >= 350f ? 2 : (gaugeBaseMax >= 250f ? 1 : 0));
        p.addView(segmented(profiles, current, new OnSelect() {
            @Override
            public void onSelect(int index) {
                float m = index == 0 ? 160f : (index == 1 ? 250f : (index == 2 ? 350f : 1000f));
                gaugeBaseMax = m;
                gaugeMax = m;
                sp.edit().putFloat("gaugeMax", m).apply();
                gauge.setMax(m);
            }
        }));
        android.widget.TextView capTip = Ui.tv(this, "量程只决定表盘画到哪，不影响记录：遇到更快的车，表盘会自己往上放大一圈（160→250→350→420→520→800→1000），指针不会一直顶死，速度、里程、最高速照常记。坐飞机选「飞机 1000」，巡航 850 上下就落在表盘中间。", 12f, Ui.SUB, false);
        capTip.setPadding(dp(4), dp(8), dp(4), 0);
        p.addView(capTip);

        p.addView(sectionTitle("地图底图"));
        p.addView(segmented(new String[]{"矢量", "卫星", "关闭"}, mapMode, new OnSelect() {
            @Override
            public void onSelect(int index) {
                mapMode = index;
                sp.edit().putInt("mapMode", index).apply();
                if(map!=null) map.setMode(index);
            }
        }));

        // 停站识别：用本地车站库自动起名，还是退回按位置查地名
        p.addView(sectionTitle("停站识别"));
        p.addView(segmented(new String[]{"自动认站（离线库）", "只记地名"}, sp.getBoolean("stationLib", true) ? 0 : 1, new OnSelect() {
            @Override
            public void onSelect(int index) {
                sp.edit().putBoolean("stationLib", index == 0).apply();
            }
        }));
        TextView libTip = Ui.tv(this, String.format(Locale.CHINA,
                "火车停站时查找 1 公里内的车站，其他地面出行查找 %.0f 米内的车站（%s），"
                        + "直接起名「信阳站」这种；关掉就退回按位置查地名。", StationLib.RADIUS, StationLib.size()>0 ? "内置 "+StationLib.size()+" 个客运站":"车站库加载中"), 12f, Ui.SUB, false);
        libTip.setPadding(dp(4), dp(8), dp(4), 0);
        p.addView(libTip);

        // 悬浮小表：切到桌面或别的 App，也能看到车速和"在不在记"
        p.addView(sectionTitle("悬浮窗"));
        p.addView(segmented(new String[]{"开（桌面也能看车速）", "关"},
                sp.getBoolean("floatWin", true) ? 0 : 1, new OnSelect() {
            @Override
            public void onSelect(int index) {
                boolean on = index == 0;
                sp.edit().putBoolean("floatWin", on).apply();
                if (!on) {
                    FloatingSpeed.hide();
                } else if (RecordService.running) {
                    if (FloatingSpeed.canShow(MainActivity.this)) {
                        FloatingSpeed.show(MainActivity.this);
                    } else {
                        Toast.makeText(MainActivity.this, "还要给系统「显示在其他应用上层」权限", Toast.LENGTH_SHORT).show();
                    }
                }
            }
        }));
        LinearLayout floatCard = Ui.card(this);
        floatCard.addView(permRow("显示在其他应用上层", FloatingSpeed.canShow(this)));
        TextView floatBtn = Ui.tv(this, FloatingSpeed.canShow(this) ? "已允许，回到桌面就能看到小窗"
                : "去系统里打开「显示在其他应用上层」›", 13f, FloatingSpeed.canShow(this) ? Ui.SUB : Ui.ACCENT, false);
        floatBtn.setPadding(0, dp(8), 0, 0);
        floatBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:" + getPackageName())));
                } catch (Throwable t) {
                    openAppSettings();
                }
            }
        });
        floatCard.addView(floatBtn);
        TextView floatTip = Ui.tv(this, "小窗只显示当前车速和「在记 / 没在记 / 断档几段」，可以拖着挪位置，点一下就回到 App。"
                + "它跟通知栏一样只是显示，不额外定位、不联网；结束记录时自动收起。", 12f, Ui.SUB, false);
        floatTip.setPadding(0, dp(6), 0, 0);
        floatCard.addView(floatTip);
        p.addView(floatCard, marginTop(12));

        p.addView(sectionTitle("地图镜头"));
        p.addView(segmented(new String[]{"紧凑 24%", "标准 40%", "宽松 60%"},
                camFrame <= 0.15 ? 0 : (camFrame >= 0.26 ? 2 : 1), new OnSelect() {
            @Override
            public void onSelect(int index) {
                camFrame = index == 0 ? 0.12 : (index == 1 ? 0.20 : 0.30);
                sp.edit().putFloat("camFrame", (float) camFrame).apply();
                if(map!=null) map.setCamParams(camFrame, camStep, camZoom);
            }
        }));
        p.addView(segmented(new String[]{"每帧 25 m", "每帧 40 m", "每帧 70 m"},
                camStep <= 30 ? 0 : (camStep >= 55 ? 2 : 1), new OnSelect() {
            @Override
            public void onSelect(int index) {
                camStep = index == 0 ? 25.0 : (index == 1 ? 40.0 : 70.0);
                sp.edit().putFloat("camStep", (float) camStep).apply();
                if(map!=null) map.setCamParams(camFrame, camStep, camZoom);
            }
        }));
        p.addView(segmented(new String[]{"15 级", "16 级", "17 级"},
                camZoom <= 15 ? 0 : (camZoom >= 17 ? 2 : 1), new OnSelect() {
            @Override
            public void onSelect(int index) {
                camZoom = index == 0 ? 15 : (index == 1 ? 16 : 17);
                sp.edit().putInt("camZoom", camZoom).apply();
                if(map!=null) map.setCamParams(camFrame, camStep, camZoom);
            }
        }));
        TextView camTip = Ui.tv(this, "跟框＝蓝点在屏幕中间多大的范围里晃、地图不动；调紧地图更稳，但一挪就是整屏滑一段；"
                + "放宽看得远，蓝点不容易贴边。每帧米数控制镜头追的速度，越小越柔和、越容易落后。这三项只在录制跟随时生效，手拖地图随时能脱离。", 12f, Ui.SUB, false);
        camTip.setPadding(dp(4), dp(8), dp(4), 0);
        p.addView(camTip);

        p.addView(sectionTitle("离线底图"));
        LinearLayout offCard = Ui.card(this);
        final TextView offInfo = Ui.tv(this, "", 13f, Ui.TEXT, false);
        offCard.addView(offInfo);
        setOffInfo = offInfo;
        TextView goOff = Ui.tv(this, "去「离线」页下载底图 ›", 13f, Ui.ACCENT, false);
        goOff.setPadding(0, dp(10), 0, 0);
        goOff.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showTab(TAB_OFF);
            }
        });
        offCard.addView(goOff);
        p.addView(offCard, marginTop(12));

        p.addView(sectionTitle("数据"));
        LinearLayout dataCard = Ui.card(this);
        final TextView total = Ui.tv(this, "", 15f, Ui.TEXT, true);
        dataCard.addView(total);
        dataCard.setTag(total);
        p.addView(dataCard, marginTop(12));
        setTag = total;

        TextView clear = Ui.tv(this, "清除全部行程数据", 14f, Ui.WARN, true);
        clear.setGravity(Gravity.CENTER);
        clear.setBackground(Ui.roundStroke(0xFF151A21, dp(14), 0xFF3A2530, dp(1)));
        clear.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmClear();
            }
        });
        p.addView(clear, marginTopSize(12, 50));

        p.addView(sectionTitle("权限"));
        LinearLayout permCard = Ui.card(this);
        permCard.addView(permRow("定位（精确位置）", hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)));
        permCard.addView(permRow("通知（后台常驻）", Build.VERSION.SDK_INT < 33
                || hasPermission("android.permission.POST_NOTIFICATIONS")));
        permCard.addView(permRow(Build.VERSION.SDK_INT >= 29
                ? "后台定位（始终允许）" : "后台定位（本机系统不分）", bgLocationGranted()));
        permCard.addView(permRow("电池优化（已关闭）", batteryUnrestricted()));
        TextView bgTip = Ui.tv(this, "长行程一定要开这两项：只给「仅使用中」的定位、或者系统把 App 冻进省电模式，"
                + "锁屏后 GPS 会被掐断，轨迹就会整段缺失（这趟 02:49–03:03 丢了 14 分钟就是这么来的）。"
                + "小米/红米还要在「应用设置 → 省电策略」里选「无限制」，并把 App 锁进最近任务。", 12f, Ui.SUB, false);
        bgTip.setPadding(0, dp(10), 0, 0);
        bgTip.setLineSpacing(dp(3), 1f);
        permCard.addView(bgTip);
        TextView bgBtn = Ui.tv(this, "去授权后台定位（选「始终允许」）›", 13f, Ui.ACCENT, false);
        bgBtn.setPadding(0, dp(10), 0, 0);
        bgBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openAppSettings();
            }
        });
        permCard.addView(bgBtn);
        TextView battBtn = Ui.tv(this, "关闭电池优化（长行程必做）›", 13f, Ui.ACCENT, false);
        battBtn.setPadding(0, dp(6), 0, 0);
        battBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                } catch (Throwable t) {
                    openAppSettings();
                }
            }
        });
        permCard.addView(battBtn);
        TextView open = Ui.tv(this, "打开系统应用设置 ›", 13f, Ui.ACCENT, false);
        open.setPadding(0, dp(10), 0, 0);
        open.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openAppSettings();
            }
        });
        permCard.addView(open);
        p.addView(permCard, marginTop(12));

        p.addView(sectionTitle("关于"));
        LinearLayout aboutCard = Ui.card(this);
        String vname = "1.8";
        try {
            vname = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable ignored) {
        }
        aboutCard.addView(Ui.tv(this, "列车轨迹 " + vname, 14f, Ui.TEXT, true));
        TextView desc = Ui.tv(this, "火车行程轨迹与速度记录：分段平均速度、隧道丢星补点、自动识别停车发车、"
                + "地图轨迹、分享长图、历史行程与 GPX/CSV 导出。\n1.9 新增：仪表盘和数字页直接显示停站次数与当前停车时长，"
                + "点一下「停站」可以给刚停的站命名，同名位置下次再停自动带出。\n1.8：定位漂移过滤、断档画灰虚线。\n底图 © 高德地图，仅供个人记录使用。", 12f, Ui.SUB, false);
        desc.setPadding(0, dp(8), 0, 0);
        desc.setLineSpacing(dp(4), 1f);
        aboutCard.addView(desc);
        p.addView(aboutCard, marginTop(12));

        return scroll;
    }

    private TextView setTag;
    private TextView setOffInfo;

    private LinearLayout.LayoutParams marginTop(int dp) {
        LinearLayout.LayoutParams lp = Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(dp);
        return lp;
    }

    private LinearLayout.LayoutParams marginTopSize(int dpTop, int heightDp) {
        LinearLayout.LayoutParams lp = Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp));
        lp.topMargin = dp(dpTop);
        return lp;
    }

    private TextView sectionTitle(String s) {
        TextView t = Ui.tv(this, s, 12f, Ui.SUB, false);
        t.setPadding(dp(4), dp(16), 0, dp(8));
        return t;
    }

    private LinearLayout permRow(String name, boolean granted) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setPadding(0, dp(6), 0, dp(6));
        r.addView(Ui.tv(this, name, 13f, Ui.TEXT, false), Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView s = Ui.tv(this, granted ? "已允许" : "未允许", 13f, granted ? Ui.GREEN : Ui.WARN, false);
        r.addView(s);
        return r;
    }

    // ---------------- 通用小控件 ----------------

    private interface OnSelect {
        void onSelect(int index);
    }

    private TextView addStat(LinearLayout parent, String label, boolean withDivider, float size) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(4), dp(4), dp(4), dp(4));
        c.addView(Ui.tv(this, label, 11.5f, Ui.SUB, false));
        TextView v = Ui.tv(this, "0", size, Ui.ACCENT, true);
        v.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        v.setPadding(0, dp(2), 0, 0);
        v.setSingleLine(true);
        c.addView(v);
        parent.addView(c, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return v;
    }

    private TextView pillButton(String text) {
        TextView b = Ui.tv(this, text, 16f, 0xFF0B0F14, true);
        b.setGravity(Gravity.CENTER);
        b.setBackground(Ui.round(0xFFFFFFFF, dp(28)));
        b.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggle();
            }
        });
        return b;
    }

    private LinearLayout segmented(String[] items, int selected, final OnSelect cb) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.HORIZONTAL);
        wrap.setBackground(Ui.round(Ui.CARD, dp(14)));
        wrap.setPadding(dp(6), dp(6), dp(6), dp(6));
        final TextView[] cells = new TextView[items.length];
        for (int i = 0; i < items.length; i++) {
            final int idx = i;
            TextView t = Ui.tv(this, items[i], 13f, i == selected ? 0xFF0B0F14 : Ui.SUB, i == selected);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, dp(10), 0, dp(10));
            t.setBackground(i == selected ? Ui.round(Ui.ACCENT, dp(10)) : null);
            t.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    for (int k = 0; k < cells.length; k++) {
                        boolean on = k == idx;
                        cells[k].setTextColor(on ? 0xFF0B0F14 : Ui.SUB);
                        cells[k].setTypeface(on ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
                        cells[k].setBackground(on ? Ui.round(Ui.ACCENT, dp(10)) : null);
                    }
                    cb.onSelect(idx);
                }
            });
            cells[i] = t;
            wrap.addView(t, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        return wrap;
    }

    private boolean hasPermission(String perm) {
        return Build.VERSION.SDK_INT < 23 || checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
    }

    private void openAppSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Throwable ignored) {
        }
    }

    /** Android 9 及以下只有"允许/不允许"，10 起才分「仅使用中 / 始终允许」 */
    private boolean bgLocationGranted() {
        if (Build.VERSION.SDK_INT < 29) {
            return true;
        }
        return checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean batteryUnrestricted() {
        try {
            if (Build.VERSION.SDK_INT < 23) {
                return true;
            }
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Throwable t) {
            return true;
        }
    }

    // ---------------- 权限 ----------------

    private void requestBasicPermissions() {
        if (Build.VERSION.SDK_INT < 23) {
            return;
        }
        ArrayList<String> need = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.ACCESS_FINE_LOCATION);
            need.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            need.add("android.permission.POST_NOTIFICATIONS");
        }
        if (Build.VERSION.SDK_INT < 29
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        }
        if (Build.VERSION.SDK_INT == 29 && !bgLocationGranted()) {
            need.add(Manifest.permission.ACCESS_BACKGROUND_LOCATION);   // 10 还肯在同一个弹窗里问，11 起只能去设置
        }
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), 100);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 100
                && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "记录轨迹需要定位权限，可在设置页打开系统设置授权", Toast.LENGTH_LONG).show();
        }
        startSelfLocation();
    }

    // ---------------- 记录控制 ----------------

    /** 结束记录一定要二次确认：这一下点错，跑了几小时的数据就断了，没法接着录 */
    private void confirmStop() {
        final long elapsed = RecordService.elapsedMs();
        String msg = String.format(Locale.CHINA,
                "已记录 %s · 里程 %s km · 停站 %d 次\n结束后这趟就存档了，不能接着往下录。",
                Ui.duration(elapsed), Ui.km(RecordService.distM), RecordService.stopCount);
        // 最后一次定位要是很久以前，说明最后这段压根没记上（到站/发车都会丢），
        // 就在这个确认弹窗里说清楚——这跟"手滑点错"是两回事，但都是结束前该看一眼的
        long lastAge = RecordService.lastFixTs > 0
                ? (System.currentTimeMillis() - RecordService.lastFixTs) / 1000 : -1;
        if (lastAge >= 60) {
            msg += String.format(Locale.CHINA,
                    "\n⚠ 最后一次定位在 %d 分 %d 秒前，最后这段到站/发车可能没记上。",
                    lastAge / 60, lastAge % 60);
        } else if (lastAge >= 15) {
            msg += String.format(Locale.CHINA, "\n⚠ 最后一次定位在 %d 秒前，最后这点路可能没记全。", lastAge);
        }
        new AlertDialog.Builder(this)
                .setTitle("结束这次记录？")
                .setMessage(msg)
                .setPositiveButton("结束并存档", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        doStop();
                    }
                })
                .setNegativeButton("继续记录", null)
                .show();
    }

    private void doStop() {
        final long tid = RecordService.tripId;      // 服务收尾前先记住这趟的 id
        startService(new Intent(this, RecordService.class).setAction(RecordService.ACTION_STOP));
        Toast.makeText(this, "已结束记录，正在生成本次行程", Toast.LENGTH_SHORT).show();
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if(isDestroyed() || isFinishing()) return;
                if(RecordService.running && RecordService.tripId==tid) {
                    handler.postDelayed(this,250);
                    return;
                }
                mapLoadedTrip = false;      // 刚结束的这趟，地图重新按新行程取点（含停站标点）
                update();
                // 结束就直接把"本次行程"摊开给人看：起终点、里程用时、最高/均速、停站与途经站
                if (tid > 0) {
                    Intent it = new Intent(MainActivity.this, TripDetailActivity.class);
                    it.putExtra("trip_id", tid);
                    it.putExtra("just", true);
                    startActivity(it);
                }
            }
        }, 250);
    }

    private void toggle() {
        if (RecordService.running) {
            confirmStop();
            return;
        }
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION}, 100);
            return;
        }
        long previous=sp.getLong("activeTrip",-1L);
        if(previous>0 && db.getTrip(previous)!=null){
            new AlertDialog.Builder(this).setTitle("上次记录意外中断")
                .setMessage("可继续上次行程，或保留已保存的定位点并开始新行程。")
                .setPositiveButton("继续记录",(d,i)->beginRecording(previous))
                .setNegativeButton("新行程",(d,i)->beginRecording(-1L))
                .setNeutralButton("取消",null).show();
            return;
        }
        beginRecording(-1L);
    }

    private void beginRecording(long resumeId){
        if(RecordService.running) return;
        Intent i = new Intent(this, RecordService.class).setAction(RecordService.ACTION_START);
        i.putExtra("resumeId",resumeId);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(i);
        } else {
            startService(i);
        }
        startSelfLocation();
        if(map!=null) map.setFollow(true);
        if (selfHas && map!=null) {
            map.setCenterNow(selfLat, selfLon);
            if (map.getZoom() < 16) {
                map.zoomIn();
            }
        }
        handler.removeCallbacks(refresh);
        handler.postDelayed(refresh, 400);
    }

    // ---------------- 刷新 ----------------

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
    protected void onResume() {
        super.onResume();
        gauge.setMax(gaugeMax);
        if(map!=null) map.setMode(mapMode);
        if(map!=null) map.setCamParams(camFrame, camStep, camZoom);
        TileLoader.offlineOnly = sp.getBoolean("offlineOnly", false);
        if(tab==TAB_SET) refreshSummary();
        if(tab==TAB_OFF) refreshOfflineStats();
        startSelfLocation();
        handler.removeCallbacks(refresh);
        handler.post(refresh);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(refresh);
        stopSelfLocation();
    }

    /** 退到后台就不再自听定位，省电；记录中的坐标由 RecordService 提供 */
    private void stopSelfLocation() {
        try {
            if (selfLm != null && selfListener != null && selfLocating) {
                selfLm.removeUpdates(selfListener);
            }
        } catch (Throwable ignored) {
        }
        selfLocating = false;
    }

    private String quality(float acc) {
        return acc<=0 ? "精度未知":acc<=10 ? "良好":acc<=30 ? "一般":"较弱";
    }

    private void update() {
        boolean rec = RecordService.running;
        float kmh = rec ? RecordService.speedKmh : 0f;
        // 定位断了就别把上一帧的速度挂在表盘上：屏幕上该归零，原因交给下面的"无定位 N 秒"
        if (rec && RecordService.lastFixTs > 0
                && System.currentTimeMillis() - RecordService.lastFixTs > 8000) {
            kmh = 0f;
        }
        // 表盘量程跟着车速往上放大一圈（只放大不缩回，免得来回跳），停车后再落回设置值
        if (rec) {
            float need = kmh * 1.06f;
            if (need > gaugeMax) {
                float nm = 1000f;
                for (float l : new float[]{160f, 250f, 350f, 420f, 520f, 800f, 1000f}) {
                    if (l >= need) {
                        nm = l;
                        break;
                    }
                }
                gaugeMax = nm;
                gauge.setMax(nm);
            }
        } else {
            // 坐飞机没改量程时，也按 1000 的表盘画：350 盘面下巡航 850 会把指针顶死
            float effBase = "plane".equals(sp.getString("mode", "train")) ? 1000f : gaugeBaseMax;
            if (gaugeMax != effBase) {
                gaugeMax = effBase;
                gauge.setMax(effBase);
            }
        }
        gauge.setValue(kmh);
        // 低速留一位小数：原来 %.0f 会把 4 km/h 以下的真实速度抹成 0，看着像"车没动"
        if(numSpeed!=null) numSpeed.setText(kmh < 9.95f ? String.format(Locale.CHINA, "%.1f", kmh)
                : String.format(Locale.CHINA, "%.0f", kmh));

        long elapsed = rec ? RecordService.elapsedMs() : 0;
        double dist = rec ? RecordService.distM : 0;
        float max = rec ? RecordService.maxKmh : 0;
        double avg = elapsed > 0 ? dist / (elapsed / 1000.0) * 3.6 : 0;

        dashTime.setText(Ui.duration(elapsed));
        dashDist.setText(Ui.km(dist));
        dashMax.setText(Ui.kmh(max));
        dashAvg.setText(String.format(Locale.CHINA, "%.0f", avg));
        if(numTotal!=null) numTotal.setText("本次里程 "+Ui.km(dist)+" 公里");
        if(numTime!=null) numTime.setText(Ui.duration(elapsed));
        if(numDist!=null) numDist.setText(Ui.km(dist));
        if(numMax!=null) numMax.setText(Ui.kmh(max));
        if(numAvg!=null) numAvg.setText(String.format(Locale.CHINA, "%.0f", avg));

        if(mapNow!=null) mapNow.setText(String.format(Locale.CHINA, "%.0f", kmh));
        // 停站：次数 + 站名 + 现在停着还是走着
        int stops = rec ? RecordService.stopCount : 0;
        long stopFor = (rec && RecordService.stopStartTs > 0)
                ? System.currentTimeMillis() - RecordService.stopStartTs : 0;
        String stopTxt = stops + " 次";
        if (stops > 0 && RecordService.lastStopName != null
                && RecordService.lastStopName.length() > 0) {
            stopTxt = stops + " 次 · " + RecordService.lastStopName;
        }
        String stopNowTxt = stopFor > 0 ? "停车 " + Ui.duration(stopFor) : (rec ? "运行中" : "—");
        // 定位断了要说出来：否则录了一小时、其实只有十二分钟的点，用户在屏幕上完全看不出来
        if (rec && RecordService.lastFixTs > 0) {
            long lost = (System.currentTimeMillis() - RecordService.lastFixTs) / 1000;
            if (lost >= 20) {
                stopNowTxt = "无定位 " + lost + " 秒";
            }
        }
        if (dashStop != null) {
            dashStop.setText(stopTxt);
            dashStopNow.setText(stopNowTxt);
        }
        if (numStop != null) {
            numStop.setText(stopTxt);
            numStopNow.setText(stopNowTxt);
        }
        int gaps = rec ? RecordService.gapSegs : 0;
        double gapKm = rec ? RecordService.gapMeters / 1000.0 : 0;
        String gapTxt = gaps > 0
                ? String.format(Locale.CHINA, " · 断档 %d 段%s", gaps,
                gapKm >= 0.05 ? String.format(Locale.CHINA, " 约 %.1f km 未记", gapKm) : "")
                : "";
        if(mapInfo!=null) mapInfo.setText(String.format(Locale.CHINA, "距离 %s · 时间 %s · 平均 %.0f · 最高 %.0f%s",
                Ui.km(dist), Ui.duration(elapsed), avg, max, gapTxt));

        if(rec && RecordService.storageError){
            gpsText.setText("存储写入失败，正在重试");
            gpsText.setTextColor(Ui.WARN);
        } else if (rec && RecordService.lat != 0) {
            long lost = RecordService.lastFixTs > 0
                    ? (System.currentTimeMillis() - RecordService.lastFixTs) / 1000 : 0;
            if (!bgLocationGranted()) {
                // 光有"仅使用中"的定位，锁屏/切后台会被系统掐掉，录制中就得提醒，别等丢完才发现
                gpsText.setText("后台定位未授权：锁屏会丢点，点此去开「始终允许」›");
                gpsText.setTextColor(Ui.WARN);
            } else if (lost >= 8) {
                gpsText.setText(String.format(Locale.CHINA, "GPS: 信号中断 %d 秒（这段是直连）", lost));
                gpsText.setTextColor(Ui.WARN);
            } else {
                gpsText.setText(String.format(Locale.CHINA, "GPS "+quality(RecordService.acc)+" ±%.0f m · %d 星",
                        RecordService.acc, RecordService.satsUsed));
                gpsText.setTextColor(Ui.ACCENT);
            }
            long now = System.currentTimeMillis();
            if (now - lastPosSave > 10000) {
                lastPosSave = now;
                sp.edit().putFloat("lastLat", (float) RecordService.lat)
                        .putFloat("lastLon", (float) RecordService.lon).apply();
            }
        } else if (rec) {
            gpsText.setText("GPS: 正在搜星…");
            gpsText.setTextColor(Ui.WARN);
        } else if (selfHas) {
            gpsText.setText(String.format(Locale.CHINA, "GPS "+quality(selfAcc)+" ±%.0f m", selfAcc));
            gpsText.setTextColor(Ui.ACCENT);
        } else {
            gpsText.setText("GPS: 未激活");
            gpsText.setTextColor(Ui.SUB);
        }

        for (TextView b : recButtons) {
            if (rec) {
                b.setText("■ 结束");
                b.setTextColor(0xFFFFFFFF);
                b.setBackground(Ui.round(0xFFE5484D, dp(28)));
            } else {
                b.setText("▶ 开始");
                b.setTextColor(0xFF0B0F14);
                b.setBackground(Ui.round(0xFFFFFFFF, dp(28)));
            }
        }

        if(tab==TAB_SET && !OfflineService.running && !scanning && !OfflineTiles.clearing
                && sp.getBoolean("tilesDirty",false) && !scanFailed) refreshOfflineStats();
        if (tab == TAB_OFF) {
            if(!OfflineService.running && !scanning && !OfflineTiles.clearing && !scanFailed
                    && sp.getBoolean("tilesDirty",false)) refreshOfflineStats();
            refreshOfflineProgress();
        }
        if (tab == TAB_MAP) {
            double sLat = 0, sLon = 0;
            float sAcc = 0f;
            if (rec && RecordService.lat != 0) {
                sLat = RecordService.lat;
                sLon = RecordService.lon;
                sAcc = RecordService.acc;
            } else if (selfHas) {
                sLat = selfLat;
                sLon = selfLon;
                sAcc = selfAcc;
            }
            if (sLat != 0) {
                map.setSelf(sLat, sLon, sAcc);
            }
            if (rec) {
                map.setPoints(RecordService.recentPoints());
                map.setStops(RecordService.liveStopMarks());   // 录制中停一次就在地图上标一个
                if (map.isFollow() && sLat != 0) {
                    map.setCenter(sLat, sLon);
                }
            } else if (!mapLoadedTrip) {
                mapLoadedTrip = true;
                if (selfHas) {
                    map.setCenterNow(selfLat, selfLon);
                    if(map!=null) map.setFollow(true);
                } else {
                    final int request=++mapRequest;
                    new Thread(()->{
                        List<Trip> trips=db.listTrips();
                        if(trips.isEmpty()) return;
                        long tid=trips.get(0).id;
                        String mode=db.getPlace(tid).mode;
                        TrackStats st=TrackStats.compute(db.getPoints(tid),0,mode);
                        List<StopMark> marks=db.marks(tid,mode);
                        runOnUiThread(()->{
                            if(isDestroyed() || request!=mapRequest || selfHas || RecordService.running) return;
                            map.setPoints(st.points);
                            map.setStops(marks);
                            map.fitBounds();
                        });
                    },"map-preview").start();
                }
            }
        }
    }

    private void confirmClear() {
        if(RecordService.running){
            Toast.makeText(this,"请先结束录制",Toast.LENGTH_SHORT).show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("清除全部行程")
                .setMessage("将删除本机保存的所有行程与轨迹点，不可恢复。确定继续？")
                .setNegativeButton("取消", null)
                .setPositiveButton("清除", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        new Thread(()->{
                            getWritableDbClear();
                            runOnUiThread(()->{
                                if(isDestroyed()) return;
                                Toast.makeText(MainActivity.this,"已清除",Toast.LENGTH_SHORT).show();
                                mapLoadedTrip=false;
                                if(map!=null){map.setPoints(new ArrayList<TrackPoint>());map.setStops(null);}
                                refreshSummary();
                                update();
                            });
                        },"clear-trips").start();
                    }
                }).show();
    }

    private void getWritableDbClear() {
        for (Trip t : db.listTrips()) {
            db.deleteTrip(t.id);
        }
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(refresh);
        if(planning!=null) planning.interrupt();
        try {
            if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)!=0) unregisterReceiver(fixReceiver);
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }
}







