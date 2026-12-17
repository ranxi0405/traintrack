package com.doubao.traintrack;
import java.util.List;
import java.util.Locale;
public class Dump {
    public static void main(String[] a) throws Exception {
        List<TrackPoint> raw = Curve.load(a[0]);
        TrackStats st = TrackStats.compute(raw, 5 * 60 * 1000L);
        List<TrackPoint> p = st.points;
        int from = Integer.parseInt(a[1]), to = Integer.parseInt(a[2]);
        for (int i = from; i < to && i < p.size(); i++) {
            System.out.printf(Locale.CHINA, "%d ts=%d dt=%d kmh=%.1f%n", i, p.get(i).ts,
                i > 0 ? p.get(i).ts - p.get(i-1).ts : 0, p.get(i).kmh());
        }
        int runs20 = 0; long tot = 0; long run = 0;
        for (int i = 0; i < p.size(); i++) {
            long dt = i + 1 < p.size() ? p.get(i+1).ts - p.get(i).ts : 1000;
            if (p.get(i).kmh() < 1f) { run += dt; }
            else { if (run >= 20000) { runs20++; tot += run; } run = 0; }
        }
        System.out.println("20秒以上的静止段 " + runs20 + " 段，合计 " + tot/1000 + " 秒");
    }
}
