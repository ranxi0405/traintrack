package com.doubao.traintrack;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Locale;

/**
 * 离线瓦片仓库：存在 files/offline 下（应用私有、永久），不会像 cacheDir 那样被系统清理。
 * 命名与缓存一致：t_vec/12_3350_1620.png
 */
class OfflineTiles {
    private static final String[] SUB = {"t_vec", "t_sat"};

    static File dir(Context c, int mode) {
        File base = new File(c.getApplicationContext().getFilesDir(), "offline");
        File d = new File(base, SUB[mode == TileLoader.MODE_SAT ? 1 : 0]);
        if (!d.exists()) {
            d.mkdirs();
        }
        return d;
    }

    static File file(Context c, int mode, int z, int x, int y) {
        return new File(dir(c, mode), String.format(Locale.US, "%d_%d_%d.png", z, x, y));
    }

    static boolean has(Context c, int mode, int z, int x, int y) {
        File f = file(c, mode, z, x, y);
        return f.exists() && f.length() > 0;
    }

    static boolean save(Context c, int mode, int z, int x, int y, byte[] data) {
        if (data == null || data.length == 0) {
            return false;
        }
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(file(c, mode, z, x, y));
            fos.write(data);
            fos.flush();
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 已下载张数（两种底图合计） */
    static int count(Context c) {
        int n = 0;
        for (int m = 0; m < 2; m++) {
            File[] fs = dir(c, m).listFiles();
            if (fs != null) {
                for (File f : fs) {
                    if (!f.getName().startsWith("lab")) {
                        n++;
                    }
                }
            }
        }
        return n;
    }

    static long sizeBytes(Context c) {
        long s = 0;
        for (int m = 0; m < 2; m++) {
            File[] fs = dir(c, m).listFiles();
            if (fs == null) {
                continue;
            }
            for (File f : fs) {
                if (!f.getName().startsWith("lab")) {
                    s += f.length();
                }
            }
        }
        return s;
    }

    static void clear(Context c) {
        for (int m = 0; m < 2; m++) {
            File[] fs = dir(c, m).listFiles();
            if (fs == null) {
                continue;
            }
            for (File f : fs) {
                f.delete();
            }
        }
    }

    static String human(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format(Locale.CHINA, "%.0f KB", bytes / 1024.0);
        }
        return String.format(Locale.CHINA, "%.1f MB", bytes / 1048576.0);
    }
}

