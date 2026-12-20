package com.doubao.traintrack;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 控制台自检：拿真机导出的 CSV 跑线上同一份 TrackStats，看里程/最高速对不对 */
public class TT {
    public static void main(String[] a) throws Exception {
        String path = a[0];
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.CHINA);
        SimpleDateFormat f2 = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA);
        List<TrackPoint> pts = new ArrayList<>();
        BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(path), StandardCharsets.UTF_8));
        String line;
        while ((line = r.readLine()) != null) {
            line = line.replace("\uFEFF", "").trim();
            if (line.length() == 0 || line.startsWith("#")) {
                continue;
            }
            if (!Character.isDigit(line.charAt(0))) {
                continue;
            }
            String[] c = line.split(",");
            if (c.length < 8) {
                continue;
            }
            TrackPoint p = new TrackPoint();
            try {
                p.ts = f.parse(c[0]).getTime();
            } catch (Exception e) {
                p.ts = f2.parse(c[0]).getTime();
            }
            p.lat = Double.parseDouble(c[1]);
            p.lon = Double.parseDouble(c[2]);
            p.alt = Double.parseDouble(c[3]);
            p.speed = (float) (Double.parseDouble(c[4]) / 3.6);
            p.bearing = (float) Double.parseDouble(c[5]);
            p.acc = (float) Double.parseDouble(c[6]);
            p.interp = "1".equals(c[7].trim());
            p.gap = c.length > 8 && "1".equals(c[8].trim());
            pts.add(p);
        }
        r.close();
        String mode = a.length > 1 ? a[1] : "train";
        long t0 = System.currentTimeMillis();
        TrackStats st = TrackStats.compute(pts, 5 * 60 * 1000L, mode);
        long cost = System.currentTimeMillis() - t0;
        int interp = 0, gap = 0;
        for (TrackPoint p : st.points) {
            if (p.interp) {
                interp++;
            }
            if (p.gap) {
                gap++;
            }
        }
        System.out.println("文件       " + path.substring(path.lastIndexOf('\\') + 1));
        System.out.println("原始点数   " + pts.size());
        System.out.println("保留点数   " + st.points.size() + "  补点 " + interp + "  断档重锚 " + gap);
        System.out.printf(Locale.CHINA, "里程       %.2f km%n", st.distance / 1000.0);
        System.out.printf(Locale.CHINA, "最高速度   %.0f km/h%n", st.maxKmh);
        System.out.printf(Locale.CHINA, "平均速度   %.0f km/h%n", st.avgKmh);
        System.out.printf(Locale.CHINA, "行驶时间   %.0f 秒%n", st.movingMs / 1000.0);
        System.out.println("停站次数   " + st.stopCount());
        SimpleDateFormat f3 = new SimpleDateFormat("HH:mm:ss", Locale.CHINA);
        for (StopEvent e : st.events) {
            System.out.printf(Locale.CHINA, "  事件 %s %s 停%s  (%.5f,%.5f)%n",
                    e.kind == StopEvent.KIND_STOP ? "停车" : "发车",
                    f3.format(new java.util.Date(e.ts)),
                    e.kind == StopEvent.KIND_STOP ? (e.durationMs / 1000) + "s" : "-",
                    e.lat, e.lon);
        }
        // 曲线抖动检查：相邻两点速度差换算成每秒变化，看是不是还在过山车
        int big = 0, cnt = 0;
        float maxJump = 0, sum = 0;
        for (int i = 1; i < st.points.size(); i++) {
            long dt = st.points.get(i).ts - st.points.get(i - 1).ts;
            if (dt <= 0) {
                continue;
            }
            float dv = Math.abs(st.points.get(i).kmh() - st.points.get(i - 1).kmh());
            float dps = dv / (dt / 1000f);
            cnt++;
            sum += dps;
            if (dps > maxJump) {
                maxJump = dps;
            }
            if (dv > 20f) {
                big++;
            }
        }
        System.out.printf(Locale.CHINA, "曲线抖动   每秒变化 均 %.1f / 最大 %.1f / 跳变超20的帧 %d%n",
                cnt > 0 ? sum / cnt : 0f, maxJump, big);
        System.out.println("耗时       " + cost + " ms");
    }
}
