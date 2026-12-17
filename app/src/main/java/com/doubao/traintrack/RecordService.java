package com.doubao.traintrack;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 前台记录服务：持续采样 GPS，写入数据库，并把实时数据暴露给界面
 */
public class RecordService extends Service {
    static final String ACTION_START = "com.doubao.traintrack.action.START";
    static final String ACTION_STOP = "com.doubao.traintrack.action.STOP";
    private static final String CHANNEL = "record";
    private static final int NOTIF_ID = 1001;

    private static final Object LOCK = new Object();
    private static final ArrayList<TrackPoint> recent = new ArrayList<>();

    static volatile boolean running;
    static long tripId = -1L;
    static long startTs;
    static float speedKmh;
    static double distM;
    static float maxKmh;
    static int pointCount;
    static int gapSegs;
static int dupCount;                 // 重复投递被丢弃的定位数
static int badAccCount;              // 精度太差被丢弃的定位数
static int speedFixCount;            // 速度坏值被纠正的帧数
static final float[] spRing = new float[4];
static int spRingIdx;
static double lastSpeedKmh;
    static int stopCount;
    static long stopStartTs;            // 0 = 正在跑；否则为本次停车开始的时刻
    static String lastStopName = "";
    static double lastStopLat, lastStopLon;
    static double lat, lon;
    static float acc;
    static long lastFixTs;
    static volatile int satsUsed;
    static volatile int satsVisible;
    static RecordService INSTANCE;
    static String stateText = "未开始";

    /** 地图要画的整条轨迹：从起点到现在，平滑过、不抽掉任何一段 */
    static List<TrackPoint> recentPoints() {
        RecordService s = INSTANCE;
        if (s == null) {
            return new ArrayList<>();
        }
        synchronized (LOCK) {
            return new ArrayList<>(s.smooth);
        }
    }

    static long elapsedMs() {
        synchronized (LOCK) {
            return running ? Math.max(0, System.currentTimeMillis() - startTs) : 0L;
        }
    }

    private LocationManager lm;
    private LocationListener listener;
    private GnssStatus.Callback gnssCallback;
    private TrackDb db;
    private PowerManager.WakeLock wakeLock;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private final ArrayList<TrackPoint> all = new ArrayList<>();
    private final ArrayList<TrackPoint> pending = new ArrayList<>();
    private TrackPoint lastAccepted;
    private int jumpCount;
    private int driftCount;
    private long lowSpeedSince;            // 已弃用，保留字段避免老引用报错
    private double winLat, winLon;         // 停站判定窗口的起点位置
    private long winTs;                    // 窗口起点时刻
    private long stopEvtId;              // 当前这次停站对应的库记录，发车时回填出发时刻

    /** 录制中已经发生的停站（地图上实时打点用） */
    static final ArrayList<StopMark> liveStops = new ArrayList<>();
    private StopMark curMark;

    static List<StopMark> liveStopMarks() {
        synchronized (LOCK) {
            return new ArrayList<>(liveStops);
        }
    }
    // 平滑轨迹：alpha-beta 滤波，专门压 GPS 十几米的横向抖动，轨迹不会画成一团锯齿。
    // smooth 保留从开始到结束的每一点，地图和里程都基于它；all 里保留原始点用于导出。
    private final ArrayList<TrackPoint> smooth = new ArrayList<>();
    // 停车时的钉点：一旦判定停住，位置就冻在这儿，GPS 再怎么飘都不动，直到真的开走
    private double pinLat, pinLon;
    private boolean pinSet;
    private long pinTs;
    private double smLat, smLon, vLat, vLon;
    private boolean smInit;
    private int capKmh = 350;
    private int tickCount;
    /** 出行方式：train / car。汽车红绿灯多、停得短，停站判定的窗口要短一些 */
    private String mode = "train";
    private boolean stationLibOn = true;
    private long stopWinMs = 90000L;
    private double stopOutM = 80.0;
    private double stopOutVM = 25.0;

    private static float median3(float a, float b, float c) {
        if (a > b) {
            float t = a;
            a = b;
            b = t;
        }
        if (b > c) {
            b = c;
        }
        return Math.max(a, b);
    }

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (!running) {
                return;
            }
            synchronized (LOCK) {
                if (lastFixTs > 0 && System.currentTimeMillis() - lastFixTs > 20000) {
                    stateText = "GPS 信号弱，正在等待定位";
                } else {
                    stateText = "正在记录";
                }
            }
            tickCount++;
            if (tickCount % 5 == 0) {
                updateNotification();
            }
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        INSTANCE = this;
        db = new TrackDb(this);
        createChannel();
        lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopRecording();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action)) {
            startRecording();
            return START_STICKY;
        }
        // 被系统重启但没有动作：直接结束，避免无意义常驻
        stopSelf();
        return START_NOT_STICKY;
    }

    private void startRecording() {
        if (running) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            stateText = "缺少定位权限";
            stopSelf();
            return;
        }
        try {
            // 表盘量程只是显示用，别让它决定"多快算假"：高铁/动车 300–350 km/h 必须照常记
            capKmh = Math.max(400, (int) getSharedPreferences("tt", 0).getFloat("gaugeMax", 350f));
            mode = getSharedPreferences("tt", 0).getString("mode", "train");
            stationLibOn = getSharedPreferences("tt", 0).getBoolean("stationLib", true);
        } catch (Throwable ignored) {
        }
        if ("car".equals(mode)) {
            stopWinMs = 30000L;      // 汽车：红灯普遍 20–60 秒，30 秒不动就记一次停
            stopOutM = 60.0;
            stopOutVM = 20.0;
        } else {
            stopWinMs = 90000L;
            stopOutM = 80.0;
            stopOutVM = 25.0;
        }
        startTs = System.currentTimeMillis();
        String name = "行程 " + new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(new Date(startTs));
        tripId = db.createTrip(name);
        all.clear();
        pending.clear();
        lastAccepted = null;
        pointCount = 0;
        distM = 0;
        maxKmh = 0;
        speedKmh = 0;
        gapSegs = 0;
        driftCount = 0;
        dupCount = 0;
        badAccCount = 0;
        speedFixCount = 0;
        spRingIdx = 0;
        lastSpeedKmh = 0;
        stopCount = 0;
        stopStartTs = 0;
        stopEvtId = 0;
        curMark = null;
        synchronized (LOCK) {
            liveStops.clear();
        }
        lowSpeedSince = 0;
        winTs = 0;
        winLat = 0;
        winLon = 0;
        lastStopName = "";
        lastFixTs = 0;
        synchronized (LOCK) {
            recent.clear();
            smooth.clear();
        }
        smInit = false;
        smLat = 0;
        smLon = 0;
        vLat = 0;
        vLon = 0;
        pinSet = false;
        pinTs = 0;
        running = true;
        stateText = "正在记录";

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "traintrack:record");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire(12 * 60 * 60 * 1000L);

        listener = new LocationListener() {
            @Override
            public void onLocationChanged(Location location) {
                onFix(location);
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

        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper());
        } catch (Exception ignored) {
        }
        try {
            lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 2000L, 0f, listener, Looper.getMainLooper());
        } catch (Exception ignored) {
        }
        // 被动定位（PASSIVE）不再订阅：它只是把别的 App（或我们自己的 GPS）刚拿到的
        // 同一个定位原样再投递一次，等于每秒给轨迹喂两帧同样的数据，
        // 点数、速度中值、停站判定全被重复样本放大一倍

        Notification n = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Throwable t) {
            android.util.Log.w("TT", "startForeground failed: " + t);
            try {
                startForeground(NOTIF_ID, n);
            } catch (Throwable ignored) {
            }
        }
        registerGnss(lm);
        handler.postDelayed(ticker, 1000);
    }

    private void registerGnss(LocationManager lm) {
        if (Build.VERSION.SDK_INT < 24) {
            return;
        }
        try {
            GnssStatus.Callback cb = new GnssStatus.Callback() {
                @Override
                public void onSatelliteStatusChanged(GnssStatus status) {
                    int vis = status.getSatelliteCount();
                    int used = 0;
                    for (int i = 0; i < vis; i++) {
                        if (status.usedInFix(i)) {
                            used++;
                        }
                    }
                    satsVisible = vis;
                    satsUsed = used;
                }
            };
            gnssCallback = cb;
            lm.registerGnssStatusCallback(cb, handler);
        } catch (Throwable ignored) {
        }
    }

    private boolean debugMode;

    void debugFix(double la, double lo, float kmh) {
        try {
            if (!debugMode) {
                debugMode = true;
                lastAccepted = null;
                // 进入注入模式：把真实定位留下的点和里程清掉，免得测试轨迹从真实位置起步
                synchronized (LOCK) {
                    recent.clear();
                    smooth.clear();
                }
                smInit = false;
                distM = 0;
                maxKmh = 0;
                gapSegs = 0;
                spRingIdx = 0;
                lastSpeedKmh = 0;
                dupCount = 0;
                badAccCount = 0;
                speedFixCount = 0;
            }
            Location l = new Location("debug");
            l.setLatitude(la);
            l.setLongitude(lo);
            l.setAccuracy(5f);
            l.setSpeed(kmh / 3.6f);
            l.setTime(System.currentTimeMillis());
            onFix(l);
        } catch (Throwable t) {
            android.util.Log.w("TT", "debugFix err " + t);
        }
    }

    private void onFix(Location location) {
        if (!running || location == null) {
            return;
        }
        if (debugMode && !"debug".equals(location.getProvider())) {
            return;                     // 测试注入模式下忽略真实定位
        }
        float accuracy = location.hasAccuracy() ? location.getAccuracy() : 50f;
        if (accuracy > 300f) {
            android.util.Log.w("TT", "drop acc " + accuracy);
            return;
        }
        long now = System.currentTimeMillis();
        // 同一个定位会被 GPS 和被动通道各投递一次（时间戳相同、坐标一模一样），
        // 只留第一条，否则点数、速度中值、停站判定全被重复样本污染
        if (lastAccepted != null && Math.abs(location.getTime() - lastAccepted.ts) < 800L) {
            double dupD = Geo.distance(lastAccepted.lat, lastAccepted.lon,
                    location.getLatitude(), location.getLongitude());
            if (dupD < 1.5) {
                dupCount++;
                return;
            }
        }
        // 精度 60 米以上的点不吃：城市峡谷里把位置拽出一百多米再拽回来的就是它们。
        // 只有连续 45 秒没有任何好点时才勉强收下，免得进隧道后整段空白。
        long sinceFix = lastFixTs == 0 ? Long.MAX_VALUE : now - lastFixTs;
        if (accuracy > 60f && sinceFix < 45000L) {
            badAccCount++;
            android.util.Log.w("TT", "drop bad acc " + accuracy);
            return;
        }
        long ts = location.getTime();
        if (ts <= 0 || Math.abs(now - ts) > 15000L) {
            ts = now;                   // 定位时间不可靠（缓存定位/设备时钟异常）时用系统时间
        }
        if (lastAccepted != null && ts <= lastAccepted.ts) {
            ts = lastAccepted.ts + 200L; // 保证时间严格递增
        }
        double rawLat = location.getLatitude();
        double rawLon = location.getLongitude();
        // 静止吸附：GPS 停着不动也会来回飘十几米，不钉住蓝点就一直抽、轨迹在原地画一团。
        // 判据：最近 8 点本来就挤在 25 米内（说明在原地抖），且新点自己也落在质心 30 米内。
        // 新点一离开圈子就说明真的开动了，立刻按真实位置记，绝不把移动拉回去。
        boolean parked = false;
        boolean movingFast = location.hasSpeed() && location.getSpeed() * 3.6f > 12f;
        if (!movingFast) {
            synchronized (LOCK) {
                int n0 = recent.size();
                int from = Math.max(0, n0 - 8);
                int cnt = n0 - from;
                if (cnt >= 5) {
                    double cLat = 0, cLon = 0;
                    for (int k = from; k < n0; k++) {
                        cLat += recent.get(k).lat;
                        cLon += recent.get(k).lon;
                    }
                    cLat /= cnt;
                    cLon /= cnt;
                    double rad = 0;
                    for (int k = from; k < n0; k++) {
                        rad = Math.max(rad, Geo.distance(cLat, cLon, recent.get(k).lat, recent.get(k).lon));
                    }
                    double off = Geo.distance(cLat, cLon, rawLat, rawLon);
                    // 钉点最多钉 60 秒：慢速溜车不会永远被冻在原地，超时就用新质心重新钉
                    boolean stale = pinSet && (System.currentTimeMillis() - pinTs) > 60000L;
                    if (rad < 25.0 && (off < 30.0 || stale)) {
                        // 钉死第一个质心，之后不管 GPS 往哪飘都回到这个点，轨迹长度一点不涨
                        if (!pinSet || stale) {
                            pinLat = cLat;
                            pinLon = cLon;
                            pinSet = true;
                            pinTs = System.currentTimeMillis();
                        }
                        parked = true;
                        rawLat = pinLat;
                        rawLon = pinLon;
                    }
                }
            }
        }
        if (!parked) {
            pinSet = false;             // 开走了，钉子拔掉
        }
        TrackPoint p = new TrackPoint(
                ts,
                rawLat,
                rawLon,
                location.hasAltitude() ? location.getAltitude() : 0d,
                parked ? 0f : (location.hasSpeed() ? location.getSpeed() : 0f),
                location.hasBearing() ? location.getBearing() : 0f,
                accuracy,
                false);

        synchronized (LOCK) {
            if (lastAccepted != null) {
                long dt = p.ts - lastAccepted.ts;
                if (dt <= 0) {
                    android.util.Log.w("TT", "drop dt " + dt);
                    return;
                }
                double d = Geo.distance(lastAccepted.lat, lastAccepted.lon, p.lat, p.lon);
                if (d / (dt / 1000.0) > 139.0) {
                    jumpCount++;
                    if (jumpCount < 3) {
                        android.util.Log.w("TT", "drop jump d=" + (int) d);
                        return;             // 跳点丢弃（任意时间间隔，>500km/h 均不合理）
                    }
                    jumpCount = 0;          // 连续跳点：认为位置已经切换，重设起点不计距离
                    gapSegs++;
                    lastAccepted = p;
                    all.add(p);
                    pending.add(p);
                    pointCount = all.size();
                    speedKmh = 0f;
                    lat = p.lat;
                    lon = p.lon;
                    acc = p.acc;
                    lastFixTs = System.currentTimeMillis();
                    smLat = p.lat;
                    smLon = p.lon;
                    vLat = 0;
                    vLon = 0;
                    smInit = true;
                    recent.add(p);
                    return;
                }
                jumpCount = 0;
                double dtS0 = dt / 1000.0;
                double posKmh = d / dtS0 * 3.6;
                if (p.speed <= 0.05f && dt > 0) {
                    p.speed = (float) (d / dtS0);
                }
                // GPS 自带速度必须和位移速度自洽：194 km/h 那一帧位置只挪了 18 米，
                // 说明是坏值，以位移为准，免得最高速被单帧毛刺顶穿
                double gpsKmh = p.speed * 3.6;
                if (posKmh > 2.0) {
                    double tol = Math.max(15.0, 0.25 * posKmh);
                    if (gpsKmh > posKmh * 1.6 && gpsKmh - posKmh > tol) {
                        speedFixCount++;
                        gpsKmh = posKmh;
                    }
                }
                // 限幅按"每秒"算，不按"每帧"算：进隧道断 40 秒再出来，速度该一次跳到 300 就不该被判假。
                // 15 km/h 每秒 ≈ 4.2 m/s²，比任何车都猛，高铁 0.6 m/s² 完全在框内。
                double dvMax = Math.max(40.0, 15.0 * dtS0);
                if (lastSpeedKmh > 1.0 && Math.abs(gpsKmh - lastSpeedKmh) > dvMax) {
                    speedFixCount++;
                    double step = Math.max(20.0, 7.5 * dtS0);
                    gpsKmh = Math.max(0.0, lastSpeedKmh + (gpsKmh > lastSpeedKmh ? step : -step));
                }
                lastSpeedKmh = gpsKmh;
                p.speed = (float) (gpsKmh / 3.6);
                // 定位漂移判据：算出来的速度超过车型上限，或位移明显超出"这一秒最多能走多远"，
                // 都是坐标跳变（城市峡谷、出隧道首定位）。这种点会把轨迹拉成横跨画面的斜线、
                // 把最高速刷成三四百，宁可断档也不要假轨迹。
                double rawKmh = posKmh;
                // 参考速度取"上次接受的速度"和"这一帧 GPS 报的速度"里大的那个：
                // 断档恢复时上次的速度可能已经被清成 0，只看它会把 300 km/h 当成瞬移。
                double ref = Math.max(Math.max(speedKmh, gpsKmh), 20.0);
                // 这一帧最多可能走多远：3 倍精度误差，或者参考车速的两倍半再加 30 米
                double allowed = Math.max(3.0 * accuracy, ref / 3.6 * dtS0 * 2.5 + 30.0);
                boolean overCap = rawKmh > capKmh * 1.05 && rawKmh > ref * 1.6;
                boolean absurd = rawKmh > 250.0 && ref < 150.0;
                boolean teleport = d > allowed && rawKmh > ref * 2.0;
                if (overCap || absurd || teleport) {
                    driftCount++;
                    android.util.Log.w("TT", "drop drift " + (int) rawKmh + " cap=" + capKmh);
                    // 点照样留在轨迹里（保证整条轨迹从开始到结束都完整），只标成推算点：
                    // 这段在地图上画虚线，距离和最高速都不算它。
                    p.interp = true;
                    p.speed = 0f;
                    all.add(p);
                    pending.add(p);
                    pointCount = all.size();
                    // 连续三点都落在同一个新位置附近（精度还行）= 人真的到这儿了，只是中间没定位。
                    // 这时重置锚点接着记，但这一跨记为一段断档，不计距离、不刷最高速。
                    if (driftCount >= 3 && p.acc > 0 && p.acc < 60f) {
                        driftCount = 0;
                        gapSegs++;
                        lastAccepted = p;
                        speedKmh = 0f;
                        lat = p.lat;
                        lon = p.lon;
                        acc = p.acc;
                        lastFixTs = System.currentTimeMillis();
                        // 位置已确认切换（断档/跳点重锚）：平滑器就地重置，
                        // 否则滤波会带着旧速度从几公里外慢慢爬过来，地图上就是一条横穿画面的斜线
                        smLat = p.lat;
                        smLon = p.lon;
                        vLat = 0;
                        vLon = 0;
                        smInit = true;
                        recent.add(p);
                        while (recent.size() > 400) {
                            recent.remove(0);
                        }
                    }
                    return;
                }
                driftCount = 0;
                if (dt > 5000L) {
                    gapSegs++;
                }
            }
            lastAccepted = p;
            all.add(p);
            pending.add(p);
            pointCount = all.size();
            acc = p.acc;
            lastFixTs = System.currentTimeMillis();
            // ---- 平滑轨迹（alpha-beta 滤波）：预测上一位置+速度，再用新点小步修正 ----
            long prevTs = smooth.isEmpty() ? p.ts - 1000L : smooth.get(smooth.size() - 1).ts;
            double dtS = Math.max(0.2, (p.ts - prevTs) / 1000.0);
            if (!smInit) {
                smLat = p.lat;
                smLon = p.lon;
                vLat = 0;
                vLon = 0;
                smInit = true;
            } else {
                double predLat = smLat + vLat * dtS;
                double predLon = smLon + vLon * dtS;
                double rLat = p.lat - predLat;
                double rLon = p.lon - predLon;
                double a = 0.55, b = 0.18;
                // 横向残差压到 1/5：GPS 左右飘十几米的时候，轨迹不再跟着左右摆，
                // 只保留沿行进方向的修正，所以线是顺的、里程也是实的
                double spd2 = Math.sqrt(vLat * vLat + vLon * vLon);
                if (spd2 > 1e-9) {
                    double ux = vLat / spd2, uy = vLon / spd2;
                    double al = rLat * ux + rLon * uy;
                    double pl = rLat - al * ux;
                    double pn = rLon - al * uy;
                    rLat = al * ux + 0.2 * pl;
                    rLon = al * uy + 0.2 * pn;
                }
                smLat = predLat + a * rLat;
                smLon = predLon + a * rLon;
                vLat += b * rLat / dtS;
                vLon += b * rLon / dtS;
                // 速度上限：不超过车型量程，防止被单个坏点带飞
                double vmaxDeg = (capKmh / 3.6) / 111000.0 * 1.3;
                double vmag = Math.sqrt(vLat * vLat + vLon * vLon);
                if (vmag > vmaxDeg && vmag > 0) {
                    vLat *= vmaxDeg / vmag;
                    vLon *= vmaxDeg / vmag;
                }
            }
            if (parked) {
                // 停着的时候平滑也跟着钉死，否则滤波会顺着旧速度继续往前爬，蓝点照样抽
                smLat = rawLat;
                smLon = rawLon;
                vLat = 0;
                vLon = 0;
                smInit = true;
            }
            TrackPoint sp = new TrackPoint(p.ts, smLat, smLon, p.alt,
                    parked ? 0f : p.speed, p.bearing, p.acc, p.interp);
            // 蓝点和镜头一律跟平滑点：原来跟原始点，等于每秒按噪声把整张图平移一次，
            // 看着就是"地图到处跳"，而画的线却是平滑的，两者还对不上
            lat = smLat;
            lon = smLon;
            // 里程按平滑点累加：不受抖动放大，也不会因单点跳变虚增
            if (!smooth.isEmpty()) {
                TrackPoint last = smooth.get(smooth.size() - 1);
                double sd = Geo.distance(last.lat, last.lon, smLat, smLon);
                // 这一帧理论上最多能走多远，超出就是还没滤干净的跳点，不计里程
                double allowSd = Math.max(30.0, Math.max(speedKmh, p.kmh()) / 3.6 * dtS * 2.0 + 25.0);
                if (sd > 0.5 && sd < allowSd) {
                    distM += sd;
                }
            }
            smooth.add(sp);
            recent.add(p);
            while (recent.size() > 400) {
                recent.remove(0);
            }
            // 速度取最近三点的中值：抗单点毛刺，最高速不再出现离谱值
            float sm = p.kmh();
            if (recent.size() >= 3) {
                sm = median3(recent.get(recent.size() - 3).kmh(),
                        recent.get(recent.size() - 2).kmh(), sm);
            }
            speedKmh = sm;
            // 最高速要"撑得住 4 秒"才算：取最近四帧里最小的那个当候选，
            // 单帧 194 那种毛刺、三帧的 160 漂移都进不了统计
            spRing[spRingIdx & 3] = sm;
            spRingIdx++;
            if (spRingIdx >= 4) {
                float mn = Math.min(Math.min(spRing[0], spRing[1]), Math.min(spRing[2], spRing[3]));
                if (mn > maxKmh) {
                    maxKmh = mn;
                }
            }
            // 停站判定按"位移窗口"来，不靠瞬时速度：
            // 90 秒内一直待在原地 80 米以内 = 停站（GPS 静止时速度会乱报，用位移最老实）；
            // 一旦走出 80 米就算发车。普速车 80 km/h 一秒 22 米，四秒就出圈，绝不会误判成停车。
            long nowMs = System.currentTimeMillis();
            if (winTs == 0) {
                winLat = p.lat;
                winLon = p.lon;
                winTs = nowMs;
            }
            double winD = Geo.distance(winLat, winLon, p.lat, p.lon);
            // 走出这一步就算发车（火车 80 米 / 汽车 60 米；车速上来了门槛再收窄）
            if (winD > stopOutM || (sm > 15f && winD > stopOutVM)) {
                if (stopEvtId > 0) {                 // 开动了：补上发车时刻
                    try {
                        db.closeStop(stopEvtId, nowMs);
                    } catch (Throwable ignored) {
                    }
                    stopEvtId = 0;
                }
                if (curMark != null && curMark.ongoing()) {
                    curMark.depTs = nowMs;           // 地图上的这个点同时收口
                    curMark = null;
                }
                stopStartTs = 0;
                winLat = p.lat;
                winLon = p.lon;
                winTs = nowMs;
            } else if (stopStartTs == 0 && nowMs - winTs >= (debugMode ? 20000L : stopWinMs)) {
                stopStartTs = winTs;                 // 这一站从窗口起点就开始停了
                stopCount++;
                lastStopLat = p.lat;
                lastStopLon = p.lon;
                String nm = "";
                try {
                    nm = db.getStopName(p.lat, p.lon);
                } catch (Throwable ignored) {
                }
                // 本地车站库（3,493 个客运站、不联网）：停稳的这一刻就能给出「信阳站」
                if ((nm == null || nm.trim().length() == 0) && stationLibOn) {
                    try {
                        String lib = StationLib.nearest(this, p.lat, p.lon);
                        if (lib != null) {
                            nm = lib;
                        }
                    } catch (Throwable ignored) {
                    }
                }
                lastStopName = nm == null ? "" : nm;
                try {
                    stopEvtId = db.addStop(tripId, winTs, p.lat, p.lon, lastStopName);
                } catch (Throwable ignored) {
                }
                // 地图上马上打个点：选了火车就是车站（火车只会在站里停），汽车要看 800 米内有没有认过的站
                final StopMark lm = new StopMark();
                lm.lat = p.lat;
                lm.lon = p.lon;
                lm.arrTs = winTs;
                lm.depTs = 0;
                lm.index = stopCount;
                lm.name = lastStopName;
                boolean station = "train".equals(mode);
                if (!station) {
                    try {
                        station = db.nearbyStation(p.lat, p.lon) != null;
                    } catch (Throwable ignored) {
                    }
                    if (!station && stationLibOn) {
                        try {
                            station = StationLib.nearest(this, p.lat, p.lon) != null;
                        } catch (Throwable ignored) {
                        }
                    }
                }
                lm.kind = station ? StopMark.KIND_STATION : StopMark.KIND_PARK;
                curMark = lm;
                synchronized (LOCK) {
                    liveStops.add(lm);
                }
                // 停站自动起名：当场查一次位置地名写进记录，别让用户事后一个个敲
                if (lastStopName.length() == 0 && stopEvtId > 0) {
                    final long sid = stopEvtId;
                    final double sla = p.lat, slo = p.lon;
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                String auto = GeoName.lookup(sla, slo);
                                if (db.autoNameStop(sid, sla, slo, auto)) {
                                    lm.name = auto;      // 地图卡片上的名字跟着补上
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    }, "tt-stopname").start();
                }
            }
        }

        if (pending.size() >= 20) {
            flush();
        }
    }

    private void flush() {
        if (pending.isEmpty()) {
            return;
        }
        ArrayList<TrackPoint> copy = new ArrayList<>(pending);
        pending.clear();
        db.addPoints(tripId, copy);
    }

    private void stopRecording() {
        if (running) {
            running = false;
            handler.removeCallbacks(ticker);
            try {
                if (listener != null) {
                    lm.removeUpdates(listener);
                }
                if (gnssCallback != null && Build.VERSION.SDK_INT >= 24) {
                    lm.unregisterGnssStatusCallback(gnssCallback);
                    gnssCallback = null;
                }
            } catch (Exception ignored) {
            }
            flush();
            List<TrackPoint> snapshot;
            synchronized (LOCK) {
                snapshot = new ArrayList<>(all);
            }
            TrackStats st = TrackStats.compute(snapshot, 5 * 60 * 1000L);
            long endTs = snapshot.isEmpty() ? System.currentTimeMillis()
                    : snapshot.get(snapshot.size() - 1).ts;
            // 结束时还在停着的那一站，就以结束时刻当发车时刻闭合掉
            if (stopEvtId > 0) {
                try {
                    db.closeStop(stopEvtId, endTs);
                } catch (Throwable ignored) {
                }
                stopEvtId = 0;
            }
            if (curMark != null && curMark.ongoing()) {
                curMark.depTs = endTs;
            }
            if (tripId > 0) {
                db.updateTrip(tripId, endTs, st.distance, st.maxKmh / 3.6f, st.avgKmh / 3.6f,
                        st.points.size(), st.movingMs, st.stopCount());
                // 起终点地名放到后台查，别卡住"结束"这一步；查不到就留空，列表里不显示箭头
                final long tid = tripId;
                final String md = mode;
                final double sLat, sLon, eLat, eLon;
                if (st.points.isEmpty() && !snapshot.isEmpty()) {
                    sLat = snapshot.get(0).lat;
                    sLon = snapshot.get(0).lon;
                    eLat = snapshot.get(snapshot.size() - 1).lat;
                    eLon = snapshot.get(snapshot.size() - 1).lon;
                } else if (st.points.isEmpty()) {
                    sLat = sLon = eLat = eLon = 0;
                } else {
                    sLat = st.points.get(0).lat;
                    sLon = st.points.get(0).lon;
                    eLat = st.points.get(st.points.size() - 1).lat;
                    eLon = st.points.get(st.points.size() - 1).lon;
                }
                if (sLat != 0 || sLon != 0) {
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                String a = GeoName.lookup(sLat, sLon);
                                String b = GeoName.lookup(eLat, eLon);
                                db.setPlace(tid, md, a, b);
                            } catch (Throwable ignored) {
                            }
                        }
                    }, "tt-place").start();
                }
            }
            stateText = "已结束";
        }
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
        stopForeground(true);
        stopSelf();
    }

    private void updateNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTIF_ID, buildNotification());
        }
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = Build.VERSION.SDK_INT >= 23
                ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                : PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);

        String title;
        String text;
        synchronized (LOCK) {
            title = String.format(Locale.CHINA, "%.0f km/h  ·  %s", speedKmh, stateText);
            text = String.format(Locale.CHINA, "里程 %.2f km  ·  用时 %s",
                    distM / 1000.0, Ui.duration(elapsedMs()));
        }

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        b.setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pi);
        return b.build();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "轨迹记录", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        }
    }

    @Override
    public void onDestroy() {
        if (INSTANCE == this) {
            INSTANCE = null;
        }
        handler.removeCallbacks(ticker);
        if (running) {
            stopRecording();
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
