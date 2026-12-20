package com.doubao.traintrack;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/** 导出 GPX / CSV，保存并分享长图 */
class ExportUtil {

    static class Result {
        Uri uri;
        String display;
        boolean ok;
        String error;
    }

    static Result exportGpx(Context ctx, Trip trip, List<TrackPoint> pts) {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        sb.append("<gpx version=\"1.1\" creator=\"TrainTrack\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n");
        sb.append("<metadata><name>").append(esc(trip.name)).append("</name></metadata>\n");
        sb.append("<trk><name>").append(esc(trip.name)).append("</name><trkseg>\n");
        SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        iso.setTimeZone(TimeZone.getTimeZone("UTC"));
        for (TrackPoint p : pts) {
            sb.append("<trkpt lat=\"").append(fmt(p.lat)).append("\" lon=\"").append(fmt(p.lon)).append("\">");
            sb.append("<ele>").append(fmt(p.alt)).append("</ele>");
            sb.append("<time>").append(iso.format(new Date(p.ts))).append("</time>");
            sb.append("<speed>").append(fmt(p.speed)).append("</speed>");
            sb.append("</trkpt>\n");
        }
        sb.append("</trkseg></trk>\n</gpx>\n");
        String name = "traintrack_" + fileStamp(trip.startTs) + ".gpx";
        return writeText(ctx, name, "application/gpx+xml", sb.toString(), Environment.DIRECTORY_DOWNLOADS);
    }

    static Result exportCsv(Context ctx, Trip trip, List<TrackPoint> pts) {
        return exportCsv(ctx, trip, pts, null);
    }

    static Result exportCsv(Context ctx, Trip trip, List<TrackPoint> pts, List<StopRow> stops) {
        return exportCsv(ctx, trip, pts, stops, false);
    }

    /** raw=true 时导出库里原样存的点（没清洗），用来查数据本身有没有毛病 */
    static Result exportCsv(Context ctx, Trip trip, List<TrackPoint> pts, List<StopRow> stops, boolean raw) {
        StringBuilder sb = new StringBuilder();
        // 时间精确到毫秒：一秒内落两个定位时，只到秒就看不出先后，也没法判断是不是重复帧
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.CHINA);
        SimpleDateFormat hm = new SimpleDateFormat("HH:mm:ss", Locale.CHINA);
        int interp = 0;
        for (TrackPoint p : pts) {
            if (p.interp) {
                interp++;
            }
        }
        // 文件头写清楚这趟的来龙去脉，拿这一份文件就能自检，不用再翻数据库
        // 版本号读 APK 自己报的那个，别再写死——10 号那两份真机数据都标着"1.9.10"，其实是 1.10.0 录的，
        // 事后翻档案根本分不清是哪一代采的点
        String ver = "未知";
        try {
            ver = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Throwable ignored) {
        }
        sb.append("# 列车轨迹 ").append(ver).append('\n');
        String origin=ctx.getSharedPreferences("tt",0).getString("origin."+trip.id,"未知,未知");
        sb.append("# 录制版本与原始方式,").append(origin).append('\n');
        sb.append("# 导出版本,").append(ver).append('\n');
        sb.append("# 应用统计算法版本,").append(TrackStats.REVISION).append('\n');
        sb.append("# 行程,").append(trip.name == null ? "" : trip.name).append('\n');
        if (raw) {
            sb.append("# 口径,库里原样存的点（未清洗未补点）\n");
        }
        sb.append("# 行程开始,").append(f.format(new Date(trip.startTs))).append('\n');
        if (!pts.isEmpty()) {
            sb.append("# 首个定位点,").append(f.format(new Date(pts.get(0).ts))).append('\n');
            sb.append("# 末个定位点,").append(f.format(new Date(pts.get(pts.size() - 1).ts))).append('\n');
        }
        sb.append("# 点数,").append(pts.size()).append(",补点(推算),").append(interp).append('\n');
        sb.append("# 停站次数,").append(stops == null ? 0 : stops.size()).append('\n');
        if (stops != null && !stops.isEmpty()) {
            int k = 0;
            for (StopRow s : stops) {
                k++;
                sb.append("# 停站").append(k).append(',')
                        .append(hm.format(new Date(s.arrTs))).append(" 停,")
                        .append(s.depTs > 0 ? hm.format(new Date(s.depTs)) + " 发" : "未发车")
                        .append(",停 ").append(dur(s.stayMs()));
                if (s.name != null && s.name.length() > 0) {
                    sb.append(',').append(s.name);
                }
                sb.append('\n');
            }
        }
        sb.append("时间,纬度,经度,海拔(米),速度(km/h),方位角,精度(米),补点,断档\n");
        for (TrackPoint p : pts) {
            sb.append(f.format(new Date(p.ts))).append(',')
                    .append(fmt(p.lat)).append(',')
                    .append(fmt(p.lon)).append(',')
                    .append(fmt(p.alt)).append(',')
                    .append(fmt(p.kmh())).append(',')
                    .append(fmt(p.bearing)).append(',')
                    .append(fmt(p.acc)).append(',')
                    .append(p.interp ? "1" : "0").append(',').append(p.gap ? "1":"0").append('\n');
        }
        String name = "traintrack_" + fileStamp(trip.startTs) + ".csv";
        return writeText(ctx, name, "text/csv", "\ufeff" + sb, Environment.DIRECTORY_DOWNLOADS);
    }

    /** 时长写成 1:02:03 / 12:36 */
    private static String dur(long ms) {
        if (ms < 0) {
            ms = 0;
        }
        long s = ms / 1000;
        long h = s / 3600, m = (s % 3600) / 60, sec = s % 60;
        if (h > 0) {
            return String.format(Locale.CHINA, "%d:%02d:%02d", h, m, sec);
        }
        return String.format(Locale.CHINA, "%d:%02d", m, sec);
    }

    private static Result writeText(Context ctx, String fileName, String mime, String content, String dir) {
        Result r = new Result();
        byte[] data = content.getBytes(StandardCharsets.UTF_8);
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
                v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, dir + "/列车轨迹");
                v.put(MediaStore.MediaColumns.IS_PENDING, 1);
                ContentResolver cr = ctx.getContentResolver();
                Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri == null) {
                    r.error = "无法写入下载目录";
                    return r;
                }
                OutputStream os = cr.openOutputStream(uri);
                if (os == null) {
                    r.error = "无法打开输出流";
                    return r;
                }
                os.write(data);
                os.flush();
                os.close();
                v.clear();
                v.put(MediaStore.MediaColumns.IS_PENDING, 0);
                cr.update(uri, v, null, null);
                r.uri = uri;
                r.ok = true;
                r.display = "下载/列车轨迹/" + fileName;
                return r;
            }
            File base = new File(Environment.getExternalStoragePublicDirectory(dir), "列车轨迹");
            if (!base.exists() && !base.mkdirs()) {
                base = ctx.getExternalFilesDir(null);
            }
            File out = new File(base, fileName);
            FileOutputStream fos = new FileOutputStream(out);
            fos.write(data);
            fos.flush();
            fos.close();
            MediaScannerConnection.scanFile(ctx, new String[]{out.getAbsolutePath()}, new String[]{mime}, null);
            r.ok = true;
            r.display = out.getAbsolutePath();
            r.uri = Uri.parse("file://" + out.getAbsolutePath());
            return r;
        } catch (Exception e) {
            r.error = e.getClass().getSimpleName() + ": " + e.getMessage();
            return r;
        }
    }

    /** 保存分享长图，返回可分享的 URI */
    static Result saveShareImage(Context ctx, Bitmap bmp, Trip trip) {
        Result r = new Result();
        try {
            String fileName = "traintrack_share_" + fileStamp(trip.startTs) + ".png";
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
                v.put(MediaStore.MediaColumns.MIME_TYPE, "image/png");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/列车轨迹");
                v.put(MediaStore.MediaColumns.IS_PENDING, 1);
                ContentResolver cr = ctx.getContentResolver();
                Uri uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                if (uri == null) {
                    r.error = "无法写入相册";
                    return r;
                }
                OutputStream os = cr.openOutputStream(uri);
                if (os == null) {
                    r.error = "无法打开输出流";
                    return r;
                }
                bmp.compress(Bitmap.CompressFormat.PNG, 100, os);
                os.flush();
                os.close();
                v.clear();
                v.put(MediaStore.MediaColumns.IS_PENDING, 0);
                cr.update(uri, v, null, null);
                r.uri = uri;
                r.ok = true;
                r.display = "相册/列车轨迹/" + fileName;
                return r;
            }
            File dir = new File(ctx.getExternalFilesDir(null), "share");
            if (!dir.exists() && !dir.mkdirs()) {
                r.error = "无法创建目录";
                return r;
            }
            File out = new File(dir, fileName);
            FileOutputStream fos = new FileOutputStream(out);
            bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
            fos.flush();
            fos.close();
            r.uri = ExportProvider.uriFor(out.getName());
            r.ok = true;
            r.display = out.getAbsolutePath();
            return r;
        } catch (Exception e) {
            r.error = e.getClass().getSimpleName() + ": " + e.getMessage();
            return r;
        }
    }

    static void shareImage(Context ctx, Uri uri, String text) {
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType("image/png");
        i.putExtra(Intent.EXTRA_STREAM, uri);
        if (text != null) {
            i.putExtra(Intent.EXTRA_TEXT, text);
        }
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        Intent chooser = Intent.createChooser(i, "分享行程");
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(chooser);
    }

    private static String fileStamp(long ts) {
        return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA).format(new Date(ts));
    }

    private static String fmt(double v) {
        return String.format(Locale.US, "%.6f", v);
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
