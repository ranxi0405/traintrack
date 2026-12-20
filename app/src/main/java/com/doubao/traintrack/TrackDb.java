package com.doubao.traintrack;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 本地保存行程与轨迹点 */
class TrackDb extends SQLiteOpenHelper {
    private static final String NAME = "traintrack.db";
    private static final int VERSION = 1;

    TrackDb(Context ctx) {
        super(ctx, NAME, null, VERSION);
        app = ctx;
    }

    /** 留着给本地车站库用（判断"这一停是不是车站"） */
    private final Context app;

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE trips(" +
                "_id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "name TEXT," +
                "start_ts INTEGER," +
                "end_ts INTEGER," +
                "distance REAL," +
                "max_speed REAL," +
                "avg_speed REAL," +
                "point_count INTEGER," +
                "moving_ms INTEGER," +
                "stop_count INTEGER)");
        db.execSQL("CREATE TABLE points(" +
                "_id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "trip_id INTEGER," +
                "ts INTEGER," +
                "lat REAL," +
                "lon REAL," +
                "alt REAL," +
                "speed REAL," +
                "bearing REAL," +
                "acc REAL," +
                "interp INTEGER)");
        db.execSQL("CREATE INDEX idx_points_trip ON points(trip_id, ts)");
        db.execSQL("CREATE TABLE IF NOT EXISTS stop_name(lat_key TEXT PRIMARY KEY, name TEXT)");
        db.execSQL(SQL_STOP_EVT);
    }

    /** 停站明细表：每停一次一行，记下停的时刻、发的时刻和位置 */
    private static final String SQL_STOP_EVT = "CREATE TABLE IF NOT EXISTS stop_evt(" +
            "_id INTEGER PRIMARY KEY AUTOINCREMENT," +
            "trip_id INTEGER," +
            "arr_ts INTEGER," +
            "dep_ts INTEGER," +
            "lat REAL," +
            "lon REAL," +
            "name TEXT)";

    private void ensureStopEvt() {
        try {
            getWritableDatabase().execSQL(SQL_STOP_EVT);
        } catch (Throwable ignored) {
        }
    }

    /** 行程附加表：出行方式和起终点地名，单独一张表，老库不用做版本迁移 */
    private static final String SQL_PLACE = "CREATE TABLE IF NOT EXISTS trip_place(" +
            "trip_id INTEGER PRIMARY KEY," +
            "mode TEXT," +
            "start_name TEXT," +
            "end_name TEXT)";

    private void ensurePlace() {
        try {
            getWritableDatabase().execSQL(SQL_PLACE);
        } catch (Throwable ignored) {
        }
    }

    /** 写入（或更新）某段行程的出行方式与起终点地名；传 null 的字段保持原值 */
    void setPlace(long tripId, String mode, String start, String end) {
        if (tripId <= 0) {
            return;
        }
        ensurePlace();
        SQLiteDatabase db = getWritableDatabase();
        ContentValues v = new ContentValues();
        if (mode != null) {
            v.put("mode", mode);
        }
        if (start != null) {
            v.put("start_name", start);
        }
        if (end != null) {
            v.put("end_name", end);
        }
        if (v.size() == 0) {
            return;
        }
        try {
            int rows = db.update("trip_place", v, "trip_id=?", new String[]{String.valueOf(tripId)});
            if (rows == 0) {
                ContentValues ins = new ContentValues(v);
                ins.put("trip_id", tripId);
                db.insert("trip_place", null, ins);
            }
        } catch (Throwable ignored) {
        }
    }

    Place getPlace(long tripId) {
        Map<Long, Place> m = places();
        Place p = m.get(tripId);
        return p == null ? new Place() : p;
    }

    /** 一次把全部附加信息读出来，列表页只查一次库 */
    Map<Long, Place> places() {
        Map<Long, Place> out = new HashMap<>();
        ensurePlace();
        Cursor c;
        try {
            c = getReadableDatabase().rawQuery(
                    "SELECT trip_id,mode,start_name,end_name FROM trip_place", null);
        } catch (Throwable e) {
            return out;
        }
        try {
            while (c.moveToNext()) {
                Place p = new Place();
                p.mode = c.getString(1) == null ? "" : c.getString(1);
                p.start = c.getString(2) == null ? "" : c.getString(2);
                p.end = c.getString(3) == null ? "" : c.getString(3);
                out.put(c.getLong(0), p);
            }
        } finally {
            c.close();
        }
        return out;
    }

    /** 新停一次：返回本条记录 id，发车时再回填 dep_ts */
    long addStop(long tripId, long arrTs, double lat, double lon, String name) {
        ensureStopEvt();
        ContentValues v = new ContentValues();
        v.put("trip_id", tripId);
        v.put("arr_ts", arrTs);
        v.put("dep_ts", 0L);
        v.put("lat", lat);
        v.put("lon", lon);
        v.put("name", name == null ? "" : name);
        return getWritableDatabase().insert("stop_evt", null, v);
    }

    /** 同一站连着停：把刚才收口的那条重新打开（dep_ts 归零），别在列表里裂成两条 */
    void reopenStop(long id) {
        if (id <= 0) {
            return;
        }
        ensureStopEvt();
        ContentValues v = new ContentValues();
        v.put("dep_ts", 0L);
        getWritableDatabase().update("stop_evt", v, "_id=?", new String[]{String.valueOf(id)});
    }

    void closeStop(long id, long depTs) {
        if (id <= 0) {
            return;
        }
        ensureStopEvt();
        ContentValues v = new ContentValues();
        v.put("dep_ts", depTs);
        getWritableDatabase().update("stop_evt", v, "_id=?", new String[]{String.valueOf(id)});
    }

    List<StopRow> listStops(long tripId) {
        ensureStopEvt();
        List<StopRow> out = new ArrayList<>();
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT _id,trip_id,arr_ts,dep_ts,lat,lon,name FROM stop_evt WHERE trip_id=? ORDER BY arr_ts",
                new String[]{String.valueOf(tripId)});
        try {
            while (c.moveToNext()) {
                StopRow s = new StopRow();
                s.id = c.getLong(0);
                s.tripId = c.getLong(1);
                s.arrTs = c.getLong(2);
                s.depTs = c.getLong(3);
                s.lat = c.getDouble(4);
                s.lon = c.getDouble(5);
                String n = c.getString(6);
                s.name = n == null ? "" : n;
                out.add(s);
            }
        } finally {
            c.close();
        }
        return out;
    }

    /** 命名某一站：同时写进位置网格，下次停同一处自动带上 */
    void nameStop(StopRow s, String name) {
        ensureStopEvt();
        ContentValues v = new ContentValues();
        v.put("name", name);
        getWritableDatabase().update("stop_evt", v, "_id=?", new String[]{String.valueOf(s.id)});
        setStopName(s.lat, s.lon, name);
        rememberStation(s.lat, s.lon, name);      // 叫"XX站"就记住，下次停这儿直接是车站
    }

    /** 自动起名：只在还没名字时写进去（绝不覆盖手动起的名），返回是否真的写入了 */
    boolean autoNameStop(long id, double lat, double lon, String name) {
        if (id <= 0 || name == null || name.trim().length() == 0) {
            return false;
        }
        ensureStopEvt();
        String old = "";
        Cursor c = getReadableDatabase().rawQuery("SELECT name FROM stop_evt WHERE _id=?",
                new String[]{String.valueOf(id)});
        try {
            if (!c.moveToNext()) {
                return false;
            }
            String n = c.getString(0);
            old = n == null ? "" : n.trim();
        } finally {
            c.close();
        }
        if (old.length() > 0) {
            return false;
        }
        ContentValues v = new ContentValues();
        v.put("name", name.trim());
        getWritableDatabase().update("stop_evt", v, "_id=?", new String[]{String.valueOf(id)});
        if (getStopName(lat, lon) == null) {
            setStopName(lat, lon, name.trim());   // 下次停同一处直接沿用
        }
        return true;
    }

    /** 停站命名：以约 100 米网格为键，同一位置再次停车自动沿用 */
    static String key(double lat, double lon) {
        return String.format(java.util.Locale.US, "%.3f,%.3f", lat, lon);
    }

    String getStopName(double lat, double lon) {
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT name FROM stop_name WHERE lat_key=?", new String[]{key(lat, lon)});
        try {
            if (c.moveToNext()) {
                return c.getString(0);
            }
        } finally {
            c.close();
        }
        return null;
    }

    void setStopName(double lat, double lon, String name) {
        getWritableDatabase().execSQL("CREATE TABLE IF NOT EXISTS stop_name(lat_key TEXT PRIMARY KEY, name TEXT)");
        ContentValues v = new ContentValues();
        v.put("lat_key", key(lat, lon));
        v.put("name", name);
        getWritableDatabase().insertWithOnConflict("stop_name", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    // ---------- 站点：手起过名的"XX站"记下来，下次停同一处直接认出是车站 ----------
    // 站址没有可用的免费接口（高德 regeo 不返 POI、Overpass/Nominatim 直接 503），
    // 所以"是不是车站"只能靠本地：手起名记下来的 + 选了火车时"停够一分钟就算站"。

    private void ensureStation() {
        getWritableDatabase().execSQL("CREATE TABLE IF NOT EXISTS station("
                + "lat_key TEXT PRIMARY KEY, name TEXT, lat REAL, lon REAL)");
    }

    /** 名字以"站"结尾就记进站点表（例：信阳站 / 信阳东站） */
    void rememberStation(double lat, double lon, String name) {
        String n = name == null ? "" : name.trim();
        if (n.length() < 2 || !n.endsWith("站")) {
            return;
        }
        ensureStation();
        ContentValues v = new ContentValues();
        v.put("lat_key", key(lat, lon));
        v.put("name", n);
        v.put("lat", lat);
        v.put("lon", lon);
        getWritableDatabase().insertWithOnConflict("station", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    /** 本地车站库（内置 3,493 个客运站）350 米内最近站名；没开或没命中返回 null */
    String libStation(double lat, double lon) {
        try {
            if (app != null && !app.getSharedPreferences("tt", 0).getBoolean("stationLib", true)) {
                return null;
            }
            return StationLib.nearest(app, lat, lon);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 800 米内认过的站点名；没有返回 null */
    String nearbyStation(double lat, double lon) {
        ensureStation();
        Cursor c = getReadableDatabase().rawQuery("SELECT name,lat,lon FROM station", null);
        String best = null;
        double bestD = 800.0;
        try {
            while (c.moveToNext()) {
                double la = c.getDouble(1);
                double lo = c.getDouble(2);
                double d = Geo.distance(lat, lon, la, lo);
                if (d <= bestD) {
                    bestD = d;
                    String n = c.getString(0);
                    best = n == null ? null : n.trim();
                }
            }
        } finally {
            c.close();
        }
        return best;
    }

    /**
     * 一趟行程的停站 → 地图标点。
     * 判定口径：800 米内有认过的站点、或名字本身带"站" → 车站；
     * 选了火车且停够 60 秒 → 车站（火车只会在站里停）；
     * 其余（尤其汽车）→ 中途停车。出行方式一改，这里立刻跟着变，不用重算轨迹。
     */
    java.util.List<StopMark> marks(long tripId, String mode) {
        if("plane".equals(mode)) return new ArrayList<>();
        java.util.List<StopRow> rows = listStops(tripId);
        java.util.List<StopMark> out = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            StopRow s = rows.get(i);
            StopMark m = new StopMark();
            m.lat = s.lat;
            m.lon = s.lon;
            m.arrTs = s.arrTs;
            m.depTs = s.depTs;
            m.index = i + 1;
            String nm = s.name == null ? "" : s.name.trim();
            String known = nearbyStation(s.lat, s.lon);
            if (known == null) {
                known = libStation(s.lat, s.lon);
            }
            if (known == null && nm.endsWith("站")) {
                known = nm;
            }
            if (known != null) {
                m.kind = StopMark.KIND_STATION;
                m.name = nm.length() > 0 ? nm : known;
            } else if ("train".equals(mode) && s.stayMs() >= 60000L) {
                m.kind = StopMark.KIND_STATION;
                m.name = nm;
            } else {
                m.kind = StopMark.KIND_PARK;
                m.name = nm;
            }
            out.add(m);
        }
        return out;
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // 首个版本，无需迁移
    }

    long createTrip(String name) {
        ContentValues v = new ContentValues();
        v.put("name", name);
        v.put("start_ts", System.currentTimeMillis());
        v.put("end_ts", System.currentTimeMillis());
        v.put("distance", 0d);
        v.put("max_speed", 0f);
        v.put("avg_speed", 0f);
        v.put("point_count", 0);
        v.put("moving_ms", 0L);
        v.put("stop_count", 0);
        return getWritableDatabase().insert("trips", null, v);
    }

    void addPoints(long tripId, List<TrackPoint> pts,double distance,float peak) {
        if (pts == null || pts.isEmpty()) {
            return;
        }
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (TrackPoint p : pts) {
                ContentValues v = new ContentValues();
                v.put("trip_id", tripId);
                v.put("ts", p.ts);
                v.put("lat", p.lat);
                v.put("lon", p.lon);
                v.put("alt", p.alt);
                v.put("speed", p.speed);
                v.put("bearing", p.bearing);
                v.put("acc", p.acc);
                v.put("interp", (p.interp ? 1 : 0) | (p.gap ? 2 : 0));
                db.insertOrThrow("points", null, v);
            }
            db.execSQL("UPDATE trips SET end_ts=MAX(end_ts,?), point_count=point_count+?,distance=?,max_speed=? WHERE _id=?",
                    new Object[]{pts.get(pts.size()-1).ts,pts.size(),distance,peak,tripId});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    void updateTrip(long tripId, long endTs, double distance, float maxSpeed, float avgSpeed,
                    int pointCount, long movingMs, int stopCount) {
        ContentValues v = new ContentValues();
        v.put("end_ts", endTs);
        v.put("distance", distance);
        v.put("max_speed", maxSpeed);
        v.put("avg_speed", avgSpeed);
        v.put("point_count", pointCount);
        v.put("moving_ms", movingMs);
        v.put("stop_count", stopCount);
        getWritableDatabase().update("trips", v, "_id=?", new String[]{String.valueOf(tripId)});
    }

    void renameTrip(long tripId, String name) {
        ContentValues v = new ContentValues();
        v.put("name", name);
        getWritableDatabase().update("trips", v, "_id=?", new String[]{String.valueOf(tripId)});
    }

    void deleteTrip(long tripId) {
        if(RecordService.running && tripId==RecordService.tripId) return;
        android.content.SharedPreferences prefs=app.getSharedPreferences("tt",0);
        android.content.SharedPreferences.Editor meta=prefs.edit().remove("origin."+tripId);
        if(prefs.getLong("activeTrip",-1)==tripId) meta.remove("activeTrip");
        meta.apply();
        SQLiteDatabase db = getWritableDatabase();
        db.delete("points", "trip_id=?", new String[]{String.valueOf(tripId)});
        try {
            db.delete("stop_evt", "trip_id=?", new String[]{String.valueOf(tripId)});
        } catch (Throwable ignored) {
        }
        try {
            db.delete("trip_place", "trip_id=?", new String[]{String.valueOf(tripId)});
        } catch (Throwable ignored) {
        }
        db.delete("trips", "_id=?", new String[]{String.valueOf(tripId)});
    }

    List<Trip> listTrips() {
        List<Trip> out = new ArrayList<>();
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT _id,name,start_ts,end_ts,distance,max_speed,avg_speed,point_count,moving_ms,stop_count " +
                        "FROM trips ORDER BY start_ts DESC", null);
        try {
            while (c.moveToNext()) {
                out.add(readTrip(c));
            }
        } finally {
            c.close();
        }
        return out;
    }

    Trip getTrip(long tripId) {
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT _id,name,start_ts,end_ts,distance,max_speed,avg_speed,point_count,moving_ms,stop_count " +
                        "FROM trips WHERE _id=?", new String[]{String.valueOf(tripId)});
        try {
            if (c.moveToNext()) {
                return readTrip(c);
            }
        } finally {
            c.close();
        }
        return null;
    }

    private Trip readTrip(Cursor c) {
        Trip t = new Trip();
        t.id = c.getLong(0);
        t.name = c.getString(1);
        t.startTs = c.getLong(2);
        t.endTs = c.getLong(3);
        t.distance = c.getDouble(4);
        t.maxSpeed = c.getFloat(5);
        t.avgSpeed = c.getFloat(6);
        t.pointCount = c.getInt(7);
        t.movingMs = c.getLong(8);
        t.stopCount = c.getInt(9);
        return t;
    }

    TrackPoint lastFix(long tripId) {
        try(Cursor c=getReadableDatabase().rawQuery(
                "SELECT ts,lat,lon,alt,speed,bearing,acc FROM points WHERE trip_id=? AND interp<>1 ORDER BY ts DESC LIMIT 1",
                new String[]{Long.toString(tripId)})) {
            if(!c.moveToFirst()) return null;
            return new TrackPoint(c.getLong(0),c.getDouble(1),c.getDouble(2),c.getDouble(3),
                    c.getFloat(4),c.getFloat(5),c.getFloat(6),false);
        }
    }

    List<TrackPoint> getPoints(long tripId) {
        List<TrackPoint> out = new ArrayList<>();
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT ts,lat,lon,alt,speed,bearing,acc,interp FROM points WHERE trip_id=? ORDER BY ts",
                new String[]{String.valueOf(tripId)});
        try {
            while (c.moveToNext()) {
                TrackPoint p = new TrackPoint();
                p.ts = c.getLong(0);
                p.lat = c.getDouble(1);
                p.lon = c.getDouble(2);
                p.alt = c.getDouble(3);
                p.speed = c.getFloat(4);
                p.bearing = c.getFloat(5);
                p.acc = c.getFloat(6);
                p.interp = (c.getInt(7)&1)!=0;
                p.gap = (c.getInt(7)&2)!=0;
                out.add(p);
            }
        } finally {
            c.close();
        }
        return out;
    }

    /** 删除所有空的行程（没有轨迹点） */
    void purgeEmptyTrips() {
        getWritableDatabase().execSQL(
                "DELETE FROM trips WHERE _id NOT IN (SELECT DISTINCT trip_id FROM points)");
    }
}
