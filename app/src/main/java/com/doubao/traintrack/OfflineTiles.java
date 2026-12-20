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

    static final java.util.concurrent.ExecutorService disk =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    static volatile boolean clearing;

    static volatile int generation;
    static void invalidate(Context c) {
        generation++;
        c.getSharedPreferences("tt",0).edit().putBoolean("tilesDirty",true).apply();
    }

    // Stream directory entries instead of allocating hundreds of thousands of File objects.
    static String measure(Context c) throws java.io.IOException {
        long[] count=new long[2];
        long bytes=0;
        for(int m=0;m<2;m++) {
            try(java.nio.file.DirectoryStream<java.nio.file.Path> files =
                    java.nio.file.Files.newDirectoryStream(dir(c,m).toPath(),"*.png")) {
                for(java.nio.file.Path f:files) {
                    long size=f.toFile().length();
                    if(size>0 && !f.getFileName().toString().startsWith("lab")) count[m]++;
                    bytes+=size;
                }
            }
        }
        return "矢量 "+count[0]+" 张 · 卫星 "+count[1]+" 张 · 含注记 "+human(bytes);
    }

    static int clear(Context c,int mode,double[] bounds) throws java.io.IOException {
        int removed=0;
        for(int m=0;m<2;m++) {
            if(mode>=0 && mode!=m) continue;
            try(java.nio.file.DirectoryStream<java.nio.file.Path> files =
                    java.nio.file.Files.newDirectoryStream(dir(c,m).toPath(),"*.png")) {
                for(java.nio.file.Path f:files) {
                    if(bounds!=null && !inside(f.getFileName().toString(),bounds)) continue;
                    if(java.nio.file.Files.deleteIfExists(f)) removed++;
                }
            }
        }
        return removed;
    }

    private static boolean inside(String name,double[] b) {
        String[] t=name.substring(0,name.length()-4).split("_");
        int i=t.length-3;
        if(i<0) return false;
        try {
            double n=Math.scalb(1.0,Integer.parseInt(t[i]));
            double x=Integer.parseInt(t[i+1]), y=Integer.parseInt(t[i+2]);
            return x/n>=OfflinePlan.normX(b[1]) && (x+1)/n<=OfflinePlan.normX(b[3])
                && y/n>=OfflinePlan.normY(b[2]) && (y+1)/n<=OfflinePlan.normY(b[0]);
        } catch(NumberFormatException e) { return false; }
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

