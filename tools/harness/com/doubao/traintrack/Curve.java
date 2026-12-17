package com.doubao.traintrack;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.imageio.ImageIO;

/**
 * 离线出图：拿真机 CSV 跑线上同一份 TrackStats，按 App 里同样的"一列像素取平均"画曲线，
 * 用来看改完之后曲线是不是真的顺了。
 */
public class Curve {
    public static void main(String[] a) throws Exception {
        List<TrackPoint> raw = load(a[0]);
        TrackStats st = TrackStats.compute(raw, 5 * 60 * 1000L);
        int w = a.length > 3 ? Integer.parseInt(a[3]) : 1200;
        int h = a.length > 4 ? Integer.parseInt(a[4]) : 460;
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(new Color(0x0B0F14));
        g.fillRect(0, 0, w, h);

        int left = 70, right = w - 24, top = 34, bottom = h - 46;
        float upper = Math.max(20f, (float) (Math.ceil(Math.max(st.maxKmh, 1f) / 40.0) * 40.0));
        g.setFont(new Font("SansSerif", Font.PLAIN, 15));
        g.setColor(new Color(0x23344F));
        for (int i = 0; i <= 4; i++) {
            float v = upper * i / 4f;
            int y = (int) (bottom - (bottom - top) * (v / upper));
            g.drawLine(left, y, right, y);
            g.setColor(new Color(0x7D8590));
            g.drawString(String.format(Locale.CHINA, "%.0f", v), 24, y + 5);
            g.setColor(new Color(0x23344F));
        }

        long t0 = st.points.get(0).ts, t1 = st.points.get(st.points.size() - 1).ts;
        float span = Math.max(1, t1 - t0);
        int cols = right - left;
        long perPx = (long) Math.max(1000L, span / cols);
        // 和 App 里一样：窗口取 4.5 个像素宽，窗内取中值，再横着压两遍
        long halfWin = a.length > 5 ? Long.parseLong(a[5])
                : Math.min(Math.max(30000L, perPx * 13 / 2), Math.max(20000L, (long) (span / 5)));
        float[] colV = new float[cols];
        float[] sample = new float[40];
        int lo = 0, hi = 0, N = st.points.size();
        for (int cx = 0; cx < cols; cx++) {
            long tc = t0 + (long) (span * (cx / (double) cols));
            while (lo < N && st.points.get(lo).ts < tc - halfWin) {
                lo++;
            }
            if (hi < lo) {
                hi = lo;
            }
            while (hi < N && st.points.get(hi).ts <= tc + halfWin) {
                hi++;
            }
            int c = hi - lo;
            if (c <= 0) {
                colV[cx] = cx > 0 ? colV[cx - 1] : 0f;
                continue;
            }
            int take = Math.min(40, c);
            int k = 0;
            for (int s2 = 0; s2 < take; s2++) {
                int idx = lo + (int) ((long) (c - 1) * s2 / Math.max(1, take - 1));
                sample[k++] = Math.min(upper * 1.05f, st.points.get(idx).kmh());
            }
            java.util.Arrays.sort(sample, 0, k);
            colV[cx] = sample[k / 2];
        }
        for (int pass = 0; pass < 3; pass++) {
            float prev = colV[0];
            for (int cx = 1; cx < cols - 1; cx++) {
                float cur = colV[cx];
                colV[cx] = (prev + cur * 2f + colV[cx + 1]) * 0.25f;
                prev = cur;
            }
        }
        java.awt.geom.Path2D.Float line = new java.awt.geom.Path2D.Float();
        for (int cx = 0; cx < cols; cx++) {
            float x = left + cx;
            float y = bottom - (bottom - top) * (Math.min(upper, colV[cx]) / upper);
            if (cx == 0) {
                line.moveTo(x, y);
            } else {
                line.lineTo(x, y);
            }
        }
        g.setStroke(new BasicStroke(3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.setColor(new Color(0x22E3D0));
        g.draw(line);

        SimpleDateFormat f = new SimpleDateFormat("HH:mm", Locale.CHINA);
        g.setFont(new Font("SansSerif", Font.PLAIN, 15));
        g.setColor(new Color(0x7D8590));
        g.drawString(f.format(new java.util.Date(t0)), left, h - 16);
        String e = f.format(new java.util.Date(t1));
        g.drawString(e, right - g.getFontMetrics().stringWidth(e), h - 16);
        g.setColor(new Color(0xE6EDF3));
        g.setFont(new Font("SansSerif", Font.BOLD, 18));
        String t = String.format(Locale.CHINA, "%s   %.2f km   峰值 %.0f km/h",
                a.length > 1 ? a[1] : "", st.distance / 1000.0, st.maxKmh);
        g.drawString(t, left, 26);
        g.dispose();
        String out = a.length > 2 ? a[2] : "curve.png";
        ImageIO.write(img, "png", new java.io.File(out));
        System.out.println("写出 " + out + "  点 " + st.points.size() + "  峰值 " + Math.round(st.maxKmh));
    }

    static List<TrackPoint> load(String path) throws Exception {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.CHINA);
        SimpleDateFormat f2 = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA);
        List<TrackPoint> pts = new ArrayList<>();
        BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(path), StandardCharsets.UTF_8));
        String line;
        while ((line = r.readLine()) != null) {
            line = line.replace("\uFEFF", "").trim();
            if (line.length() == 0 || line.startsWith("#") || !Character.isDigit(line.charAt(0))) {
                continue;
            }
            String[] c = line.split(",");
            if (c.length < 8) {
                continue;
            }
            TrackPoint p = new TrackPoint();
            try {
                p.ts = f.parse(c[0]).getTime();
            } catch (Exception ex) {
                p.ts = f2.parse(c[0]).getTime();
            }
            p.lat = Double.parseDouble(c[1]);
            p.lon = Double.parseDouble(c[2]);
            p.alt = Double.parseDouble(c[3]);
            p.speed = (float) (Double.parseDouble(c[4]) / 3.6);
            p.bearing = (float) Double.parseDouble(c[5]);
            p.acc = (float) Double.parseDouble(c[6]);
            pts.add(p);
        }
        r.close();
        return pts;
    }
}
