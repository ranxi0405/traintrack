package com.doubao.traintrack;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 带在线底图的轨迹地图（自绘瓦片 + 轨迹叠加 + 拖动/缩放） */
class MapTileView extends View {
    /** 一块瓦片在屏幕上占的物理像素：按屏幕密度放大，让字号接近原生地图 App */
    static int TILE = 512;

    static void initTileSize(Context c) {
        try {
            float d = c.getResources().getDisplayMetrics().density;
            float k = Math.max(0.8f, Math.min(1.9f, d / 2f));
            TILE = Math.round(512 * k);
        } catch (Throwable ignored) {
        }
    }

    private final Paint tilePaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
    private final Paint blankPaint = new Paint();
    private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arrowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint hintPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gapPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path gapPath = new Path();
    private final Path path = new Path();
    private final Path path2 = new Path();
    private final Path arrowPath = new Path();
    private final Runnable invalidator = new Runnable() {
        @Override
        public void run() {
            invalidate();
        }
    };

    private List<TrackPoint> pts = new ArrayList<>();
    private double[] mx = new double[0];
    private double[] my = new double[0];
    private float[] kmh = new float[0];
    private boolean[] interp = new boolean[0];
    private long[] mts = new long[0];
    private long[] mtsK = new long[0];
    private boolean[] interpK = new boolean[0];
    /** 屏幕坐标缓存（轨迹绘制用，避免每帧分配） */
    private float[] px = new float[0];
    private float[] py = new float[0];

    private double lat = 39.9087;
    private double lon = 116.3975;
    private static final int MINZ = 4, MAXZ = 18;
    private int zoom = 15;
    private boolean follow = false;
    private boolean pendingFit = false;
    private int mode = TileLoader.MODE_VECTOR;
    private TileLoader loader;

    /** 自身位置（GCJ 归一化坐标） */
    private double selfMx, selfMy;
    private float selfAcc;
    private boolean hasSelf;

    /** 停站标点（车站蓝色 / 中途停车橙色），点一下弹到站、停留、发车三个时刻 */
    private java.util.List<StopMark> stopMarks = new ArrayList<>();
    private int selStop = -1;

    /** 镜头缓动：定位每秒一跳，直接赋值等于整屏平移，这里让它追一个目标点 */
    private double camTagLat, camTagLon;
    private boolean camHas;
    private long camLastMs;
    private long camTagMs;

    /** 镜头三个旋钮（设置页可调）：跟框半宽占屏比、每帧最大滑动米数、"回到我"用的缩放级别 */
    private double camFrame = 0.20;
    private double camStep = 40.0;
    private int camZoom = 15;

    private float downX, downY;
    private boolean dragging;
    private long downTime;
    private long lastTapTime;
    private float pinchStartDist;
    private int pinchStartZoom;

    MapTileView(Context c) {
        super(c);
        initTileSize(c);
        init();
    }

    private void init() {
        blankPaint.setColor(0xFFEDEBE6);
        linePaint.setStyle(Paint.Style.STROKE);
        linePaint.setStrokeCap(Paint.Cap.ROUND);
        linePaint.setStrokeJoin(Paint.Join.ROUND);
        dotPaint.setStyle(Paint.Style.FILL);
        ringPaint.setStyle(Paint.Style.STROKE);
        textPaint.setColor(0xFFB9C4D0);
        textPaint.setTextSize(dp(10f));
        textPaint.setTypeface(Typeface.DEFAULT);
        textPaint.setShadowLayer(dp(2f), 0, dp(1f), 0xCC000000);
        barPaint.setColor(0xFFFFFFFF);
        barPaint.setStrokeWidth(dp(2f));
        barPaint.setShadowLayer(dp(2f), 0, dp(1f), 0xCC000000);
        arrowPaint.setStyle(Paint.Style.STROKE);
        arrowPaint.setStrokeWidth(dp(3.4f));
        arrowPaint.setStrokeCap(Paint.Cap.ROUND);
        arrowPaint.setStrokeJoin(Paint.Join.ROUND);
        arrowPaint.setColor(0xFFFFFFFF);
        arrowPaint.setShadowLayer(dp(2.5f), 0, dp(1f), 0xAA000000);
        loader = TileLoader.get(getContext(), mode);
        setClickable(true);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    void setMode(int m) {
        if (m == mode) {
            return;
        }
        mode = m;
        loader = TileLoader.get(getContext(), mode);
        invalidate();
    }

    void setFollow(boolean f) {
        follow = f;
        invalidate();
    }

    boolean isFollow() {
        return follow;
    }

    /**
     * 设置页那三个旋钮。frameHalf：蓝点出框的判定框半宽（0.12=中间 24%、0.30=中间 60%）；
     * stepM：镜头每帧最多往蓝点挪多少米；zoomLevel：点「回到我」时至少放大到哪一级。
     */
    void setCamParams(double frameHalf, double stepM, int zoomLevel) {
        camFrame = Math.max(0.05, Math.min(0.45, frameHalf));
        camStep = Math.max(10.0, Math.min(200.0, stepM));
        camZoom = Math.max(MINZ, Math.min(MAXZ, zoomLevel));
        invalidate();
    }

    double getCamFrame() {
        return camFrame;
    }

    double getCamStep() {
        return camStep;
    }

    int getCamZoom() {
        return camZoom;
    }

    /** 更新自身位置，地图上始终画出蓝点（不再依赖是否跟随） */
    void setSelf(double la, double lo, float acc) {
        if (la == 0 && lo == 0) {
            return;
        }
        double[] gcj = Geo.wgs2gcj(la, lo);
        double nx = normX(gcj[1]);
        double ny = normY(gcj[0]);
        if (!hasSelf || Math.abs(nx - selfMx) > 1e-9 || Math.abs(ny - selfMy) > 1e-9
                || Math.abs(acc - selfAcc) > 0.5f) {
            selfMx = nx;
            selfMy = ny;
            selfAcc = acc;
            hasSelf = true;
            invalidate();
        }
    }

    boolean hasSelf() {
        return hasSelf;
    }

    void zoomIn() {
        zoom = Math.max(MINZ, Math.min(MAXZ, zoom + 1));
        invalidate();
    }

    void zoomOut() {
        zoom = Math.max(MINZ, Math.min(MAXZ, zoom - 1));
        invalidate();
    }

    /** 视野回到自身位置并开启跟随 */
    boolean centerOnSelf() {
        if (!hasSelf) {
            return false;
        }
        lat = normYToLat(selfMy);
        lon = selfMx * 360.0 - 180.0;
        camTagLat = lat;
        camTagLon = lon;
        camHas = true;
        camLastMs = SystemClock.uptimeMillis();
        camTagMs = camLastMs;
        // 缩放级别按设置走：选 15 级就落回 15 级。原来只放大不缩小，手动放大过一次以后
        // 再把设置切回 15 级，点「回到我」看着完全没反应，等于设置项失灵
        if (zoom != camZoom) {
            zoom = camZoom;
        }
        follow = true;
        invalidate();
        return true;
    }

    /** 传入 GPS 原始坐标（WGS-84），内部转成底图用的 GCJ-02。只记目标点，镜头在 onDraw 里按"蓝点出框才跟"走 */
    void setCenter(double la, double lo) {
        if (la == 0 && lo == 0) {
            return;
        }
        double[] gcj = Geo.wgs2gcj(la, lo);
        long nowMs = SystemClock.uptimeMillis();
        if (!camHas) {
            lat = gcj[0];
            lon = gcj[1];
            camTagLat = gcj[0];
            camTagLon = gcj[1];
            camHas = true;
            camLastMs = nowMs;
            camTagMs = nowMs;
            invalidate();
            return;
        }
        double jump = Geo.distance(camTagLat, camTagLon, gcj[0], gcj[1]);
        // 8 秒内一下挪出 1.5 公里：GPS 打偏，不认这个目标，免得整屏先飞过去再飞回来
        if (jump > 1500.0 && nowMs - camTagMs < 8000L) {
            return;
        }
        // 10 米以内的挪动不进镜头逻辑：蓝点自己挪就行，地图别跟着呼吸
        if (jump < 10.0) {
            return;
        }
        camTagLat = gcj[0];
        camTagLon = gcj[1];
        camTagMs = nowMs;
        if (follow) {
            invalidate();
        }
    }

    /** 立刻把镜头贴到该点：首帧、点「回到我」、切行程时用，不做缓动 */
    void setCenterNow(double la, double lo) {
        if (la == 0 && lo == 0) {
            return;
        }
        double[] gcj = Geo.wgs2gcj(la, lo);
        lat = gcj[0];
        lon = gcj[1];
        camTagLat = gcj[0];
        camTagLon = gcj[1];
        camHas = true;
        camLastMs = SystemClock.uptimeMillis();
        camTagMs = camLastMs;
        invalidate();
    }

    int getZoom() {
        return zoom;
    }

    void setPoints(List<TrackPoint> list) {
        pts = list == null ? new ArrayList<TrackPoint>() : new ArrayList<>(list);
        int n = pts.size();
        mx = new double[n];
        my = new double[n];
        kmh = new float[n];
        interp = new boolean[n];
        mts = new long[n];
        for (int i = 0; i < n; i++) {
            TrackPoint p = pts.get(i);
            double[] gcj = Geo.wgs2gcj(p.lat, p.lon);
            mx[i] = normX(gcj[1]);
            my[i] = normY(gcj[0]);
            kmh[i] = p.kmh();
            interp[i] = p.interp;
            mts[i] = p.ts;
        }
        if (pendingFit) {
            fitBounds();
        }
        invalidate();
    }

    void setStops(java.util.List<StopMark> list) {
        stopMarks = list == null ? new ArrayList<StopMark>() : new ArrayList<>(list);
        if (selStop >= stopMarks.size()) {
            selStop = -1;
        }
        invalidate();
    }

    /** 自动缩放到整条轨迹 */
    void fitBounds() {        if (mx.length == 0) {
            pendingFit = true;
            return;
        }
        if (getWidth() == 0 || getHeight() == 0) {
            pendingFit = true;
            return;
        }
        double minX = 9, maxX = -9, minY = 9, maxY = -9;
        for (int i = 0; i < mx.length; i++) {
            if (mx[i] < minX) minX = mx[i];
            if (mx[i] > maxX) maxX = mx[i];
            if (my[i] < minY) minY = my[i];
            if (my[i] > maxY) maxY = my[i];
        }
        float padX = getWidth() * 0.78f;
        float padY = getHeight() * 0.72f;
        int best = 5;
        for (int z = 17; z >= 5; z--) {
            double t = TILE * Math.pow(2, z);
            if ((maxX - minX) * t <= padX && (maxY - minY) * t <= padY) {
                best = z;
                break;
            }
        }
        zoom = best;
        lon = (minX + maxX) / 2.0 * 360.0 - 180.0;
        lat = normYToLat((minY + maxY) / 2.0);
        follow = false;
        pendingFit = false;
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (pendingFit) {
            fitBounds();
        }
    }

    // ---------- 投影 ----------

    static double normX(double lon) {
        return (lon + 180.0) / 360.0;
    }

    static double normY(double lat) {
        double s = Math.sin(Math.toRadians(lat));
        return 0.5 - Math.log((1 + s) / (1 - s)) / (4 * Math.PI);
    }

    static double normYToLat(double ny) {
        double n = Math.PI * (1 - 2 * ny);
        return Math.toDegrees(Math.atan(Math.sinh(n)));
    }

    private void panBy(float dx, float dy) {
        double t = TILE * Math.pow(2, zoom);
        double cxw = normX(lon) * t - dx;
        double cyw = normY(lat) * t - dy;
        lon = cxw / t * 360.0 - 180.0;
        lat = normYToLat(cyw / t);
        invalidate();
    }

    /** 当前可视范围（GCJ 经纬度）：{minLat, minLon, maxLat, maxLon} */
    double[] getBounds() {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {     // 地图页还没显示过，用整屏尺寸估算
            w = getResources().getDisplayMetrics().widthPixels;
            h = getResources().getDisplayMetrics().heightPixels;
        }
        double t = TILE * Math.pow(2, zoom);
        double cxw = normX(lon) * t;
        double cyw = normY(lat) * t;
        double ox = w / 2.0 - cxw;
        double oy = h / 2.0 - cyw;
        double minX = (0 - ox) / t;
        double maxX = (w - ox) / t;
        double minY = (0 - oy) / t;
        double maxY = (h - oy) / t;
        return new double[]{
                normYToLat(maxY), minX * 360 - 180,
                normYToLat(minY), maxX * 360 - 180
        };
    }

    double centerLat() {
        double[] b = getBounds();
        return (b[0] + b[2]) / 2.0;
    }

    double centerLon() {
        double[] b = getBounds();
        return (b[1] + b[3]) / 2.0;
    }

    void loadTilesBlocking() {        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        double t = TILE * Math.pow(2, zoom);
        double cxw = normX(lon) * t;
        double cyw = normY(lat) * t;
        double ox = w / 2.0 - cxw;
        double oy = h / 2.0 - cyw;
        int max = 1 << zoom;
        int x0 = (int) Math.floor(-ox / TILE);
        int x1 = (int) Math.floor((w - ox) / TILE);
        int y0 = (int) Math.floor(-oy / TILE);
        int y1 = (int) Math.floor((h - oy) / TILE);
        for (int tx = x0; tx <= x1; tx++) {
            for (int ty = y0; ty <= y1; ty++) {
                if (ty < 0 || ty >= max) {
                    continue;
                }
                int wx = ((tx % max) + max) % max;
                loader.getBlocking(loader.key(zoom, wx, ty), 4000);
            }
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w == 0 || h == 0) {
            return;
        }
        boolean tilesOn = mode != 2;
        // 镜头：原来每一帧都把镜头拖向蓝点，蓝点抖一下地图就整屏抖一下（一抽一抽的来源）。
        // 现在改成"出框才跟"：蓝点在屏幕中间 40% 的框里随便晃，镜头一动不动；
        // 晃出框了才往蓝点那边滑，滑到框边就停。真实位移到不了 800 米直接贴过去（断档重锚）。
        long animNow = SystemClock.uptimeMillis();
        if (follow && camHas && hasSelf) {
            double t0 = TILE * Math.pow(2, zoom);
            double sx = (selfMx - normX(lon)) * t0 + w / 2.0;
            double sy = (selfMy - normY(lat)) * t0 + h / 2.0;
            double dx = sx - w / 2.0;
            double dy = sy - h / 2.0;
            double boxX = w * camFrame, boxY = h * camFrame;
            if (Math.abs(dx) > boxX || Math.abs(dy) > boxY) {
                double selfLat = normYToLat(selfMy);
                double selfLon = selfMx * 360.0 - 180.0;
                double gapM = Geo.distance(lat, lon, selfLat, selfLon);
                double dtA = Math.min(0.4, Math.max(0.02, (animNow - camLastMs) / 1000.0));
                camLastMs = animNow;
                if (gapM > 800.0) {
                    lat = selfLat;              // 断档重锚：真跳了，直接贴过去
                    lon = selfLon;
                    postInvalidateDelayed(60);
                } else {
                    double k = 1.0 - Math.exp(-dtA / 0.28);
                    double step = Math.min(gapM * k, camStep);   // 每帧最多走 camStep 米，不会整屏瞬移
                    if (gapM > 0.5 && step > 0) {
                        lat += (selfLat - lat) * (step / gapM);
                        lon += (selfLon - lon) * (step / gapM);
                    }
                    postInvalidateDelayed(60);
                }
            } else {
                camLastMs = animNow;
            }
        }
        blankPaint.setColor(mode == TileLoader.MODE_SAT ? 0xFF10151B : 0xFFEDEBE6);
        canvas.drawColor(mode == TileLoader.MODE_SAT ? 0xFF10151B : 0xFFEDEBE6);
        double t = TILE * Math.pow(2, zoom);
        double cxw = normX(lon) * t;
        double cyw = normY(lat) * t;
        float ox = (float) (w / 2.0 - cxw);
        float oy = (float) (h / 2.0 - cyw);

        int tileCnt = 0, missCnt = 0;
        if (tilesOn) {
            int max = 1 << zoom;
            int x0 = (int) Math.floor(-ox / TILE);
            int x1 = (int) Math.floor((w - ox) / TILE);
            int y0 = (int) Math.floor(-oy / TILE);
            int y1 = (int) Math.floor((h - oy) / TILE);
            for (int tx = x0; tx <= x1; tx++) {
                for (int ty = y0; ty <= y1; ty++) {
                    int left = (int) (ox + tx * TILE);
                    int top = (int) (oy + ty * TILE);
                    if (ty < 0 || ty >= max) {
                        canvas.drawRect(left, top, left + TILE, top + TILE, blankPaint);
                        continue;
                    }
                    int wx = ((tx % max) + max) % max;
                    String key = loader.key(zoom, wx, ty);
                    Bitmap bm = loader.peek(key);
                    tileCnt++;
                    if (bm != null) {
                        canvas.drawBitmap(bm, null, new Rect(left, top, left + TILE, top + TILE), tilePaint);
                    } else {
                        missCnt++;
                        canvas.drawRect(left, top, left + TILE, top + TILE, blankPaint);
                        loader.request(key, invalidator);
                    }
                }
            }
        } else {
            canvas.drawColor(0xFF0B0F14);
        }

        // 轨迹：按屏幕像素抽稀（放大时保留全部细节），再用中点二次曲线画顺
        if (mx.length >= 2) {
            int n = mx.length;
            if (px.length < n) {
                px = new float[n];
                py = new float[n];
            }
            if (mtsK.length < n) {
                mtsK = new long[n];
            }
            if (interpK.length < n) {
                interpK = new boolean[n];
            }
            float minStep = dp(1.2f);
            int m = 0;
            float lastX = 0, lastY = 0;
            for (int i = 0; i < n; i++) {
                float x = (float) (mx[i] * t + ox);
                float y = (float) (my[i] * t + oy);
                long ts = i < mts.length ? mts[i] : 0L;
                boolean ip = i < interp.length && interp[i];
                if (m == 0) {
                    px[0] = x;
                    py[0] = y;
                    mtsK[0] = ts;
                    interpK[0] = ip;
                    m = 1;
                    lastX = x;
                    lastY = y;
                    continue;
                }
                float dx = x - lastX, dy = y - lastY;
                if (i < n - 1 && dx * dx + dy * dy < minStep * minStep && !ip) {
                    continue;
                }
                px[m] = x;
                py[m] = y;
                mtsK[m] = ts;
                interpK[m] = ip;
                m++;
                lastX = x;
                lastY = y;
            }
            path.reset();
            if (m == 2) {
                path.moveTo(px[0], py[0]);
                path.lineTo(px[1], py[1]);
            } else {
                buildPath(path, 0, m - 1);
            }

            // 老尾迹（淡）与新尾迹（亮）分开画，能看出"刚走过的一段"
            int split = 0;
            if (m >= 4) {
                float acc = 0;
                for (int i = m - 1; i > 0; i--) {
                    float dx = px[i] - px[i - 1], dy = py[i] - py[i - 1];
                    acc += (float) Math.sqrt(dx * dx + dy * dy);
                    if (acc >= dp(220f)) {
                        split = i - 1;
                        break;
                    }
                }
            }

            linePaint.setColor(Ui.ACCENT);
            if (split > 0) {
                // 走过的一段：白底 + 半透明青
                buildPath(path2, 0, split);
                linePaint.setColor(0xFFFFFFFF);
                linePaint.setAlpha(200);
                linePaint.setStrokeWidth(dp(7f));
                canvas.drawPath(path2, linePaint);
                linePaint.setColor(Ui.ACCENT);
                linePaint.setAlpha(210);
                linePaint.setStrokeWidth(dp(4f));
                canvas.drawPath(path2, linePaint);
            }
            // 刚走过的一段：白描边 + 亮青
            buildPath(path2, split, m - 1);
            linePaint.setColor(0xFFFFFFFF);
            linePaint.setAlpha(235);
            linePaint.setStrokeWidth(dp(10.5f));
            canvas.drawPath(path2, linePaint);
            linePaint.setColor(Ui.ACCENT);
            linePaint.setAlpha(255);
            linePaint.setStrokeWidth(dp(6.2f));
            canvas.drawPath(path2, linePaint);

            // 信号断档段：相邻两点时间差 > 5s，或其中一个点是定位漂移的推算点。
            // 这段其实是"没有定位时两点直连"，不是真走过的线，用灰色虚线压在实线上。
            boolean hasGap = false;
            gapPath.reset();
            for (int i = 1; i < m; i++) {
                boolean gap = interpK[i] || (mtsK[i] > 0 && mtsK[i - 1] > 0 && mtsK[i] - mtsK[i - 1] > 5000L);
                if (gap) {
                    hasGap = true;
                    gapPath.moveTo(px[i - 1], py[i - 1]);
                    gapPath.lineTo(px[i], py[i]);
                }
            }
            if (hasGap) {
                gapPaint.setStyle(Paint.Style.STROKE);
                gapPaint.setStrokeCap(Paint.Cap.ROUND);
                gapPaint.setColor(0xFF6B7684);
                gapPaint.setAlpha(255);
                gapPaint.setStrokeWidth(dp(5.6f));
                gapPaint.setPathEffect(new DashPathEffect(new float[]{dp(7f), dp(7f)}, 0f));
                canvas.drawPath(gapPath, gapPaint);
                gapPaint.setPathEffect(null);
            }

            // 起点、终点
            dotPaint.setColor(0xFF3FB950);
            canvas.drawCircle(px[0], py[0], dp(7f), dotPaint);
            dotPaint.setColor(0xFFFF6B6B);
            canvas.drawCircle(px[m - 1], py[m - 1], dp(7f), dotPaint);
            ringPaint.setColor(0xFFFFFFFF);
            ringPaint.setStrokeWidth(dp(2f));
            canvas.drawCircle(px[0], py[0], dp(7f), ringPaint);
            canvas.drawCircle(px[m - 1], py[m - 1], dp(7f), ringPaint);
        }

        // 停站标点：车站蓝、中途停车橙。点一下弹出到站 / 停留 / 发车三个时刻
        for (int i = 0; i < stopMarks.size(); i++) {
            StopMark sm = stopMarks.get(i);
            double[] g = Geo.wgs2gcj(sm.lat, sm.lon);
            float x = (float) (normX(g[1]) * t + ox);
            float y = (float) (normY(g[0]) * t + oy);
            if (x < -dp(30f) || x > w + dp(30f) || y < -dp(30f) || y > h + dp(30f)) {
                continue;
            }
            boolean station = sm.kind == StopMark.KIND_STATION;
            dotPaint.setColor(station ? 0xFF1E9BFF : 0xFFFFA23A);
            canvas.drawCircle(x, y, dp(6.5f), dotPaint);
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setColor(i == selStop ? 0xFFFFFFFF : 0xFF0B0F14);
            ringPaint.setStrokeWidth(dp(i == selStop ? 2.6f : 1.6f));
            canvas.drawCircle(x, y, dp(6.5f), ringPaint);
            ringPaint.setStyle(Paint.Style.FILL);
        }
        if (selStop >= 0 && selStop < stopMarks.size()) {
            drawStopBubble(canvas, w, h, t, ox, oy);
        }

        // 当前位置：蓝点 + 精度圈，不管是否跟随都画
        if (hasSelf) {            float sx = (float) (selfMx * t + ox);
            float sy = (float) (selfMy * t + oy);
            if (sx > -dp(40f) && sx < w + dp(40f) && sy > -dp(40f) && sy < h + dp(40f)) {
                double mpp = 156543.03392 * Math.cos(Math.toRadians(normYToLat(selfMy)))
                        / Math.pow(2, zoom);
                if (selfAcc > 3f && mpp > 0) {
                    float r = (float) (selfAcc / mpp);
                    r = Math.min(r, Math.max(w, h) * 1.1f);
                    ringPaint.setStyle(Paint.Style.FILL);
                    ringPaint.setColor(0x1A1E9BFF);
                    canvas.drawCircle(sx, sy, r, ringPaint);
                    ringPaint.setStyle(Paint.Style.STROKE);
                    ringPaint.setColor(0x551E9BFF);
                    ringPaint.setStrokeWidth(dp(1.2f));
                    canvas.drawCircle(sx, sy, r, ringPaint);
                }
                ringPaint.setStyle(Paint.Style.FILL);
                ringPaint.setColor(0x331E9BFF);
                canvas.drawCircle(sx, sy, dp(15f), ringPaint);

                dotPaint.setColor(0xFF1E9BFF);
                canvas.drawCircle(sx, sy, dp(7f), dotPaint);
                ringPaint.setStyle(Paint.Style.STROKE);
                ringPaint.setColor(0xFFFFFFFF);
                ringPaint.setStrokeWidth(dp(2.5f));
                canvas.drawCircle(sx, sy, dp(7f), ringPaint);

                // 前进方向的白色小箭头
                if (mx.length >= 2) {
                    int li = mx.length - 1;
                    float ax = (float) (mx[li] * t + ox) - (float) (mx[li - 1] * t + ox);
                    float ay = (float) (my[li] * t + oy) - (float) (my[li - 1] * t + oy);
                    float al = (float) Math.sqrt(ax * ax + ay * ay);
                    if (al > dp(6f)) {
                        float ux = ax / al, uy = ay / al;
                        float nx = -uy, ny = ux;
                        float tx = sx + ux * dp(21f), ty = sy + uy * dp(21f);
                        canvas.drawLine(sx + ux * dp(9f) + nx * dp(7f),
                                sy + uy * dp(9f) + ny * dp(7f), tx, ty, arrowPaint);
                        canvas.drawLine(sx + ux * dp(9f) - nx * dp(7f),
                                sy + uy * dp(9f) - ny * dp(7f), tx, ty, arrowPaint);
                    }
                }
            }
        }

        drawScale(canvas);
        if (tileCnt > 0 && missCnt * 2 >= tileCnt
                && (!TileLoader.netOkCached(getContext())
                || (TileLoader.offlineOnly && !TileLoader.topUp))) {
            drawNoTileHint(canvas, w, h);
        }
        if (tilesOn) {
            textPaint.setTextAlign(Paint.Align.RIGHT);
            canvas.drawText(mode == TileLoader.MODE_SAT ? "© 高德卫星" : "© 高德地图",
                    w - dp(8f), h - dp(8f), textPaint);
            textPaint.setTextAlign(Paint.Align.LEFT);
        }
        drawOfflineBadge(canvas, w);
    }

    /** 一大半瓦片都没有时，直接在图上说明原因，别让人对着白屏猜 */
    private void drawNoTileHint(Canvas c, int w, int h) {
        boolean off = TileLoader.offlineOnly;
        boolean net = TileLoader.netOkCached(getContext());
        String l1;
        String l2;
        if (!net) {
            l1 = "没网，这片图本地也没有";
            l2 = "连上网，或去「离线」页先下好这片";
        } else if (off && !TileLoader.topUp) {
            l1 = "严格离线，这片图没下过";
            l2 = "去「离线」页下载，或改回「离线优先」";
        } else {
            l1 = "底图还没加载出来";
            l2 = "等两秒，或检查一下手机网络";
        }
        hintPaint.setColor(0xF00B0F14);
        float bw = Math.min(w - dp(48f), dp(300f));
        float bh = dp(70f);
        float left = (w - bw) / 2f;
        float top = h * 0.30f;
        c.drawRoundRect(left, top, left + bw, top + bh, dp(12f), dp(12f), hintPaint);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setColor(0xFFFFFFFF);
        textPaint.setTextSize(dp(13f));
        c.drawText(l1, w / 2f, top + dp(28f), textPaint);
        textPaint.setColor(0xFF9FB0C0);
        textPaint.setTextSize(dp(11f));
        c.drawText(l2, w / 2f, top + dp(48f), textPaint);
        textPaint.setTextAlign(Paint.Align.LEFT);
        textPaint.setTextSize(dp(10f));
        textPaint.setColor(0xFFB9C4D0);
    }

    /** 左上角角标：仅离线 / 无网络时提示底图来自本地缓存 */
    private void drawOfflineBadge(Canvas canvas, int w) {
        String tip = null;
        if (!TileLoader.netOkCached(getContext())) {
            tip = "无网络 · 用本地底图";
        } else if (TileLoader.offlineOnly && !TileLoader.topUp) {
            tip = "严格离线底图";
        }
        if (tip == null) {
            return;
        }
        Paint p = barPaint;
        p.setAlpha(255);
        p.setStrokeWidth(0);
        p.setShadowLayer(0, 0, 0, 0);
        p.setColor(0xE00B0F14);
        float tw = textPaint.measureText(tip);
        float left = dp(10f);
        float top = dp(10f);
        canvas.drawRoundRect(left, top, left + tw + dp(14f), top + dp(20f), dp(6f), dp(6f), p);
        textPaint.setColor(0xFF22E3D0);
        canvas.drawText(tip, left + dp(7f), top + dp(14f), textPaint);
        textPaint.setColor(0xFFB9C4D0);
        p.setColor(0xFFFFFFFF);
        p.setShadowLayer(dp(2f), 0, dp(1f), 0xCC000000);
    }

    /** 点开的停站：黑底小卡片，写清到站、停了多久、发车 */
    private void drawStopBubble(Canvas c, int w, int h, double t, float ox, float oy) {
        StopMark sm = stopMarks.get(selStop);
        double[] g = Geo.wgs2gcj(sm.lat, sm.lon);
        float x = (float) (normX(g[1]) * t + ox);
        float y = (float) (normY(g[0]) * t + oy);
        String tag = sm.kind == StopMark.KIND_STATION ? "车站" : "中途停车";
        String head = sm.index + ". " + tag;
        if (sm.name != null && sm.name.trim().length() > 0) {
            head = head + " · " + sm.name.trim();
        } else if (sm.kind == StopMark.KIND_STATION) {
            head = head + " · 未命名";
        }
        String l2 = "到 " + Ui.clock(sm.arrTs) + "　停 " + stayText(sm);
        String l3;
        if (sm.ongoing()) {
            l3 = "还停着";
        } else {
            l3 = "开 " + Ui.clock(sm.depTs);
        }
        Paint tp = textPaint;
        tp.setTextAlign(Paint.Align.LEFT);
        tp.setTextSize(dp(11f));
        float tw = Math.max(tp.measureText(head), Math.max(tp.measureText(l2), tp.measureText(l3)));
        float bw = tw + dp(20f);
        float bh = dp(56f);
        float left = x - bw / 2f;
        left = Math.max(dp(6f), Math.min(w - bw - dp(6f), left));
        float top = y - bh - dp(14f);
        if (top < dp(6f)) {
            top = y + dp(14f);
        }
        hintPaint.setColor(0xF20B0F14);
        c.drawRoundRect(left, top, left + bw, top + bh, dp(9f), dp(9f), hintPaint);
        tp.setColor(sm.kind == StopMark.KIND_STATION ? 0xFF7FD1FF : 0xFFFFC27A);
        c.drawText(head, left + dp(10f), top + dp(16f), tp);
        tp.setColor(0xFFE6EDF5);
        c.drawText(l2, left + dp(10f), top + dp(33f), tp);
        tp.setColor(0xFF9FB0C0);
        c.drawText(l3, left + dp(10f), top + dp(49f), tp);
        tp.setTextSize(dp(10f));
        tp.setColor(0xFFB9C4D0);
    }

    private String stayText(StopMark sm) {
        long ms = sm.stayMs();
        long sec = Math.max(0, ms / 1000);
        if (sec >= 3600) {
            return String.format(Locale.CHINA, "%d时%d分", sec / 3600, (sec % 3600) / 60);
        }
        if (sec >= 60) {
            return String.format(Locale.CHINA, "%d分%d秒", sec / 60, sec % 60);
        }
        return sec + "秒";
    }

    /** 用中点二次曲线把点串画顺 */
    private void buildPath(Path p, int from, int to) {
        p.reset();
        if (to <= from) {
            return;
        }
        p.moveTo(px[from], py[from]);
        if (to - from == 1) {
            p.lineTo(px[to], py[to]);
            return;
        }
        for (int i = from + 1; i < to; i++) {
            float cx = (px[i] + px[i + 1]) * 0.5f;
            float cy = (py[i] + py[i + 1]) * 0.5f;
            p.quadTo(px[i], py[i], cx, cy);
        }
        p.lineTo(px[to], py[to]);
    }

    private void drawScale(Canvas canvas) {
        double metersPerPx = 156543.03392 * Math.cos(Math.toRadians(lat)) / Math.pow(2, zoom);
        double targetMeters = metersPerPx * dp(80f);
        double nice = niceDistance(targetMeters);
        float lenPx = (float) (nice / metersPerPx);
        if (lenPx < dp(18f) || lenPx > getWidth() * 0.6f) {
            return;
        }
        float x0 = dp(14f);
        float y0 = getHeight() - dp(14f);
        canvas.drawLine(x0, y0, x0 + lenPx, y0, barPaint);
        canvas.drawLine(x0, y0 - dp(4f), x0, y0 + dp(4f), barPaint);
        canvas.drawLine(x0 + lenPx, y0 - dp(4f), x0 + lenPx, y0 + dp(4f), barPaint);
        textPaint.setTextAlign(Paint.Align.LEFT);
        String label = nice >= 1000
                ? String.format(Locale.CHINA, "%.0f km", nice / 1000.0)
                : String.format(Locale.CHINA, "%.0f m", nice);
        canvas.drawText(label, x0, y0 - dp(7f), textPaint);
    }

    private static double niceDistance(double meters) {
        double[] steps = {20, 50, 100, 200, 500, 1000, 2000, 5000, 10000, 20000, 50000, 100000, 200000, 500000};
        for (double s : steps) {
            if (s >= meters) {
                return s;
            }
        }
        return 1000000;
    }

    /** 放在可滚动容器里时置 true：纵向手势交给外层滚动，横向拖动/双指缩放手势留给地图 */
    private boolean nested = false;

    void setNested(boolean b) {
        nested = b;
    }

    private static float dist(MotionEvent e) {
        float dx = e.getX(0) - e.getX(1);
        float dy = e.getY(0) - e.getY(1);
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    /** 屏幕上点到哪个停站标点（半径 22dp），没点中返回 -1 */
    private int hitStop(float sx, float sy) {
        if (stopMarks.isEmpty() || getWidth() <= 0 || getHeight() <= 0) {
            return -1;
        }
        double t = TILE * Math.pow(2, zoom);
        float ox = (float) (getWidth() / 2.0 - normX(lon) * t);
        float oy = (float) (getHeight() / 2.0 - normY(lat) * t);
        float best = dp(22f);
        int hit = -1;
        for (int i = 0; i < stopMarks.size(); i++) {
            StopMark sm = stopMarks.get(i);
            double[] g = Geo.wgs2gcj(sm.lat, sm.lon);
            float x = (float) (normX(g[1]) * t + ox);
            float y = (float) (normY(g[0]) * t + oy);
            float dx = x - sx, dy = y - sy;
            float d = (float) Math.sqrt(dx * dx + dy * dy);
            if (d < best) {
                best = d;
                hit = i;
            }
        }
        return hit;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = e.getX();
                downY = e.getY();
                downTime = System.currentTimeMillis();
                dragging = false;
                if (getParent() != null && !nested) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                if (e.getPointerCount() >= 2) {
                    pinchStartDist = dist(e);
                    pinchStartZoom = zoom;
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(true);
                    }
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                if (e.getPointerCount() >= 2 && pinchStartDist > 10f) {
                    float d = dist(e);
                    int nz = pinchStartZoom + (int) Math.round(Math.log(d / pinchStartDist) / Math.log(2));
                    nz = Math.max(4, Math.min(17, nz));
                    if (nz != zoom) {
                        zoom = Math.max(MINZ, Math.min(MAXZ, nz));
                        invalidate();
                    }
                } else {
                    float dx = e.getX() - downX;
                    float dy = e.getY() - downY;
                    if (nested && !dragging && Math.abs(dx) > dp(6f)
                            && Math.abs(dx) > Math.abs(dy) * 1.2f && getParent() != null) {
                        // 横向为主才向父容器声明接管，避免把页面纵向滑动吞掉
                        getParent().requestDisallowInterceptTouchEvent(true);
                        downX = e.getX();
                        downY = e.getY();
                        return true;
                    }
                    if (Math.abs(dx) > dp(3f) || Math.abs(dy) > dp(3f)) {
                        if (nested && !dragging && Math.abs(dy) >= Math.abs(dx)) {
                            return true; // 纵向为主：让外层滚动
                        }
                        dragging = true;
                        follow = false;
                        panBy(dx, dy);
                        downX = e.getX();
                        downY = e.getY();
                    }
                }
                return true;
            case MotionEvent.ACTION_UP:
                if (!dragging && System.currentTimeMillis() - downTime < 260) {
                    // 先看是不是点中了停站标点：命中就弹卡片，别去当双击放大
                    int hit = hitStop(e.getX(), e.getY());
                    if (hit >= 0) {
                        selStop = (selStop == hit ? -1 : hit);
                        invalidate();
                        pinchStartDist = 0;
                        if (getParent() != null) {
                            getParent().requestDisallowInterceptTouchEvent(false);
                        }
                        return true;
                    }
                    if (selStop >= 0) {
                        selStop = -1;
                        invalidate();
                    }
                    long now = System.currentTimeMillis();
                    if (now - lastTapTime < 320) {
                        zoom = Math.max(MINZ, Math.min(MAXZ, zoom + 1));
                        lastTapTime = 0;
                        invalidate();
                    } else {
                        lastTapTime = now;
                    }
                }
                pinchStartDist = 0;
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(false);
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                pinchStartDist = 0;
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(false);
                }
                return true;
            default:
                return super.onTouchEvent(e);
        }
    }
}


