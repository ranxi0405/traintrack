package com.doubao.traintrack;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 逆地理：把坐标换成"信阳市平桥区 · 羊山街"这种人能看懂的地名。
 * 走的是高德网页版那个不用 key 的接口，只能在后台线程调用。
 */
class GeoName {
    private static final Map<String, String> CACHE = new HashMap<>();

    /** 失败/无网返回空串，调用方按"没名字"处理 */
    static String lookup(double wgsLat, double wgsLon) {
        if (wgsLat == 0 && wgsLon == 0) {
            return "";
        }
        String key = String.format(Locale.US, "%.4f,%.4f", wgsLat, wgsLon);
        synchronized (CACHE) {
            String hit = CACHE.get(key);
            if (hit != null) {
                return hit;
            }
        }
        String out = "";
        HttpURLConnection c = null;
        try {
            // 高德底图是火星坐标，原始 GPS 是 WGS-84，不转会偏几百米
            double[] g = Geo.wgs2gcj(wgsLat, wgsLon);
            String u = String.format(Locale.US,
                    "https://ditu.amap.com/service/regeo?longitude=%.6f&latitude=%.6f", g[1], g[0]);
            c = (HttpURLConnection) new URL(u).openConnection();
            c.setConnectTimeout(6000);
            c.setReadTimeout(6000);
            c.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36");
            c.setRequestProperty("Referer", "https://ditu.amap.com/");
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                bo.write(buf, 0, n);
            }
            in.close();
            JSONObject root = new JSONObject(bo.toString("UTF-8"));
            JSONObject d = root.optJSONObject("data");
            if (d == null) {
                return "";
            }
            String city = trim(d.optString("city", ""));
            String dist = trim(d.optString("district", ""));
            if ("市辖区".equals(dist)) {
                dist = "";
            }
            String base = city + dist;
            String road = "";
            JSONArray rl = d.optJSONArray("road_list");
            if (rl != null && rl.length() > 0) {
                JSONObject r0 = rl.optJSONObject(0);
                if (r0 != null) {
                    String nm = trim(r0.optString("name", ""));
                    double dm = num(r0.optString("distance", ""));
                    if (nm.length() > 0 && dm <= 900) {   // 900 米外的路名不算"在这儿"
                        road = nm;
                    }
                }
            }
            if (base.length() == 0) {
                base = trim(d.optString("province", ""));
            }
            out = road.length() > 0 ? (base.length() > 0 ? base + " · " + road : road) : base;
        } catch (Throwable ignored) {
            out = "";
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
        if (out.length() > 0) {
            synchronized (CACHE) {
                CACHE.put(key, out);
            }
        }
        return out;
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    private static double num(String s) {
        try {
            return Double.parseDouble(s);
        } catch (Throwable e) {
            return 1e9;
        }
    }
}
