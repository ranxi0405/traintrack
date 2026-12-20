package com.doubao.traintrack;

import java.util.ArrayList;
import java.util.List;

/** 离线下载范围计算：矩形范围 / 沿轨迹走廊（单位统一为 GCJ-02，与高德瓦片一致） */
class OfflinePlan {
    static final int TILE = 256;

    /** 单张瓦片估算体积（字节）：矢量约 22KB，卫星约 34KB */
    static long estimateBytes(int count, int mode) {
        return (long) count * (mode == TileLoader.MODE_SAT ? 46000L : 32000L);
    }

    static double normX(double lon) {
        return (lon + 180.0) / 360.0;
    }

    static double normY(double lat) {
        double s = Math.sin(Math.toRadians(lat));
        return 0.5 - Math.log((1 + s) / (1 - s)) / (4 * Math.PI);
    }

    static double latOf(double ny) {
        return Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * ny))));
    }

    // ---------------- 矩形 ----------------

    static List<int[]> rect(int zmin, int zmax, double lat1, double lon1, double lat2, double lon2) {
        List<int[]> out = new ArrayList<>();
        double minLat = Math.min(lat1, lat2), maxLat = Math.max(lat1, lat2);
        double minLon = Math.min(lon1, lon2), maxLon = Math.max(lon1, lon2);
        for (int z = Math.max(3, zmin); z <= Math.min(19, zmax); z++) {
            int n = 1 << z;
            int x0 = (int) Math.floor(normX(minLon) * n);
            int x1 = (int) Math.floor(normX(maxLon) * n);
            int y0 = (int) Math.floor(normY(maxLat) * n);
            int y1 = (int) Math.floor(normY(minLat) * n);
            x0 = Math.max(0, x0);
            y0 = Math.max(0, y0);
            x1 = Math.min(n - 1, x1);
            y1 = Math.min(n - 1, y1);
            for (int x = x0; x <= x1; x++) {
                if(Thread.currentThread().isInterrupted()) return out;
                for (int y = y0; y <= y1; y++) {
                    out.add(new int[]{z, x, y});
                    if(out.size()>400000) return out;
                }
            }
        }
        return out;
    }

    /** 当前地图视野（由瓦片像素换算出的经纬度矩形） */
    static List<int[]> view(int zmin, int zmax, double minLat, double minLon, double maxLat, double maxLon) {
        return rect(zmin, zmax, minLat, minLon, maxLat, maxLon);
    }

    // ---------------- 沿轨迹走廊 ----------------

    /**
     * @param pts 交错存放的 GCJ 经纬度：lat0,lon0,lat1,lon1,...
     * @param bufferMeters 走廊半宽（米）
     */
    static List<int[]> path(int zmin, int zmax, double[] pts, double bufferMeters) {
        List<int[]> out = new ArrayList<>();
        if (pts == null || pts.length < 4) {
            return out;
        }
        int segs = pts.length / 2;
        double minLat = 90, maxLat = -90, minLon = 180, maxLon = -180;
        for (int i = 0; i < segs; i++) {
            minLat = Math.min(minLat, pts[i * 2]);
            maxLat = Math.max(maxLat, pts[i * 2]);
            minLon = Math.min(minLon, pts[i * 2 + 1]);
            maxLon = Math.max(maxLon, pts[i * 2 + 1]);
        }
        double lat0 = (minLat + maxLat) / 2.0;
        double cosLat = Math.cos(Math.toRadians(lat0));
        double mPerLat = 110540.0;
        double mPerLon = 111320.0 * Math.max(0.15, cosLat);

        double padLat = bufferMeters / mPerLat;
        double padLon = bufferMeters / mPerLon;

        for (int z = Math.max(3, zmin); z <= Math.min(19, zmax); z++) {
            int n = 1 << z;
            int x0 = (int) Math.floor(normX(minLon - padLon) * n);
            int x1 = (int) Math.floor(normX(maxLon + padLon) * n);
            int y0 = (int) Math.floor(normY(maxLat + padLat) * n);
            int y1 = (int) Math.floor(normY(minLat - padLat) * n);
            x0 = Math.max(0, x0);
            y0 = Math.max(0, y0);
            x1 = Math.min(n - 1, x1);
            y1 = Math.min(n - 1, y1);

            double buf2 = bufferMeters * bufferMeters;
            for (int x = x0; x <= x1; x++) {
                if(Thread.currentThread().isInterrupted()) return out;
                for (int y = y0; y <= y1; y++) {
                    double cLon = (x + 0.5) / n * 360.0 - 180.0;
                    double cLat = latOf((y + 0.5) / n);
                    if (nearPath(pts, cLat, cLon, lat0, mPerLat, mPerLon, bufferMeters)) {
                        out.add(new int[]{z, x, y});
                    if(out.size()>400000) return out;
                    }
                }
            }
        }
        return out;
    }

    private static boolean nearPath(double[] pts, double lat, double lon, double lat0,
                                    double mPerLat, double mPerLon, double buf) {
        double px = (lon) * mPerLon;
        double py = (lat - lat0) * mPerLat;
        double limit = buf * 1.15;  // 瓦片中心判定留一点余量，避免走廊边缘断图
        int segs = pts.length / 2;
        for (int i = 0; i < segs - 1; i++) {
            double ax = pts[i * 2 + 1] * mPerLon;
            double ay = (pts[i * 2] - lat0) * mPerLat;
            double bx = pts[i * 2 + 3] * mPerLon;
            double by = (pts[i * 2 + 2] - lat0) * mPerLat;
            if (segDist2(px, py, ax, ay, bx, by) <= limit * limit) {
                return true;
            }
        }
        return false;
    }

    private static double segDist2(double px, double py, double ax, double ay, double bx, double by) {
        double dx = bx - ax;
        double dy = by - ay;
        double len2 = dx * dx + dy * dy;
        double t = len2 <= 0 ? 0 : ((px - ax) * dx + (py - ay) * dy) / len2;
        t = Math.max(0, Math.min(1, t));
        double qx = ax + t * dx - px;
        double qy = ay + t * dy - py;
        return qx * qx + qy * qy;
    }
}

