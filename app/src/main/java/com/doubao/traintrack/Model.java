package com.doubao.traintrack;

/** 轨迹点 */
class TrackPoint {
    long ts;              // 毫秒时间戳
    double lat, lon;      // 纬度、经度
    double alt;           // 海拔（米）
    float speed;          // 米/秒
    float bearing;        // 方位角
    float acc;            // 水平精度（米）
    boolean interp;       // 是否隧道补点
    boolean gap;          // 是否断档重锚点（这一帧和上一帧之间没有定位，跨距不算里程）

    TrackPoint() {
    }

    TrackPoint(long ts, double lat, double lon, double alt, float speed, float bearing, float acc, boolean interp) {
        this.ts = ts;
        this.lat = lat;
        this.lon = lon;
        this.alt = alt;
        this.speed = speed;
        this.bearing = bearing;
        this.acc = acc;
        this.interp = interp;
    }

    float kmh() {
        return speed * 3.6f;
    }
}

/** 单次行程 */
class Trip {
    long id;
    String name;
    long startTs, endTs;
    double distance;      // 米
    float maxSpeed;       // 米/秒
    float avgSpeed;       // 米/秒
    int pointCount;
    long movingMs;
    int stopCount;

    long durationMs() {
        return Math.max(0, endTs - startTs);
    }
}

/** 停站 / 发车事件 */
class StopEvent {
    static final int KIND_STOP = 0;
    static final int KIND_DEPART = 1;

    int kind;
    long ts;
    long durationMs;
    double lat, lon;
}

/** 一次停站记录：几点停、几点发、停在哪个站（站名可事后命名） */
class StopRow {
    long id;
    long tripId;
    long arrTs;      // 停车时刻
    long depTs;      // 发车时刻，0 = 还停着
    double lat, lon;
    String name = "";

    boolean ongoing() {
        return depTs <= 0;
    }

    long stayMs() {
        return ongoing() ? Math.max(0, System.currentTimeMillis() - arrTs)
                : Math.max(0, depTs - arrTs);
    }
}

/** 地图上的一个停站标点：到 / 停 / 开三个时刻 + 是车站还是中途停车 */
class StopMark {
    static final int KIND_STATION = 0;   // 火车站 / 高铁站
    static final int KIND_PARK = 1;      // 中途停车（附近没有站）

    double lat, lon;
    long arrTs, depTs;
    String name = "";
    int kind = KIND_PARK;
    int index = 0;                       // ①②③… 序号，和下面的停站列表对得上

    long stayMs() {
        return depTs > 0 ? Math.max(0, depTs - arrTs)
                : Math.max(0, System.currentTimeMillis() - arrTs);
    }

    boolean ongoing() {
        return depTs <= 0;
    }

    /** 站 / 中途停车 的短标签 */
    String kindText() {
        return kind == KIND_STATION ? "车站" : "中途停车";
    }
}

/** 行程附加信息：出行方式 + 起终点地名（存在 trip_place 表，单独一张避免动老表） */
class Place {
    String mode = "";        // "train" / "car"；老行程没记过，就是空，界面上不要瞎猜
    String start = "";
    String end = "";

    boolean hasName() {
        return start.length() > 0 || end.length() > 0;
    }
}

/** 分段统计（默认 5 分钟一段） */class Segment {
    long startTs, endTs;
    double distance;
    float avgKmh, maxKmh;
}

/** 地理计算 */
class Geo {
    static final double R = 6371000.0;

    static double distance(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * R * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    static double bearing(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1);
        double p2 = Math.toRadians(lat2);
        double dl = Math.toRadians(lon2 - lon1);
        double y = Math.sin(dl) * Math.cos(p2);
        double x = Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl);
        double deg = Math.toDegrees(Math.atan2(y, x));
        return (deg + 360) % 360;
    }

    // ---------- WGS-84 → GCJ-02（高德等国内底图使用火星坐标，不转换会有几百米偏移） ----------
    private static final double AXIS = 6378245.0;
    private static final double EE = 0.00669342162296594323;

    static double[] wgs2gcj(double lat, double lon) {
        if (outOfChina(lat, lon)) {
            return new double[]{lat, lon};
        }
        double dLat = transformLat(lon - 105.0, lat - 35.0);
        double dLon = transformLon(lon - 105.0, lat - 35.0);
        double radLat = lat / 180.0 * Math.PI;
        double magic = Math.sin(radLat);
        magic = 1 - EE * magic * magic;
        double sqrtMagic = Math.sqrt(magic);
        dLat = (dLat * 180.0) / ((AXIS * (1 - EE)) / (magic * sqrtMagic) * Math.PI);
        dLon = (dLon * 180.0) / (AXIS / sqrtMagic * Math.cos(radLat) * Math.PI);
        return new double[]{lat + dLat, lon + dLon};
    }

    private static boolean outOfChina(double lat, double lon) {
        return lon < 72.004 || lon > 137.8347 || lat < 0.8293 || lat > 55.8271;
    }

    private static double transformLat(double x, double y) {
        double ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * Math.sqrt(Math.abs(x));
        ret += (20.0 * Math.sin(6.0 * x * Math.PI) + 20.0 * Math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0;
        ret += (20.0 * Math.sin(y * Math.PI) + 40.0 * Math.sin(y / 3.0 * Math.PI)) * 2.0 / 3.0;
        ret += (160.0 * Math.sin(y / 12.0 * Math.PI) + 320 * Math.sin(y * Math.PI / 30.0)) * 2.0 / 3.0;
        return ret;
    }

    private static double transformLon(double x, double y) {
        double ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * Math.sqrt(Math.abs(x));
        ret += (20.0 * Math.sin(6.0 * x * Math.PI) + 20.0 * Math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0;
        ret += (20.0 * Math.sin(x * Math.PI) + 40.0 * Math.sin(x / 3.0 * Math.PI)) * 2.0 / 3.0;
        ret += (150.0 * Math.sin(x / 12.0 * Math.PI) + 300.0 * Math.sin(x / 30.0 * Math.PI)) * 2.0 / 3.0;
        return ret;
    }
}
