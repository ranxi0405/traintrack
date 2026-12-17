package com.doubao.traintrack;

import android.content.Context;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * 离线车站库：assets/stations.tsv（3,493 个客运站，坐标取自 OpenStreetMap，按 12306 站名表筛过）。
 *
 * 用途只有一个——车停下来的那一刻，判断"这是不是车站、是哪一站"。
 * 全程不联网、不上传坐标：原来靠高德 regeo 只能拿到"信阳市平桥区 · 羊山街"这种地名，
 * 拿不到站名；现在直接在本地表里找 350 米内最近的站。
 *
 * 索引：0.05° 网格（约 5.5 km），一次查询只看中心格 + 周围一圈，3,493 条也不卡。
 */
class StationLib {

    /** 网格边长（度） */
    private static final double CELL = 0.05;
    /** 认站的默认半径（米）——站台长、GPS 在车厢里偏几十米都还能对上 */
    static final double RADIUS = 350.0;

    private static final Object LOCK = new Object();
    private static boolean attempted = false;
    private static String[] names = new String[0];
    private static double[] lats = new double[0];
    private static double[] lons = new double[0];
    private static final HashMap<Long, List<Integer>> GRID = new HashMap<>();
    /** 文件里一共读进来多少站（设置页显示用） */
    private static int count = 0;

    static int size() {
        return count;
    }

    private static long cellKey(int latIdx, int lonIdx) {
        return ((long) latIdx << 32) | (lonIdx & 0xFFFFFFFFL);
    }

    /** 只读一次；失败也不反复重试，免得每次停车都卡一下 */
    private static void ensure(Context c) {
        synchronized (LOCK) {
            if (attempted) {
                return;
            }
            attempted = true;
            if (c == null) {
                return;
            }
            BufferedReader r = null;
            try {
                r = new BufferedReader(new InputStreamReader(
                        c.getAssets().open("stations.tsv"), "UTF-8"), 8192);
                ArrayList<String> nm = new ArrayList<>(4096);
                ArrayList<double[]> pos = new ArrayList<>(4096);
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.length() == 0 || line.charAt(0) == '#') {
                        continue;
                    }
                    int t1 = line.indexOf('\t');
                    if (t1 <= 0) {
                        continue;
                    }
                    int t2 = line.indexOf('\t', t1 + 1);
                    if (t2 <= t1) {
                        continue;
                    }
                    try {
                        double la = Double.parseDouble(line.substring(t1 + 1, t2));
                        double lo = Double.parseDouble(line.substring(t2 + 1));
                        nm.add(line.substring(0, t1));
                        pos.add(new double[]{la, lo});
                    } catch (Throwable ignored) {
                    }
                }
                int n = nm.size();
                names = nm.toArray(new String[n]);
                lats = new double[n];
                lons = new double[n];
                for (int i = 0; i < n; i++) {
                    lats[i] = pos.get(i)[0];
                    lons[i] = pos.get(i)[1];
                    long k = cellKey((int) Math.floor(lats[i] / CELL), (int) Math.floor(lons[i] / CELL));
                    List<Integer> bucket = GRID.get(k);
                    if (bucket == null) {
                        bucket = new ArrayList<>(8);
                        GRID.put(k, bucket);
                    }
                    bucket.add(i);
                }
                count = n;
                android.util.Log.i("TT", "stationlib loaded n=" + n);
            } catch (Throwable e) {
                count = 0;
                android.util.Log.w("TT", "stationlib load failed", e);
            } finally {
                if (r != null) {
                    try {
                        r.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    /** 站名统一成"XX站"给人看：库里存的是"信阳"，显示成"信阳站" */
    static String display(String raw) {
        String n = raw == null ? "" : raw.trim();
        if (n.length() == 0) {
            return "";
        }
        return n.endsWith("站") ? n : n + "站";
    }

    /**
     * 半径内最近的车站名（"信阳站"这种），没有就返回 null。
     * 三次以内的小范围扫描，纯内存，可以放在停车判定的主流程里直接调。
     */
    static String nearest(Context c, double lat, double lon, double maxM) {
        if (lat == 0 && lon == 0) {
            return null;
        }
        ensure(c);
        if (names.length == 0) {
            return null;
        }
        int latIdx = (int) Math.floor(lat / CELL);
        int lonIdx = (int) Math.floor(lon / CELL);
        int r = (int) Math.ceil(maxM / (CELL * 111000.0)) + 1;
        double best = maxM;
        int bestIdx = -1;
        for (int a = latIdx - r; a <= latIdx + r; a++) {
            for (int b = lonIdx - r; b <= lonIdx + r; b++) {
                List<Integer> bucket = GRID.get(cellKey(a, b));
                if (bucket == null) {
                    continue;
                }
                for (int j = 0; j < bucket.size(); j++) {
                    int idx = bucket.get(j);
                    double d = Geo.distance(lat, lon, lats[idx], lons[idx]);
                    if (d <= best) {
                        best = d;
                        bestIdx = idx;
                    }
                }
            }
        }
        return bestIdx < 0 ? null : display(names[bestIdx]);
    }

    /** 默认半径，给调用方省一个参数 */
    static String nearest(Context c, double lat, double lon) {
        return nearest(c, lat, lon, RADIUS);
    }

    /** 预加载：进主界面时先读进来，别等第一次停车才去解 90 KB 的资产 */
    static void warmUp(final Context c) {
        if (c == null || attempted) {
            return;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                ensure(c);
            }
        }, "tt-stationlib");
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    /** 同步读进来（3,493 行、90 KB，主线程也就十几毫秒）：设置页要显示站数时用 */
    static void loadNow(Context c) {
        ensure(c);
    }
}
