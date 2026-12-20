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
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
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
static double gapMeters;             // 断档期间"没记上"的路程合计（米），给界面提示用
static int dupCount;                 // 重复投递被丢弃的定位数
static int badAccCount;              // 精度太差被丢弃的定位数
static int speedFixCount;            // 速度坏值被纠正的帧数
    private final TrackStats.PeakWindow peak = new TrackStats.PeakWindow();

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
    // 定位回调必须跑在自己的线程上：主线程一画地图、一读写数据库就卡住，
    // LocationManager 只会把排队期间的最新一帧投过来，其余帧直接丢，
    // 表现就是"中途莫名其妙少一段"。放到独立 looper 后主线程再卡也不影响采样。
    private HandlerThread locThread;
    private Handler locHandler;

    private final ArrayList<TrackPoint> all = new ArrayList<>();
    private final ArrayList<TrackPoint> pending = new ArrayList<>();
    private TrackPoint lastAccepted;
    private int jumpCount;
    private int driftCount;
    private long lowSpeedSince;            // 已弃用，保留字段避免老引用报错
    private double winLat, winLon;         // 停站判定窗口的起点位置
    private long winTs;                    // 窗口起点时刻
    private long stopEvtId;              // 当前这次停站对应的库记录，发车时回填出发时刻
    private long lastClosedStopId;       // 刚收口的那条停站，用来判断"是同一站又停了"还是"新停一站"
    private long lastClosedTs;
    private double lastClosedLat, lastClosedLon;
    private long depCandidateTs;         // 停站期间第一次走出 80 米的时刻，收口时当发车时刻用
    private long depFarTs;               // 第一次跑到"停站点 280 米以外"的时刻（连续满一定时间才算发车）
    private boolean stopAtStation;       // 这一站是在车站里停的（站台上能走很远，兜底门槛要更宽）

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
    /** 出行方式：train / car / plane。汽车红绿灯多、停得短，停站判定的窗口要短一些；飞机不判停站 */
    private String mode = "train";
    /** 飞机档：巡航 800–900 km/h，判假上限要抬到 1100；停站判定整套关掉 */
    private boolean stopOn = true;
    private boolean stationLibOn = true;
    private long stopWinMs = 90000L;
    private double stopOutM = 80.0;
    private double stopOutVM = 25.0;

    /** GPS 报的速度：1.3 km/h 以下当静止噪声抹平，其余原样留着，绝不因为"钉点"而清零 */
    private static float speedOf(Location l) {
        if (!l.hasSpeed()) {
            return 0f;
        }
        float v = l.getSpeed();
        return v < 0.35f ? 0f : v;
    }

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

    /**
     * 最近 12 秒的位移折算速度（km/h）。
     * 手机 GPS 在 8 km/h 以下基本报 0，只有位移才看得出"在慢慢动"：
     * 5 km/h 走 12 秒 = 17 米，±5 米噪声摊薄后能分辨；真停车 12 秒挪不出几米，读数仍是 0。
     */
    private float slideKmh(long nowTs) {
        synchronized (LOCK) {
            int n0 = recent.size();
            if (n0 < 4) {
                return 0f;
            }
            int from = n0 - 1;
            for (int k = n0 - 1; k >= 0; k--) {
                if (nowTs - recent.get(k).ts > 12000L) {
                    break;
                }
                from = k;
            }
            if (n0 - from < 4) {
                return 0f;
            }
            TrackPoint a = recent.get(from);
            TrackPoint b = recent.get(n0 - 1);
            long span = b.ts - a.ts;
            if (span < 8000L) {
                return 0f;
            }
            double d = Geo.distance(a.lat, a.lon, b.lat, b.lon);
            return (float) (d / (span / 1000.0) * 3.6);
        }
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
            if(storageError) stateText="存储失败，正在重试";
            if(wakeLock!=null && !wakeLock.isHeld()) wakeLock.acquire(12*60*60*1000L);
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
            if(running) return START_STICKY;
            long resumeId=intent.getLongExtra("resumeId",-1);
            if(resumeId>0 && resumeId==getSharedPreferences("tt",0).getLong("activeTrip",-1))
                restoring=db.getTrip(resumeId);
            startRecording();
            return START_STICKY;
        }
        // Only a system sticky restart may resume an interrupted recording.
        if(running) return START_STICKY;
        if(intent==null) {
            long id=getSharedPreferences("tt",0).getLong("activeTrip",-1);
            Trip prior=id>0 ? db.getTrip(id):null;
            if(prior!=null && prior.endTs<=System.currentTimeMillis() && System.currentTimeMillis()-prior.endTs<30*60*1000L) {
                restoring=prior;
                startRecording();
                return running ? START_STICKY : START_NOT_STICKY;
            }
        }
        stopSelf();
        return START_NOT_STICKY;
    }

    private Trip restoring;
    private int priorCount;
    static volatile boolean storageError;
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
            capKmh = 400;
            mode = getSharedPreferences("tt", 0).getString("mode", "train");
            if(restoring!=null) mode=getSharedPreferences("tt",0).getString("activeMode",mode);
            stationLibOn = getSharedPreferences("tt", 0).getBoolean("stationLib", true);
            if ("plane".equals(mode)) {
                capKmh = Math.max(1100, capKmh);   // 客机巡航 800–900 km/h，按车的 400 会把整段判成漂移
            }
        } catch (Throwable ignored) {
        }
        if ("car".equals(mode)) {
            stopOn = true;
            stopWinMs = 30000L;      // 汽车：红灯普遍 20–60 秒，30 秒不动就记一次停
            stopOutM = 60.0;
            stopOutVM = 20.0;
        } else if ("plane".equals(mode)) {
            // 飞机：巡航、滑行、空中等待都不该被记成"停站"，停站判定整套关掉（窗口设成永不触发）
            stopOn = false;
            stopWinMs = Long.MAX_VALUE / 4;
            stopOutM = 60.0;
            stopOutVM = 20.0;
        } else {
            stopOn = true;
            stopWinMs = 90000L;
            stopOutM = 80.0;
            stopOutVM = 25.0;
        }
        startTs = System.currentTimeMillis();
        String name = "行程 " + new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(new Date(startTs));
        tripId = restoring==null ? db.createTrip(name) : restoring.id;
        if(tripId<=0) { stateText="无法保存行程";stopSelf();return; }
        android.content.SharedPreferences.Editor meta=getSharedPreferences("tt",0).edit();
        if(restoring==null) {
            db.setPlace(tripId,mode,null,null);
            String version="未知";
            try {version=getPackageManager().getPackageInfo(getPackageName(),0).versionName;}
            catch(android.content.pm.PackageManager.NameNotFoundException ignored){}
            meta.putString("origin."+tripId,version+","+mode);
        }
        meta.putLong("activeTrip",tripId).putString("activeMode",mode).apply();
        all.clear();
        pending.clear();
        lastAccepted = null;
        priorCount=0;
        pointCount = 0;
        distM = 0;
        maxKmh = 0;
        speedKmh = 0;
        gapSegs = 0;
        gapMeters = 0;
        driftCount = 0;
        dupCount = 0;
        badAccCount = 0;
        speedFixCount = 0;
        peak.clear();
        lastSpeedKmh = 0;
        stopCount = 0;
        stopStartTs = 0;
        stopEvtId = 0;
        lastClosedStopId = 0;
        lastClosedTs = 0;
        depCandidateTs = 0;
        depFarTs = 0;
        curMark = null;
        synchronized (LOCK) {
            liveStops.clear();
        }
        lowSpeedSince = 0;
        winTs = 0;
        winLat = 0;
        winLon = 0;
        lastStopName = "";
        stopAtStation = false;
        lastFixTs = 0;
        lat=lon=0;
        storageError=false;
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
        if(restoring!=null) {
            startTs=restoring.startTs;
            distM=restoring.distance;
            maxKmh=restoring.maxSpeed*3.6f;
            pointCount=priorCount=restoring.pointCount;
            List<StopRow> previousStops=db.listStops(tripId);
            stopCount=stopOn ? previousStops.size():0;
            if(stopCount>0) {
                StopRow last=previousStops.get(stopCount-1);
                if(last.depTs<=0) db.closeStop(last.id,Math.max(last.arrTs,restoring.endTs));
            }
            lastAccepted=db.lastFix(tripId);
            gapSegs=1;
            restoring=null;
        }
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

        if (locThread == null) {
            locThread = new HandlerThread("tt-loc");
            locThread.start();
            locHandler = new Handler(locThread.getLooper());
        }
        final Looper locLooper = locHandler.getLooper();
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, locLooper);
        } catch (Exception ignored) {
        }
        try {
            lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 2000L, 0f, listener, locLooper);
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
        // 悬浮小表：设置里开着、系统给了"显示在其他应用上层"，录制中就一直挂着
        FloatingSpeed.showIfEnabled(this);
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
                peak.clear();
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
        if (ts <= 0) {
            ts = now;                   // 极少数厂商会返回 0，只能退回系统时间
        }
        // 时间戳不再改写。以前迟到/重复的点会被强行改成"上一帧 + 200ms"，
        // 结果是攒在系统里的几十帧定位被压进零点几秒：位置还在走、时间轴却被吃掉十几分钟，
        // 最高速也被刷成三四百。迟到的点就按它真实时刻入库；时间不前进的重复帧直接丢。
        if (lastAccepted != null && ts <= lastAccepted.ts) {
            dupCount++;
            return;
        }
        double rawLat = location.getLatitude();
        double rawLon = location.getLongitude();
        // 静止吸附：GPS 停着不动也会来回飘十几米，不钉住蓝点就一直抽、轨迹在原地画一团。
        // 判据：最近 8 点本来就挤在 25 米内（说明在原地抖），且新点自己也落在质心 30 米内。
        // 新点一离开圈子就说明真的开动了，立刻按真实位置记，绝不把移动拉回去。
        boolean parked = false;
        // 只有"真的没动"才钉住：GPS 自己报的速度低于 1.2 m/s（≈4.3 km/h）才算疑似静止。
        // 以前门槛是 12 km/h，列车低速出站、慢慢溜车都被钉死并顺手把速度写成 0，
        // 所以仪表盘上 8 km/h 以下永远显示 0。
        boolean movingFast = location.hasSpeed() && location.getSpeed() > 1.2f;
        // 手机 GPS 在 8 km/h 以下基本报 0（多普勒分辨率不够），只看它就会把"在慢慢溜"当成"停着不动"，
        // 钉点 + 速度写 0，仪表盘全是 0。所以再用最近 12 秒的位移说一句话：位移说在动，就不钉。
        float slide = slideKmh(ts);
        if (slide > 3.0f) {
            movingFast = true;
        }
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
                    if (rad < 12.0 && (off < 18.0 || stale)) {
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
                speedOf(location),
                location.hasBearing() ? location.getBearing() : 0f,
                accuracy,
                false);
        // GPS 报 0 但位移说在走：低速段（1–8 km/h）用位移折算补上，别在仪表盘上显示成"停着"
        if (p.speed * 3.6f < 1.5f && slide >= 2.0f) {
            p.speed = Math.min(slide, 12f) / 3.6f;
        }

        synchronized (LOCK) {
            if (lastAccepted != null) {
                long dt = p.ts - lastAccepted.ts;
                if (dt < 350L) {
                    android.util.Log.w("TT", "drop dt " + dt);
                    return;
                }
                double d = Geo.distance(lastAccepted.lat, lastAccepted.lon, p.lat, p.lon);
                // 位移速度超过物理可能就算跳点：火车、汽车 500 km/h 已经离谱；飞机巡航 250 米/秒必须放行
                double jumpLimit = "plane".equals(mode) ? 330.0 : 139.0;
                if (d / (dt / 1000.0) > jumpLimit) {
                    jumpCount++;
                    if (jumpCount < 3) {
                        android.util.Log.w("TT", "drop jump d=" + (int) d);
                        return;             // 跳点丢弃（任意时间间隔，>500km/h 均不合理）
                    }
                    jumpCount = 0;          // 连续跳点：认为位置已经切换，重设起点不计距离
                    gapSegs++;
                    gapMeters += d;
                    p.gap=true;
                    smooth.clear();
                    peak.clear();
                    lastAccepted = p;
                    all.add(p);
                    pending.add(p);
                    pointCount = priorCount+all.size();
                    if(pending.size()>=3) flush();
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
                // 飞机档不套这条：巡航 850 是从 0 爬过来的话要爬一分钟，中途还会被当成"凭空高速"丢掉。
                boolean planeMode = "plane".equals(mode);
                double dvMax = Math.max(25.0, 15.0 * dtS0);
                if (!planeMode && lastSpeedKmh > 1.0 && Math.abs(gpsKmh - lastSpeedKmh) > dvMax) {
                    speedFixCount++;
                    // 每帧最多改 15 km/h 每秒的量：5 Hz 采样时就是 3 km/h 一格。
                    // 原来固定 20 一格，在 0.2 秒一帧的缓冲点里等于每秒允许 100 km/h 的跳变，
                    // 收尾那串 402→262 的"刹车阶梯"就是这么来的。
                    double step = Math.max(2.0, 15.0 * dtS0);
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
                // 飞机按 900 打底（一秒 250 米），否则起飞后的头几帧会被当成瞬移，整段只剩虚线
                double allowed = planeMode
                        ? TrackStats.flightAllowance(accuracy, ref, dtS0)
                        : Math.max(3.0 * accuracy, ref / 3.6 * dtS0 * 2.5 + 30.0);
                boolean overCap = rawKmh > capKmh * 1.05 && rawKmh > ref * 1.6;
                boolean absurd = planeMode
                        ? (rawKmh > 1150.0 && ref < 400.0)      // 飞机：低于 400 参考速度却冒出 1150 以上才算凭空
                        : (rawKmh > 250.0 && ref < 150.0);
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
                    pointCount = priorCount+all.size();
                    // 连续三点都落在同一个新位置附近（精度还行）= 人真的到这儿了，只是中间没定位。
                    // 这时重置锚点接着记，但这一跨记为一段断档，不计距离、不刷最高速。
                    if (driftCount >= 3 && p.acc > 0 && p.acc < 60f) {
                        driftCount = 0;
                        gapSegs++;
                        gapMeters += Geo.distance(lastAccepted.lat, lastAccepted.lon, p.lat, p.lon);
                        p.gap=true;
                        smooth.clear();
                        peak.clear();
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
                    if(pending.size()>=3) flush();
                    return;
                }
                driftCount = 0;
                if (dt > 5000L) {
                    peak.clear();
                    smInit=false;
                    gapSegs++;
                    gapMeters += d;
                    // 断档十几分钟、回来还在原地：这段时间肯定停着，只是没点。
                    // 补一条停站，否则回看时这一段是空白，用户以为车一直在开（这趟 02:49–03:03 就是这样）。
                    if (stopOn && dt >= 180000L && stopStartTs == 0
                            && Geo.distance(lastAccepted.lat, lastAccepted.lon, p.lat, p.lon) < 400.0) {
                        stopDuringGap(lastAccepted.ts, p);
                    }
                }
            }
            lastAccepted = p;
            all.add(p);
            pending.add(p);
            pointCount = priorCount+all.size();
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
                    p.speed, p.bearing, p.acc, p.interp);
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
                if (dtS<=180 && sd > 0.5 && sd < allowSd) {
                    distM += sd;
                }
            }
            smooth.clear();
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
            maxKmh=Math.max(maxKmh,Math.min("plane".equals(mode)?1150f:350f,peak.add(p.ts,sm)));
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
            // 锚点必须是"当前这块地方"：没在停站时，离锚点 300 米开外就说明这个锚点已经过期
            // （第一个点是基站/网络粗定位、断档十几分钟后在别处醒来、单点跳变），必须把窗口挪到
            // 这一点。否则后面的停站判定全拿一条几公里外的旧锚点在算，会凭空冒出"发车"、
            // 还会把到站时刻和发车时刻算错。
            if (stopStartTs == 0 && winD > 300.0) {
                winLat = p.lat;
                winLon = p.lon;
                winTs = nowMs;
                winD = 0;
            }
            // 走出 80 米不再等于发车：人下车在站台上走动就能走出这个距离（武昌那趟就是这么被记成
            // "停两次"的）。火车发车一定伴随速度上来，人步行只有 4–6 km/h，所以：
            //   走出 1.8 倍（火车 144 m / 汽车 108 m）且速度 >12 km/h 才算开走；
            //   速度一直上不来时（怠速 7–10 km/h 慢慢爬），要待在 3.5 倍以外满 5 分钟才兜底收口。
            if (stopStartTs != 0) {
                if (winD < stopOutM * 0.9) {
                    depCandidateTs = 0;      // 又走回站里了：刚才那次出圈不算发车，重新计
                    depFarTs = 0;
                } else if (depCandidateTs == 0 && winD > stopOutM) {
                    depCandidateTs = nowMs;  // 这一刻最接近真正的发车时刻，收口时用它
                }
                // 大站从车厢走到站房、走到站台尽头动辄三四百米，所以"跑到 280 米以外"本身
                // 不能算发车——要连续待在 280 米以外满一段时间才算（真发车早被上面的速度门槛收走，
                // 这条只是给"怠速 7–10 km/h 慢慢爬出站"留的兜底，不用抢快）。走回来就重新计时。
                // 站台上能逛很久，所以车站里的站给到 10 分钟；线路中间停的只给 5 分钟。
                if (winD > stopOutM * 3.5) {
                    if (depFarTs == 0) {
                        depFarTs = nowMs;
                        android.util.Log.d("TT", "far gate start winD=" + (int) winD
                                + " station=" + stopAtStation);
                    }
                } else if (winD < stopOutM * 3.15) {     // 0.9 滞后：在 280 米边上蹭一下不算重新计时
                    depFarTs = 0;
                }
            }
            long farGateMs = debugMode ? 30000L : (stopAtStation ? 600000L : 300000L);
            boolean leftStation = (winD > stopOutM * 1.8 && sm > 12f)
                    || (depFarTs > 0 && nowMs - depFarTs >= farGateMs)
                    || (sm > 15f && winD > stopOutVM);
            if (leftStation) {
                android.util.Log.d("TT", "close stop winD=" + (int) winD + " sm=" + (int) sm
                        + " cand=" + depCandidateTs + " far=" + depFarTs + " now=" + nowMs);
                long depTs = depCandidateTs > 0 ? depCandidateTs : nowMs;   // 发车时刻取"刚走出 80 米"那一刻
                depCandidateTs = 0;
                depFarTs = 0;
                if (stopEvtId > 0) {                 // 开动了：补上发车时刻
                    try {
                        db.closeStop(stopEvtId, depTs);
                        lastClosedStopId = stopEvtId;
                        lastClosedTs = depTs;
                        lastClosedLat = lastStopLat;
                        lastClosedLon = lastStopLon;
                    } catch (Throwable ignored) {
                    }
                    stopEvtId = 0;
                }
                if (curMark != null && curMark.ongoing()) {
                    curMark.depTs = depTs;           // 地图上的这个点同时收口
                    curMark = null;
                }
                stopStartTs = 0;
                winLat = p.lat;
                winLon = p.lon;
                winTs = nowMs;
            } else if (stopStartTs == 0 && nowMs - winTs >= (debugMode ? 20000L : stopWinMs)) {
                // 十分钟内、还在原地：GPS 抖一下把停站"关"了又"开"，不该多记一站
                // （这趟武昌就到站后被 20 秒的断档劈成了两条，列表里看着像停了两次）
                if (lastClosedStopId > 0 && nowMs - lastClosedTs <= 600000L
                        && Geo.distance(lastClosedLat, lastClosedLon, p.lat, p.lon) < 400.0) {
                    try {
                        db.reopenStop(lastClosedStopId);
                    } catch (Throwable ignored) {
                    }
                    stopEvtId = lastClosedStopId;
                    lastClosedStopId = 0;
                    stopStartTs = winTs;
                    depCandidateTs = 0;                  // 接回原记录：发车候选顺着这一刻重新算
                    depFarTs = 0;
                    synchronized (LOCK) {
                        if (!liveStops.isEmpty()) {
                            StopMark m = liveStops.get(liveStops.size() - 1);
                            m.depTs = 0;
                            curMark = m;
                        }
                    }
                    return;
                }
                stopStartTs = winTs;                 // 这一站从窗口起点就开始停了
                stopCount++;
                depCandidateTs = 0;                  // 新的这一站，发车候选从零开始算
                depFarTs = 0;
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
                        // 火车按 1 公里认站：站台到站房经常有几百米，350 米会白丢名字（这趟麻城就没认上）
                        String lib = StationLib.nearest(this, p.lat, p.lon,
                                "train".equals(mode) ? 1000.0 : StationLib.RADIUS);
                        if (lib != null) {
                            nm = lib;
                        }
                    } catch (Throwable ignored) {
                    }
                }
                lastStopName = nm == null ? "" : nm;
                stopAtStation = lastStopName.length() > 0;   // 认得出站名 = 在车站里停，站台上走动要宽容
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

        // Save the first fix immediately and checkpoint subsequent batches.
        if (pointCount==1 || pending.size() >= 3) {
            flush();
        }
    }

    /** 结束录制时补记的终点停站：到站时刻取最后一段静止的起点，发车时刻就是结束时刻 */
    private void terminalStop(long arrTs, TrackPoint last) {
        if (last.ts - arrTs < 8000L) {
            return;
        }
        String nm = "";
        try {
            nm = db.getStopName(last.lat, last.lon);
        } catch (Throwable ignored) {
        }
        if ((nm == null || nm.trim().length() == 0) && stationLibOn) {
            try {
                String lib = StationLib.nearest(this, last.lat, last.lon,
                        "train".equals(mode) ? 1000.0 : StationLib.RADIUS);
                if (lib != null) {
                    nm = lib;
                }
            } catch (Throwable ignored) {
            }
        }
        if (nm == null) {
            nm = "";
        }
        long sid = 0;
        try {
            long id = db.addStop(tripId, arrTs, last.lat, last.lon, nm);
            db.closeStop(id, last.ts);
            sid = id;
        } catch (Throwable ignored) {
        }
        android.util.Log.d("TT", "terminal stop id=" + sid + " trip=" + tripId + " name=" + nm);
        stopCount++;
        lastStopName = nm;
        lastStopLat = last.lat;
        lastStopLon = last.lon;
        StopMark lm = new StopMark();
        lm.lat = last.lat;
        lm.lon = last.lon;
        lm.arrTs = arrTs;
        lm.depTs = last.ts;
        lm.index = stopCount;
        lm.name = nm;
        lm.kind = StopMark.KIND_STATION;
        synchronized (LOCK) {
            liveStops.add(lm);
        }
    }

    /** 断档期间原地不动的补记：时间范围取断档首尾，位置取回来那一点 */
    private void stopDuringGap(long arrTs, TrackPoint p) {
        long depTs = p.ts;
        if (depTs - arrTs < 120000L) {
            return;
        }
        String nm = "";
        try {
            nm = db.getStopName(p.lat, p.lon);
        } catch (Throwable ignored) {
        }
        if ((nm == null || nm.trim().length() == 0) && stationLibOn) {
            try {
                String lib = StationLib.nearest(this, p.lat, p.lon,
                        "train".equals(mode) ? 1000.0 : StationLib.RADIUS);
                if (lib != null) {
                    nm = lib;
                }
            } catch (Throwable ignored) {
            }
        }
        if (nm == null) {
            nm = "";
        }
        stopCount++;
        lastStopLat = p.lat;
        lastStopLon = p.lon;
        lastStopName = nm;
        long id = 0;
        try {
            id = db.addStop(tripId, arrTs, p.lat, p.lon, nm);
        } catch (Throwable ignored) {
        }
        // 这条停站先不急着收口：醒来后车可能还在站里，交给正常的"走出 80 米才算发车"去收，
        // 否则会和下一帧的停站判定各记一条，列表里又多一行。
        stopEvtId = id;
        stopStartTs = arrTs;
        StopMark lm = new StopMark();
        lm.lat = p.lat;
        lm.lon = p.lon;
        lm.arrTs = arrTs;
        lm.depTs = 0;
        lm.index = stopCount;
        lm.name = nm;
        lm.kind = StopMark.KIND_STATION;          // 断档里原地不动，火车只能是在站里
        curMark = lm;
        synchronized (LOCK) {
            liveStops.add(lm);
        }
        // 站点窗口从"回来这一点"重新起算
        winLat = p.lat;
        winLon = p.lon;
        winTs = System.currentTimeMillis();
    }

    private void flush() {
        synchronized (LOCK) {
            if (pending.isEmpty()) {
                return;
            }
            try {
                db.addPoints(tripId,pending,distM,maxKmh/3.6f);
                storageError=false;
                pending.clear();
            } catch(android.database.sqlite.SQLiteException e) {
                storageError=true;
                stateText="存储失败，正在重试";
                android.util.Log.e("TT","checkpoint failed",e);
            }
        }
    }

    private void stopRecording() {
        if (running) {
            getSharedPreferences("tt",0).edit().remove("activeTrip").apply();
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
            // 先让定位线程把排队的回调跑完再退出，然后统一落库，收尾那几个点不会丢
            if (locThread != null) {
                locThread.quitSafely();
                try {
                    locThread.join(400);
                } catch (Throwable ignored) {
                }
                locThread = null;
                locHandler = null;
            }
            flush();
            List<TrackPoint> snapshot;
            synchronized (LOCK) {
                snapshot = new ArrayList<>(all);
            }
            if (priorCount>0) {
                snapshot=db.getPoints(tripId);
                if(storageError) snapshot.addAll(pending);
            }
            TrackStats st = TrackStats.compute(snapshot, 5 * 60 * 1000L, mode);
            long endTs = snapshot.isEmpty() ? System.currentTimeMillis()
                    : snapshot.get(snapshot.size() - 1).ts;
            // 终点站几乎永远记不上：车到站停稳、人马上点结束，静止时长够不到 90 秒的判定窗口，
            // 回看时最后一站是空的（岳阳→长沙那趟就是这样，长沙停稳 32 秒、记 0 站）。
            // 收尾时补判一次：从最后一点往回走，找出"最后一段原地不动"是从哪一刻开始的
            // （40 米半径内、最多回溯 2 分钟），停稳超过 8 秒就补一条。
            // 原来固定看"40 秒前那一点"，人停稳后十秒内点结束就补不上——正好是最常见的操作。
            if (stopEvtId == 0 && snapshot.size() > 1) {
                // all 里按"收到顺序"排，缓冲补点可能后到但时间戳更早，所以按时间戳理一遍再回溯
                ArrayList<TrackPoint> chrono = new ArrayList<>(snapshot);
                Collections.sort(chrono, new Comparator<TrackPoint>() {
                    @Override
                    public int compare(TrackPoint a, TrackPoint b) {
                        return Long.compare(a.ts, b.ts);
                    }
                });
                TrackPoint last = chrono.get(chrono.size() - 1);
                int i = chrono.size() - 1;
                long arrTs = last.ts;
                while (i > 0) {
                    TrackPoint q = chrono.get(i - 1);
                    if (last.ts - q.ts > 120000L) {
                        break;
                    }
                    if (Geo.distance(q.lat, q.lon, last.lat, last.lon) > 40.0) {
                        break;
                    }
                    arrTs = q.ts;
                    i--;
                }
                // 判据只看最后三段（约 5–6 秒）走了多远：车刚停稳时滤波还在把速度往下抹，
                // 末帧可能还挂着十几 km/h（实测 12），但位置已经不动了；而"减速进站中途按结束"
                // 的最后三段会走几十米，不会被误记成停站。
                int k = chrono.size() - 1;
                double tailM = k >= 2 ? Geo.distance(chrono.get(k - 2).lat, chrono.get(k - 2).lon,
                        last.lat, last.lon) : 0;
                long tailDt = k >= 2 ? last.ts - chrono.get(k - 2).ts : 0;
                double tailKmh = tailDt > 0 ? tailM / (tailDt / 1000.0) * 3.6 : 999;
                android.util.Log.d("TT", "terminal check static=" + (last.ts - arrTs)
                        + " tail=" + (int) tailKmh + " n=" + chrono.size());
                if (stopOn && last.ts - arrTs >= 8000L && tailKmh < 6.0) {
                    terminalStop(arrTs, last);
                }
            }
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
            if(storageError) {
                android.widget.Toast.makeText(this,"存储空间不足或写入失败，末尾部分定位未保存",android.widget.Toast.LENGTH_LONG).show();
            }
            if (tripId > 0 && !storageError) {
                db.updateTrip(tripId, endTs, st.distance, st.maxKmh / 3.6f, st.avgKmh / 3.6f,
                        st.points.size(), st.movingMs, stopOn ? (stopCount>0 ? stopCount:st.stopCount()) : 0);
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
                                // 火车先认离线车站库（1 公里内就是"阜阳站""武昌站"），认不出再查地名；
                                // 汽车、飞机不认火车站——那会把机场认成 XX 站，直接按位置查地名
                                String a = "train".equals(md)
                                        ? StationLib.nearest(RecordService.this, sLat, sLon, 1000.0) : null;
                                String b = "train".equals(md)
                                        ? StationLib.nearest(RecordService.this, eLat, eLon, 1000.0) : null;
                                if (a == null || a.length() == 0) {
                                    a = GeoName.lookup(sLat, sLon);
                                }
                                if (b == null || b.length() == 0) {
                                    b = GeoName.lookup(eLat, eLon);
                                }
                                db.setPlace(tid, null, a, b);
                            } catch (Throwable ignored) {
                            }
                        }
                    }, "tt-place").start();
                }
            }
            stateText = "已结束";
        }
        FloatingSpeed.hide();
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
            title = String.format(Locale.CHINA, "%s  ·  %s", Ui.kmhText(speedKmh), stateText);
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
        FloatingSpeed.hide();       // 服务被系统回收时也别留一个孤儿小窗
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
