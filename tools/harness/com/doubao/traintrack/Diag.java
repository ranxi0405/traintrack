package com.doubao.traintrack;

import java.util.List;
import java.util.Locale;

/** 诊断：看清洗后的点里，位移速度有多少帧是 0，连续 0 有多长 */
public class Diag {
    public static void main(String[] a) throws Exception {
        List<TrackPoint> raw = Curve.load(a[0]);
        TrackStats st = TrackStats.compute(raw, 5 * 60 * 1000L);
        List<TrackPoint> p = st.points;
        int zeros = 0, short0 = 0, mid0 = 0;
        long run = 0;
        long maxRun = 0;
        for (int i = 0; i < p.size(); i++) {
            boolean z = p.get(i).kmh() < 1f;
            long dt = i + 1 < p.size() ? p.get(i + 1).ts - p.get(i).ts : 0;
            if (z) {
                zeros++;
                run += dt;
                if (run > maxRun) {
                    maxRun = run;
                }
            } else {
                if (run > 0 && run < 3000) {
                    short0++;
                } else if (run >= 3000 && run < 20000) {
                    mid0++;
                }
                run = 0;
            }
        }
        System.out.printf(Locale.CHINA, "点数 %d  速度为0的帧 %d  短停(<3s) %d 段  中停(3-20s) %d 段  最长连续 %d ms%n",
                p.size(), zeros, short0, mid0, maxRun);
        // 打印前 30 个"从高位掉到 0"的位置
        int shown = 0;
        for (int i = 1; i < p.size() && shown < 12; i++) {
            float cur = p.get(i).kmh(), prev = p.get(i - 1).kmh(), nxt = i + 1 < p.size() ? p.get(i + 1).kmh() : 0;
            if (prev > 40f && cur < 5f) {
                System.out.printf(Locale.CHINA, "  掉零 i=%d ts=%d  %.0f -> %.0f -> %.0f  dt=%d%n",
                        i, p.get(i).ts, prev, cur, nxt, p.get(i).ts - p.get(i - 1).ts);
                shown++;
            }
        }
    }
}
