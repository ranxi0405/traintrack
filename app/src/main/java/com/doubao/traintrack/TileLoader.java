package com.doubao.traintrack;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 地图瓦片加载：内存 LRU → 离线仓库（永久）→ 缓存目录 → 网络。
 * 断开网络时自动退避，不会反复请求把界面拖慢。
 */
class TileLoader {
    static final int MODE_VECTOR = 0;
    static final int MODE_SAT = 1;
    private static final int TILE = 256;

    /** 只读离线（不联网），设置页可开 */
    static volatile boolean offlineOnly;

    /** 离线优先时，本地缺这张图是否允许用流量补（默认允许，避免看到白板） */
    static volatile boolean topUp = true;

    /** 现在能不能发请求 */
    private boolean canNet() {
        if (offlineOnly && !topUp) {
            return false;
        }
        return System.currentTimeMillis() >= blockUntil && networkUp(app);
    }

    private static TileLoader vectorInstance;
    private static TileLoader satInstance;

    /** 连续失败后全局退避，避免没网时每帧都发请求 */
    private static volatile long blockUntil;
    private static volatile int fails;

    static void noteFail() {
        fails++;
        blockUntil = System.currentTimeMillis() + Math.min(60000L, 4000L * Math.max(1, fails));
    }

    static void noteOk() {
        fails = 0;
        blockUntil = 0;
    }

    static boolean networkUp(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return true;
            }
            NetworkInfo ni = cm.getActiveNetworkInfo();
            return ni != null && ni.isConnected();
        } catch (Throwable t) {
            return true;
        }
    }

    private static volatile long netCheckedAt;
    private static volatile boolean netOk = true;

    /** 5 秒内复用的联网状态，供界面画角标 */
    static boolean netOkCached(Context c) {
        long now = System.currentTimeMillis();
        if (now - netCheckedAt > 5000) {
            netOk = networkUp(c);
            netCheckedAt = now;
        }
        return netOk;
    }

    static String url(int mode, int z, int x, int y) {
        int s = 1 + (Math.abs(x + y) % 4);
        if (mode == MODE_SAT) {
            return "https://webst0" + s + ".is.autonavi.com/appmaptile?style=6&size=2&scl=2&x=" + x + "&y=" + y + "&z=" + z;
        }
        return "https://webrd0" + s + ".is.autonavi.com/appmaptile?lang=zh_cn&size=2&scl=2&style=8"
                + "&x=" + x + "&y=" + y + "&z=" + z;
    }

    /** 卫星图是否叠加地名注记（高德卫星瓦片本身不带任何文字） */
    static volatile boolean labelsOn = true;

    /** 矢量图是否叠加高清注记层（大字号模式：底图与注记分开取，字更大更清楚） */
    static volatile boolean vectorLabels = true;

    /** 带地名的 256 版底图，当作注记层叠到高清无字底图上（字被放大，视觉字号接近原生地图） */
    static String labelUrl(int z, int x, int y) {
        int s = 1 + (Math.abs(x + y) % 4);
        return "https://webrd0" + s + ".is.autonavi.com/appmaptile?lang=zh_cn&size=1&scale=1&style=8"
                + "&x=" + x + "&y=" + y + "&z=" + z;
    }

    /** 直接取瓦片原始字节（离线下载器复用） */
    static byte[] fetchRaw(int mode, int z, int x, int y) {
        return fetchUrl(url(mode, z, x, y));
    }

    static byte[] fetchUrl(String u) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(u).openConnection();
            conn.setConnectTimeout(7000);
            conn.setReadTimeout(9000);
            conn.setRequestProperty("User-Agent", "TrainTrack/1.2 (Android)");
            if (conn.getResponseCode() != 200) {
                return null;
            }
            InputStream is = conn.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream(16384);
            byte[] buf = new byte[8192];
            int r;
            while ((r = is.read(buf)) > 0) {
                bos.write(buf, 0, r);
            }
            is.close();
            byte[] data = bos.toByteArray();
            return data.length > 100 ? data : null;
        } catch (Throwable t) {
            android.util.Log.i("TT", "fetch ERR " + t + " " + u);
            return null;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /** 把矢量图的浅色底挖成透明，只留地名文字和深色线条（颜色保留原样，用于浅色底图叠加） */
    static Bitmap labelizeKeep(Bitmap src) {
        int w = src.getWidth(), h = src.getHeight();
        int[] px = new int[w * h];
        src.getPixels(px, 0, w, 0, 0, w, h);
        for (int i = 0; i < px.length; i++) {
            int c = px[i];
            int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
            int lum = (r * 30 + g * 59 + b * 11) / 100;
            int a;
            if (lum >= 205) {
                a = 0;
            } else if (lum >= 170) {
                a = (205 - lum) * 8;
            } else {
                a = 255;
            }
            px[i] = a <= 0 ? 0 : ((a << 24) | (c & 0xFFFFFF));
        }
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        out.setPixels(px, 0, w, 0, 0, w, h);
        return out;
    }

    /** 把矢量图的浅色底挖成透明，只留地名文字和深色线条 */
    static Bitmap labelize(Bitmap src) {
        int w = src.getWidth(), h = src.getHeight();
        int[] px = new int[w * h];
        src.getPixels(px, 0, w, 0, 0, w, h);
        for (int i = 0; i < px.length; i++) {
            int c = px[i];
            int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
            int lum = (r * 30 + g * 59 + b * 11) / 100;
            int a;
            if (lum >= 200) {
                a = 0;
            } else if (lum >= 165) {
                a = (200 - lum) * 6;
            } else {
                a = 255;
            }
            px[i] = a <= 0 ? 0 : ((a << 24) | 0xFFFFFF);
        }
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        out.setPixels(px, 0, w, 0, 0, w, h);
        return out;
    }

    static TileLoader get(Context c, int mode) {
        synchronized (TileLoader.class) {
            if (mode == MODE_SAT) {
                if (satInstance == null) {
                    satInstance = new TileLoader(c, MODE_SAT);
                }
                return satInstance;
            }
            if (vectorInstance == null) {
                vectorInstance = new TileLoader(c, MODE_VECTOR);
            }
            return vectorInstance;
        }
    }

    private final int mode;
    private final Context app;
    private final LruCache<String, Bitmap> mem;
    private final LruCache<String, Bitmap> labelMem = new LruCache<String, Bitmap>(48 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value.getByteCount();
        }
    };
    private final File cacheDir;
    private final ExecutorService pool = Executors.newFixedThreadPool(4);
    private final ConcurrentHashMap<String, Boolean> loading = new ConcurrentHashMap<>();
    private final Handler main = new Handler(Looper.getMainLooper());

    private TileLoader(Context c, int mode) {
        this.mode = mode;
        this.app = c.getApplicationContext();
        mem = new LruCache<String, Bitmap>(48 * 1024 * 1024) {
            @Override
            protected int sizeOf(String key, Bitmap value) {
                return value.getByteCount();
            }
        };
        cacheDir = new File(app.getCacheDir(), mode == MODE_SAT ? "t_sat" : "t_vec");
        if (!cacheDir.exists()) {
            cacheDir.mkdirs();
        }
        OfflineTiles.dir(app, mode);
    }

    String key(int z, int x, int y) {
        return (mode == MODE_SAT ? "s" : "v") + "/" + z + "/" + x + "/" + y;
    }

    Bitmap peek(String key) {
        return mem.get(key);
    }

    void request(final String key, final Runnable onLoaded) {
        if (mem.get(key) != null) {
            return;
        }
        if (loading.putIfAbsent(key, Boolean.TRUE) != null) {
            return;
        }
        pool.execute(new Runnable() {
            @Override
            public void run() {
                Bitmap b = null;
                try {
                    b = load(key);
                } catch (Throwable ignored) {
                }
                loading.remove(key);
                if (b != null) {
                    mem.put(key, b);
                    if (onLoaded != null) {
                        main.post(onLoaded);
                    }
                }
            }
        });
    }

    /** 同步取瓦片（打包长图时用） */
    Bitmap getBlocking(String key, long timeoutMs) {
        Bitmap b = mem.get(key);
        if (b != null) {
            return b;
        }
        b = load(key);
        if (b != null) {
            mem.put(key, b);
        }
        return b;
    }

    private File cacheFile(String key) {
        return new File(cacheDir, key.replace('/', '_') + ".png");
    }

    private Bitmap load(String key) {
        String[] p = key.split("/");
        int z, x, y;
        try {
            z = Integer.parseInt(p[1]);
            x = Integer.parseInt(p[2]);
            y = Integer.parseInt(p[3]);
        } catch (Throwable t) {
            return null;
        }

        // 1) 离线仓库（永久保存，优先）
        File off = OfflineTiles.file(app, mode, z, x, y);
        Bitmap b = decode(off);
        if (b != null) {
            return decorate(b, z, x, y);
        }

        // 2) 浏览缓存
        File cf = cacheFile(key);
        b = decode(cf);
        if (b != null) {
            return decorate(b, z, x, y);
        }
        if (cf.exists()) {
            cf.delete();
        }

        // 3) 网络
        if (!canNet()) {
            return null;
        }
        byte[] data = fetchRaw(mode, z, x, y);
        if (data == null) {
            noteFail();
            return null;
        }
        noteOk();
        writeFile(cf, data);
        return decorate(BitmapFactory.decodeByteArray(data, 0, data.length), z, x, y);
    }

    /** 卫星图叠一层地名（矢量瓦片抠白后合成），其它模式原样返回 */
    private Bitmap decorate(Bitmap b, int z, int x, int y) {
        if (b == null || !labelsOn) {
            return b;
        }
        if (mode != MODE_SAT && !vectorLabels) {
            return b;
        }
        Bitmap lab = labelBitmap(z, x, y);
        if (lab == null) {
            return b;
        }
        try {
            Bitmap out = b.copy(Bitmap.Config.ARGB_8888, true);
            if (out == null) {
                return b;
            }
            android.graphics.Canvas cv = new android.graphics.Canvas(out);
            android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG);
            int W = out.getWidth(), H = out.getHeight();
            android.graphics.RectF dst = new android.graphics.RectF(0, 0, W, H);
            float off = Math.max(1.2f, W / 256f * 1.1f);
            if (mode == MODE_SAT) {
                // 深色卫星图：先四向黑描边，再盖白字
                p.setColorFilter(new android.graphics.PorterDuffColorFilter(0xE8000000,
                        android.graphics.PorterDuff.Mode.SRC_IN));
                shiftDraw(cv, lab, dst, p, off, 0);
                shiftDraw(cv, lab, dst, p, -off, 0);
                shiftDraw(cv, lab, dst, p, 0, off);
                shiftDraw(cv, lab, dst, p, 0, -off);
                p.setColorFilter(new android.graphics.PorterDuffColorFilter(0xFFFFFFFF,
                        android.graphics.PorterDuff.Mode.SRC_IN));
                cv.drawBitmap(lab, null, dst, p);
            } else {
                // 浅色矢量底图：直接叠原色注记（放大铺满整块瓦片）
                cv.drawBitmap(lab, null, dst, p);
            }
            return out;
        } catch (Throwable t) {
            return b;
        }
    }

    private static void shiftDraw(android.graphics.Canvas cv, Bitmap lab, android.graphics.RectF dst,
                                 android.graphics.Paint p, float dx, float dy) {
        cv.save();
        cv.translate(dx, dy);
        cv.drawBitmap(lab, null, dst, p);
        cv.restore();
    }

    private Bitmap labelBitmap(int z, int x, int y) {
        boolean sat = mode == MODE_SAT;
        String k = (sat ? "l/" : "lv/") + z + "/" + x + "/" + y;
        Bitmap cached = labelMem.get(k);
        if (cached != null) {
            return cached;
        }
        File f = new File(cacheDir, "labv_" + z + "_" + x + "_" + y + ".png");
        Bitmap raw = decode(f);
        if (raw == null) {
            // 离线仓库里存过的注记层（整片下载时会一起存）
            raw = decode(new File(OfflineTiles.dir(app, mode), "labv_" + z + "_" + x + "_" + y + ".png"));
        }
        if (raw == null) {
            if (!canNet()) {
                return null;
            }
            byte[] d = fetchUrl(labelUrl(z, x, y));
            if (d == null) {
                return null;
            }
            raw = BitmapFactory.decodeByteArray(d, 0, d.length);
            if (raw == null) {
                return null;
            }
            writeFile(f, d);
        }
        Bitmap lab = sat ? labelize(raw) : labelizeKeep(raw);
        labelMem.put(k, lab);
        return lab;
    }

    private static Bitmap decode(File f) {
        if (f == null || !f.exists() || f.length() == 0) {
            return null;
        }
        try {
            return BitmapFactory.decodeFile(f.getAbsolutePath());
        } catch (Throwable t) {
            return null;
        }
    }

    private static void writeFile(File f, byte[] data) {
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(f);
            fos.write(data);
            fos.flush();
        } catch (Throwable ignored) {
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}




