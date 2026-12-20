package com.doubao.traintrack;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 离线瓦片下载（前台服务，可后台/锁屏继续）。断点续传：已存在的瓦片直接跳过。
 */
public class OfflineService extends Service {
    static final String ACTION_START = "com.doubao.traintrack.offline.START";
    static final String ACTION_CANCEL = "com.doubao.traintrack.offline.CANCEL";
    private static final String CHANNEL = "offline";
    private static final int NOTIF_RUN = 1002;
    private static final int NOTIF_DONE = 1003;

    // 供界面读取的进度
    static volatile boolean running;
    static volatile boolean cancelled;
    static volatile int total;
    static volatile int done;
    static volatile int failed;
    static volatile long bytes;
    static volatile String label = "";
    static volatile String error;
    static volatile boolean finishedOk;

    private Handler handler;
    private PowerManager.WakeLock wakeLock;
    private volatile boolean cancelFlag, destroyed;
    private Thread planner;
    private final AtomicInteger doneI = new AtomicInteger();
    private final AtomicInteger failI = new AtomicInteger();
    private final java.util.concurrent.atomic.AtomicLong bytesI = new java.util.concurrent.atomic.AtomicLong();
    private int mode;
    private List<int[]> plan = new ArrayList<>();
    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (!running) {
                return;
            }
            done = doneI.get();
            failed = failI.get();
            bytes = bytesI.get();
            updateNotification();
            handler.postDelayed(this, 800);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        handler = new Handler(Looper.getMainLooper());
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_CANCEL.equals(action)) {
            cancelFlag = true;
            if(planner!=null) planner.interrupt();
            cancelled = true;
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action)) {
            begin(intent);
            return START_STICKY;
        }
        stopSelf();
        return START_NOT_STICKY;
    }

    private void begin(Intent in) {
        if (running) {
            return;
        }
        if(OfflineTiles.clearing) { stopSelf(); return; }
        OfflineTiles.invalidate(this);
        cancelFlag = false;
        cancelled = false;
        finishedOk = false;
        error = null;
        doneI.set(0);
        failI.set(0);
        bytesI.set(0);
        done = 0;
        failed = 0;
        bytes = 0;

        mode = in.getIntExtra("mode", TileLoader.MODE_VECTOR);
        label=in.getStringExtra("label");
        if(label==null) label="离线底图";
        total=0;
        running=true;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "traintrack:offline");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire(3 * 60 * 60 * 1000L);

        Notification n = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_RUN, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIF_RUN, n);
            }
        } catch (Throwable t) {
            android.util.Log.w("TT", "offline startForeground failed: " + t);
            try {
                startForeground(NOTIF_RUN, n);
            } catch (Throwable ignored) {
            }
        }
        handler.post(ticker);
        planner=new Thread(()->{
            int min=in.getIntExtra("zmin",8), max=in.getIntExtra("zmax",14);
            try {
                plan=in.getIntExtra("kind",0)==1 ?
                    OfflinePlan.path(min,max,in.getDoubleArrayExtra("pts"),in.getDoubleExtra("buffer",15000)) :
                    OfflinePlan.rect(min,max,in.getDoubleExtra("lat1",0),in.getDoubleExtra("lon1",0),
                            in.getDoubleExtra("lat2",0),in.getDoubleExtra("lon2",0));
                total=plan.size();
                if(!cancelFlag && total>0 && total<=400000){
                    runPlan();
                    return;
                }
                if(!cancelFlag) error=total==0 ? "范围内没有瓦片":"超过 40 万张，请缩小范围";
            } catch(RuntimeException e){error="下载范围计算失败";}
            handler.post(()->{if(!destroyed) finish(false);});
        },"tile-plan");
        planner.start();
    }

    private void runPlan() {
        final ExecutorService pool = Executors.newFixedThreadPool(6);
        final int n = plan.size();
        final int[] flat = new int[n * 3];
        for (int i = 0; i < n; i++) {
            int[] t = plan.get(i);
            flat[i * 3] = t[0];
            flat[i * 3 + 1] = t[1];
            flat[i * 3 + 2] = t[2];
        }
        plan.clear();
        final java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger(0);
        for (int k = 0; k < 6; k++) {
            pool.execute(new Runnable() {
                @Override
                public void run() {
                    while (true) {
                        if (cancelFlag) {
                            return;
                        }
                        int i = next.getAndIncrement();
                        if (i >= n) {
                            return;
                        }
                        int z = flat[i * 3], x = flat[i * 3 + 1], y = flat[i * 3 + 2];
                        if (OfflineTiles.has(OfflineService.this, mode, z, x, y)) {
                            doneI.incrementAndGet();
                            continue;
                        }
                        byte[] data = TileLoader.fetchRaw(mode, z, x, y);
                        if (data == null) {
                            data = TileLoader.fetchRaw(mode, z, x, y);   // 重试一次
                        }
                        if (data == null) {
                            failI.incrementAndGet();
                            continue;
                        }
                        if (OfflineTiles.save(OfflineService.this, mode, z, x, y, data)) {
                            bytesI.addAndGet(data.length);
                            doneI.incrementAndGet();
                            // 地名注记层一起存，纯离线时才有字可看
                            try {
                                File lf = new File(OfflineTiles.dir(OfflineService.this, mode),
                                        "labv_" + z + "_" + x + "_" + y + ".png");
                                if (!lf.exists() || lf.length() == 0) {
                                    byte[] lb = TileLoader.fetchUrl(TileLoader.labelUrl(z, x, y));
                                    if (lb != null) {
                                        java.io.FileOutputStream fo = new java.io.FileOutputStream(lf);
                                        fo.write(lb);
                                        fo.close();
                                    }
                                }
                            } catch (Throwable ignored) {
                            }
                        } else {
                            failI.incrementAndGet();
                        }
                    }
                }
            });
        }
        pool.shutdown();
        new Thread(new Runnable() {
            @Override
            public void run() {
                while (!pool.isTerminated()) {
                    try {
                        Thread.sleep(300);
                    } catch (InterruptedException ignored) {
                    }
                }
                done = doneI.get();
                failed = failI.get();
                bytes = bytesI.get();
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        handler.removeCallbacks(ticker);
                        finish(!cancelFlag);
                    }
                });
            }
        }, "offline-wait").start();
    }

    private void finish(boolean ok) {
        OfflineTiles.invalidate(this);
        if(destroyed) return;
        finishedOk = ok && !cancelled;
        running = false;
        Log.i("TT", "offline end done=" + done + " failed=" + failed + " ok=" + finishedOk);
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
        if (ok && !cancelled) {
            notifyDone();
            stopForeground(true);
        } else {
            stopForeground(true);
        }
        stopSelf();
    }

    private void notifyDone() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = Build.VERSION.SDK_INT >= 23
                ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                : PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        b.setContentTitle("离线底图已就绪")
                .setContentText(String.format(Locale.CHINA, "%s · 共 %d 张 · %s",
                        label, done, OfflineTiles.human(bytes)))
                .setSmallIcon(android.R.drawable.ic_menu_mapmode)
                .setAutoCancel(true)
                .setContentIntent(pi);
        nm.notify(NOTIF_DONE, b.build());
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = Build.VERSION.SDK_INT >= 23
                ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                : PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);
        int pct = total <= 0 ? 0 : (int) (doneI.get() * 100L / total);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        b.setContentTitle(String.format(Locale.CHINA, "正在缓存离线底图 %d%%", pct))
                .setContentText(String.format(Locale.CHINA, "%s · %d/%d 张 · %s",
                        label, doneI.get(), total, OfflineTiles.human(bytesI.get())))
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(100, pct, false)
                .setContentIntent(pi);
        return b.build();
    }

    private void updateNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTIF_RUN, buildNotification());
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "离线地图下载",
                        NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        }
    }

    static boolean isActive() {
        return running;
    }

    static int percent() {
        return total <= 0 ? 0 : (int) (done * 100L / total);
    }

    @Override
    public void onDestroy() {
        destroyed=true;
        cancelFlag=true;
        if(planner!=null) planner.interrupt();
        if (handler != null) {
            handler.removeCallbacks(ticker);
        }
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
        running = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}


