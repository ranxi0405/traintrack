package com.doubao.traintrack;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 轨迹分析：清洗 → 平滑 → 隧道补点 → 里程/用时/速度 → 分段 → 停车与发车事件
 */
class TrackStats {
    // Require at least four observations spanning three seconds, independent of sampling rate.
    static final class PeakWindow {
        private final long[] times=new long[64];
        private final float[] values=new float[64];
        private int size,head;
        void clear(){size=head=0;}
        float add(long time,float value){
            if(size>0 && (time<=times[head] || time-times[head]>5000)) clear();
            head=(head+1)%64;
            times[head]=time;
            values[head]=value;
            size=Math.min(size+1,64);
            float low=value;
            for(int k=1;k<size;k++){
                int pos=(head-k+64)%64;
                low=Math.min(low,values[pos]);
                if(k>=3 && time-times[pos]>=3000) return low;
            }
            return 0;
        }
    }

    static final String REVISION="1.11.7";
    boolean flight;
    List<TrackPoint> points = new ArrayList<>();   // 处理后（含补点、速度已平滑）
    double distance;
    double estimatedDistance;                               // 米
    long durationMs;
    long movingMs;
    float maxKmh;
    float avgKmh;
    float movingAvgKmh;
    int gapCount;                                  // 丢星段数
    int interpCount;                               // 补点个数
    List<Segment> segments = new ArrayList<>();
    List<StopEvent> events = new ArrayList<>();

    static TrackStats compute(List<TrackPoint> rawIn, long windowMs) {
        return compute(rawIn, windowMs, "train");
    }

    /**
     * mode = train / car / plane。
     * 火车、汽车的物理上限是 350，所以 520 以上的单帧速度、400 米以上的单帧位移都是坏点；
     * 飞机巡航 800–900 km/h（每秒 250 米），按车的口径会被整段丢掉、最高速被压成 350，
     * 于是"平均 850、最高 350"自相矛盾。这一版按 mode 换一套口径。
     */
    static TrackStats compute(List<TrackPoint> rawIn, long windowMs, String mode) {
        boolean plane = "plane".equals(mode);
        float capK = plane ? 1150f : 520f;          // 单帧速度上限
        double frameMax = plane ? 1500.0 : 400.0;   // 单帧位移上限
        float maxCap = plane ? 1150f : 350f;        // 最高速封顶
        TrackStats s = new TrackStats();
        s.flight = plane;
        if (rawIn == null || rawIn.isEmpty()) {
            return s;
        }
        if (rawIn.size() < 2) {
            s.points.addAll(rawIn);
            return s;
        }
        if (windowMs <= 0) {
            windowMs = 5 * 60 * 1000L;
        }

        // 1. 清洗：精度太差、瞬移跳点
        ArrayList<TrackPoint> kept = new ArrayList<>();
        int jumps = 0;
        List<TrackPoint> ordered = new ArrayList<>(rawIn);
        ordered.sort((a,b) -> Long.compare(a.ts,b.ts));
        for (TrackPoint raw : ordered) {
            // Rebuild missing spans from real fixes. Old predictions can overlap new fixes.
            if (raw.interp && !raw.gap) continue;
            TrackPoint q = new TrackPoint(raw.ts, raw.lat, raw.lon, raw.alt, raw.speed,
                    raw.bearing, raw.acc, raw.interp);
            q.gap = raw.gap;
            // 精度 60 米以上、又不是补点的，一律不进统计：
            // 城市里就是它们把位置拽出一百多米再拽回来，里程和最高速全被它们刷坏
            if (!q.interp && q.acc > 60f) {
                continue;
            }
            if (!kept.isEmpty()) {
                TrackPoint prev = kept.get(kept.size() - 1);
                long dt = q.ts - prev.ts;
                if (dt <= 0) {
                    continue;
                }
                double d = Geo.distance(prev.lat, prev.lon, q.lat, q.lon);
                double v = d / (dt / 1000.0);
                if (dt < 350 || (dt < 800 && d < 1.5)) {
                    continue;               // 同一定位被重复投递的帧
                }
                // 这一帧最多能走多远：3 倍精度，或参考车速的 2.5 倍再加 30 米（高铁断档恢复也放行）
                double allow = Math.max(3.0 * Math.max(q.acc, 5f),
                        Math.max(prev.kmh(), q.kmh()) / 3.6 * (dt / 1000.0) * 2.5 + 30.0);
                // 位移速度超过物理可能（火车、汽车 500 km/h 就离谱；飞机巡航 900 必须放行）就算跳点
                if (plane) allow = flightAllowance(q.acc, Math.max(prev.kmh(), q.kmh()), dt / 1000.0);
                double vMaxMS = plane ? 330.0 : 139.0;
                if (v > vMaxMS || (d > allow && (prev.kmh()>1 || q.kmh()>1 || dt>4000))) {
                    jumps++;
                    if (jumps < 3) {
                        continue;
                    }
                    // 连续 3 个点都远离旧位置：这段中间没定位，从这儿接上就行。
                    // 千万别清空 kept —— 一清就把前面几十公里的轨迹和里程一起扔了。
                    jumps = 0;
                    q.interp = true;           // 这一跨在地图上画成灰虚线
                    q.gap = true;              // 断档重锚：跨距既不算里程，也不参与最高速
                    kept.add(q);
                    continue;
                }
                jumps = 0;
            }
            kept.add(q);
        }
        if (kept.size() < 2) {
            s.points = kept;
            return s;
        }

        // 2. 速度缺失补齐（部分机型不返回 speed），并把坏速度纠正掉
        double lastK = 0;
        for (int i = 1; i < kept.size(); i++) {
            TrackPoint p = kept.get(i);
            TrackPoint prev = kept.get(i - 1);
            long dt = p.ts - prev.ts;
            double d = Geo.distance(prev.lat, prev.lon, p.lat, p.lon);
            if(p.gap) { lastK=0; continue; }
            if (p.speed <= 0.05f && dt > 0) {
                p.speed = (float) (d / (dt / 1000.0));
            }
            // 和录制时同一套规则：速度必须和位移自洽；限幅按每秒算，断档恢复不该被压回去
            double posK = dt > 0 ? d / (dt / 1000.0) * 3.6 : 0;
            double gpsK = p.speed * 3.6;
            if (posK > 2.0 && gpsK > posK * 1.6 && gpsK - posK > Math.max(15.0, 0.25 * posK)) {
                gpsK = posK;
            }
            // 位置压根没动，GPS 却报几十上百的时速（停车等人、隧道口乱跳都这样）——以位移为准
            if (posK <= 2.0 && gpsK > 15.0) {
                gpsK = Math.max(posK, 3.0);
            }
            if (gpsK > capK) {           // 再快也是假数据（飞机档放到 1150）
                gpsK = Math.min(posK, capK);
            }
            double dvMax = Math.max(40.0, 15.0 * (dt / 1000.0));
            if (!plane && !p.gap && lastK > 1.0 && Math.abs(gpsK - lastK) > dvMax) {
                double step = Math.max(20.0, 7.5 * (dt / 1000.0));
                gpsK = Math.max(0.0, lastK + (gpsK > lastK ? step : -step));
            }
            lastK = gpsK;
            p.speed = (float) (gpsK / 3.6);
        }
        if (kept.get(0).speed <= 0.05f) {
            kept.get(0).speed = kept.get(1).speed;
        }

        // 3. 速度＝"逐帧位移速度的窗口中值"，再两遍低通
        //    1.9.8 用的是窗口两端的累计里程差，问题是长帧（14 秒才来一个点）里藏一次几百米
        //    的坐标漂移，跨距就被算成 200+ km/h，真机上 220 / 分段 304 都是这么来的。
        //    中值只看中间那一个值：单帧怎么飘都进不来，停站也不会把整段压平，两头都占。
        int n = kept.size();
        float[] fs = new float[n];       // 逐帧位移速度 km/h；<0 表示这一帧不可信
        for (int i = 0; i < n; i++) {
            fs[i] = -1f;
        }
        for (int i = 1; i < n; i++) {
            TrackPoint a = kept.get(i - 1);
            TrackPoint b = kept.get(i);
            long dt = b.ts - a.ts;
            if (b.gap || dt < 400 || dt > 4000) {
                continue;                // 断档重锚帧、超长帧（丢星）不参与，免得把跨距当速度
            }
            double d = Geo.distance(a.lat, a.lon, b.lat, b.lon);
            if (d > frameMax) {
                continue;                // 单帧挪得太远（火车 400 米 / 飞机 1500 米以上），按定位乱跳丢掉
            }
            float v = (float) (d / (dt / 1000.0) * 3.6);
            if (v <= capK) {
                fs[i] = v;
            }
        }
        final long HALF = 7000L;         // 前后各看 7 秒
        final int LIM = 150;             // 单侧最多 150 帧
        float[] vp = new float[n];       // 位移速度，km/h
        float[] buf = new float[2 * LIM + 1];
        for (int i = 0; i < n; i++) {
            TrackPoint c = kept.get(i);
            int k = 0;
            int lo = Math.max(1, i - LIM);
            int hi = Math.min(n - 1, i + LIM);
            for (int j = lo; j <= hi; j++) {
                if (Math.abs(kept.get(j).ts - c.ts) > HALF) {
                    continue;
                }
                if (fs[j] >= 0f) {
                    buf[k++] = fs[j];
                }
            }
            if (k == 0) {                // 这一带全是长帧，沿用上一帧
                vp[i] = i > 0 && !c.gap ? vp[i - 1] : 0f;
                continue;
            }
            Arrays.sort(buf, 0, k);
            vp[i] = buf[k / 2];
            // Compare path speed against net progress over a short window.
            int left=i, right=i;
            while(left>0 && !kept.get(left).gap && c.ts-kept.get(left-1).ts<=5000) left--;
            while(right+1<n && !kept.get(right+1).gap && kept.get(right+1).ts-c.ts<=5000) right++;
            TrackPoint a=kept.get(left), b=kept.get(right);
            double seconds=(b.ts-a.ts)/1000.0;
            if(seconds>=4) {
                float net=(float)(Geo.distance(a.lat,a.lon,b.lat,b.lon)*3.6/seconds);
                if (vp[i]>net*1.25f+10f) vp[i]=net;
            }
        }
        // GPS 速度先做 5 点中值去掉单帧毛刺，再和位移速度合流
        float[] gsm = new float[n];
        for (int i = 0; i < n; i++) {
            int lo = Math.max(0, i - 2);
            int hi = Math.min(n - 1, i + 2);
            float[] w = new float[hi - lo + 1];
            for (int k = 0; k < w.length; k++) {
                w[k] = kept.get(lo + k).speed * 3.6f;
            }
            Arrays.sort(w);
            gsm[i] = w[w.length / 2];
        }
        float[] sp = new float[n];
        for (int i = 0; i < n; i++) {
            float g = gsm[i];
            float ps = vp[i];
            float v;
            if (ps < 2.5f) {
                v = Math.min(g, 2.5f);                        // 位置没动：GPS 报 288 也只认 2.5
            } else {
                // 位置在动时，GPS 报 0（隧道、丢星）也不许把曲线压平；报得太离谱则按位移封顶
                v = Math.max(ps, Math.min(g, ps * 1.35f + 8f));
            }
            // Buffered fixes can arrive in a burst with compressed timestamps.
            // Prefer the receiver median when position speed alone spikes.
            if (g>3 && ps>g*1.3f+12) v=g;
            sp[i] = Math.min(capK, v);
        }
        // 正向、反向各一遍低通，再来一次三点加权：落到屏幕上的是连贯曲线，不是锯齿
        if (!plane) {
            // A short position burst must be supported by sustained motion on both sides.
            float[] original=sp.clone();
            for(int i=0;i<n;i++) {
                int k=0;
                for(int j=Math.max(0,i-LIM);j<=Math.min(n-1,i+LIM);j++)
                    if(Math.abs(kept.get(j).ts-kept.get(i).ts)<=20000L) buf[k++]=original[j];
                if(k<12) continue;
                Arrays.sort(buf,0,k);
                float median=buf[k/2];
                if(original[i]>median*1.25f+25) sp[i]=median;
            }
        }
        float ema = sp[0];
        for (int i = 0; i < n; i++) {
            if (kept.get(i).gap) {
                ema = sp[i];                 // 断档重锚点不从上一段带着速度平滑过来
            }
            ema = (i == 0) ? sp[0] : (0.45f * ema + 0.55f * sp[i]);
            sp[i] = ema;
        }
        ema = sp[n - 1];
        for (int i = n - 1; i >= 0; i--) {
            if (kept.get(i).gap) {
                ema = sp[i];
            }
            ema = (i == n - 1) ? sp[n - 1] : (0.45f * ema + 0.55f * sp[i]);
            sp[i] = ema;
        }
        float[] fin = new float[n];
        for (int i = 0; i < n; i++) {
            float a2 = sp[Math.max(0, i - 1)];
            float b2 = sp[Math.min(n - 1, i + 1)];
            fin[i] = 0.25f * a2 + 0.5f * sp[i] + 0.25f * b2;
        }
        for (int i = 0; i < n; i++) {
            kept.get(i).speed = fin[i] / 3.6f;
        }

        // 3.5 低速兜底：手机 GPS 在 8 km/h 以下基本报 0，逐帧位移又被 ±5 米噪声吃掉，
        // 于是"车在溜、人在走，仪表盘一直 0"。低速段改用 16 秒窗口的累计位移判：
        // 5 km/h 走 16 秒 = 22 米，噪声摊薄后看得清；真停车 16 秒内挪不出 2.5 km/h 的量，仍旧是 0。
        for (int i = 0; i < n; i++) {
            TrackPoint c = kept.get(i);
            int j0 = i;
            int j1 = i;
            while (j0 > 0 && c.ts - kept.get(j0 - 1).ts <= 8000L) {
                j0--;
            }
            while (j1 < n - 1 && kept.get(j1 + 1).ts - c.ts <= 8000L) {
                j1++;
            }
            long span = kept.get(j1).ts - kept.get(j0).ts;
            if (span < 6000L) {
                continue;
            }
            double d = Geo.distance(kept.get(j0).lat, kept.get(j0).lon, kept.get(j1).lat, kept.get(j1).lon);
            float win = (float) (d / (span / 1000.0) * 3.6);
            float cur = c.kmh();
            if (cur >= 12f || win < 2.5f || win > 12f) {
                continue;
            }
            if (win > cur) {
                c.speed = win / 3.6f;
            }
        }

        // 4. 隧道 / 山区丢星补点（5 秒 ~ 180 秒的断档按 2 秒间隔线性插值）
        ArrayList<TrackPoint> pts = new ArrayList<>();
        pts.add(kept.get(0));
        for (int i = 1; i < n; i++) {
            TrackPoint prev = kept.get(i - 1);
            TrackPoint cur = kept.get(i);
            long dt = cur.ts - prev.ts;
            boolean moving = prev.kmh() > 3f || cur.kmh() > 3f;
            // 断档重锚仅在两端速度、位移与时间相符时补点。
            // 两头只要有一头是停着或慢走，说明这段可能真停过，不补，免得把停车画成行车。
            double spanSpeed = Geo.distance(prev.lat,prev.lon,cur.lat,cur.lon)*3600.0/dt;
            boolean bridge = (!cur.gap || (prev.kmh()>20 && cur.kmh()>20))
                    && spanSpeed <= Math.min(capK, Math.max(prev.kmh(),cur.kmh())*1.6+20);
            if (dt>5000 && (!bridge || dt>180000 || !moving)) {cur.gap=true; s.gapCount++;}
            if (dt > 5000 && dt <= 180000 && moving && bridge) {
                s.gapCount++;
                int steps = (int) Math.ceil(dt / 2000.0);
                double dLat = cur.lat - prev.lat;
                double dLon = cur.lon - prev.lon;
                double dAlt = cur.alt - prev.alt;
                float dBear = (float) Geo.bearing(prev.lat, prev.lon, cur.lat, cur.lon);
                for (int k = 1; k < steps; k++) {
                    double f = k / (double) steps;
                    pts.add(new TrackPoint(
                            prev.ts + (long) (dt * f),
                            prev.lat + dLat * f,
                            prev.lon + dLon * f,
                            prev.alt + dAlt * f,
                            prev.speed + (cur.speed - prev.speed) * (float) f,
                            dBear,
                            Math.max(prev.acc, cur.acc),
                            true));
                    s.interpCount++;
                }
                cur.gap=false;
            }
            pts.add(cur);
        }
        s.points = pts;

        // 5. 里程、用时、速度
        long t0 = pts.get(0).ts;
        long t1 = pts.get(pts.size() - 1).ts;
        s.durationMs = Math.max(0, t1 - t0);
        double dist = 0;
        long moving = 0;
        PeakWindow peak=new PeakWindow();
        float[] vq = new float[pts.size()];
        double[] accepted = new double[pts.size()];
        float[] vrun = new float[pts.size()];
        for (int i = 1; i < pts.size(); i++) {
            TrackPoint a = pts.get(i - 1);
            TrackPoint b = pts.get(i);
            double d = Geo.distance(a.lat, a.lon, b.lat, b.lon);
            long dt = b.ts - a.ts;
            // 这一帧理论最多能走多远，超出的不计里程（还没滤干净的跳点）
            double allow = Math.max(30.0, Math.max(a.kmh(), b.kmh()) / 3.6 * (dt / 1000.0) * 2.0 + 25.0);
            boolean estimate=(a.interp && !a.gap) || b.interp || dt>5000;
            if (b.gap || d < 0.6 || d > allow) d=0;
            if (estimate) s.estimatedDistance+=d;
            accepted[i]=d;
            dist += d;
            // 速度要和位移对得上：位置没挪却报高速的，一律按位移算，别让它顶成最高速
            float vKmh = b.kmh();
            if (dt > 0) {
                float posKmh = (float) (d / (dt / 1000.0) * 3.6);
                if (vKmh > posKmh * 1.6f + 12f) {
                    vKmh = posKmh;
                }
            }
            if (!b.gap && vKmh >= 5f) {
                moving += dt;
            }
            vq[i] = vKmh;
            if (estimate || b.gap) {peak.clear(); continue;}
            vrun[i]=peak.add(b.ts,vKmh);
        }
        float maxK = 0;
        for (int i = 0; i < pts.size(); i++) {
            if (vrun[i] > maxK) {
                maxK = vrun[i];
            }
        }
        // 兜底：整趟绝大部分时间都在慢慢走，却冒出个 250 以上的"四帧峰值"，多半是 GPS 报速度乱跳，
        // 压到 95 分位（真高铁 p95 本身就在 250 以上，不会被误伤）
        if (maxK > 250f && pts.size() > 30) {
            float[] cp = Arrays.copyOfRange(vq, 1, pts.size());
            Arrays.sort(cp);
            float p95 = cp[(int) ((cp.length - 1) * 0.95)];
            if (p95 * 4f < maxK) {
                maxK = p95;
            }
        }
        s.distance = dist;
        s.movingMs = moving;
        // 物理上限：火车最高 350（京沪复兴号），汽车也不会更高；飞机档按 1150 封（客机巡航 900 上下）。
        // 旧档案（1.10.0 那代）里 402.9 这种坏帧，回看时也就被压在 350，不再当成"最高速"往外报。
        s.maxKmh = Math.min(maxCap, maxK);
        s.avgKmh = s.durationMs > 0 ? (float) (dist / (s.durationMs / 1000.0) * 3.6) : 0f;
        s.movingAvgKmh = moving > 0 ? (float) (dist / (moving / 1000.0) * 3.6) : 0f;
        // 平均按位移累计算、峰值按帧算：偶尔峰值少了一帧，屏幕上就会出现"平均 > 最高"这种自相矛盾
        if (s.movingAvgKmh > s.maxKmh && s.estimatedDistance==0 && moving>=4000 && s.maxKmh>0) {
            s.maxKmh = Math.min(maxCap, s.movingAvgKmh);
        }

        // 6. 分段（默认 5 分钟）
        Segment seg = new Segment();
        seg.startTs = t0;
        double segDist = 0;
        float segMax = 0;
        for (int i = 1; i < pts.size(); i++) {
            TrackPoint b = pts.get(i);
            double d = accepted[i];
            segDist+=d;
            segMax=Math.max(segMax,Math.min(s.maxKmh,vrun[i]));
            if (b.ts - seg.startTs >= windowMs && i<pts.size()-1) {
                seg.endTs = b.ts;
                seg.distance = segDist;
                seg.maxKmh = segMax;
                long segDur = b.ts - seg.startTs;
                seg.avgKmh = segDur > 0 ? (float) (segDist / (segDur / 1000.0) * 3.6) : 0f;
                s.segments.add(seg);
                seg = new Segment();
                seg.startTs = b.ts;
                segDist = 0;
                segMax = 0;
            }
        }
        seg.endTs = t1;
        seg.distance = segDist;
        seg.maxKmh = segMax;
        long lastDur = Math.max(1, t1 - seg.startTs);
        seg.avgKmh = (float) (segDist / (lastDur / 1000.0) * 3.6);
        s.segments.add(seg);

        if (plane) return s;

        // Keep inferred stops separate across unobserved periods.
        long dwell="car".equals(mode) ? 30000L : 90000L;
        long stopBegin = -1;
        int stopIdx = -1;
        for (int i = 0; i < pts.size(); i++) {
            TrackPoint p = pts.get(i);
            if(p.gap || p.interp) {
                stopBegin=-1;stopIdx=-1;continue;
            }
            boolean slow = p.kmh() < 3f;
            if (slow) {
                if (stopBegin < 0) {
                    stopBegin = p.ts;
                    stopIdx = i;
                }
            } else if (stopBegin >= 0) {
                long dur = p.ts - stopBegin;
                if (dur >= dwell) {
                    StopEvent e = new StopEvent();
                    e.kind = StopEvent.KIND_STOP;
                    e.ts = stopBegin;
                    e.durationMs = dur;
                    e.lat = pts.get(stopIdx).lat;
                    e.lon = pts.get(stopIdx).lon;
                    s.events.add(e);

                    StopEvent d2 = new StopEvent();
                    d2.kind = StopEvent.KIND_DEPART;
                    d2.ts = p.ts;
                    d2.lat = p.lat;
                    d2.lon = p.lon;
                    s.events.add(d2);
                }
                stopBegin = -1;
                stopIdx = -1;
            }
        }
        if (stopBegin >= 0) {
            long dur = pts.get(pts.size() - 1).ts - stopBegin;
            if (dur >= dwell) {
                StopEvent e = new StopEvent();
                e.kind = StopEvent.KIND_STOP;
                e.ts = stopBegin;
                e.durationMs = dur;
                e.lat = pts.get(stopIdx).lat;
                e.lon = pts.get(stopIdx).lon;
                s.events.add(e);
            }
        }

        // 7.5 站台上下车走动会被当成"发车"，人回到车厢又停在同一处：
        // 同一位置 5 分钟内二次停车，其实就是一次停站，并成一条（否则一趟车会报出两次停站）
        for (int i = 0; i + 2 < s.events.size(); i++) {
            StopEvent a = s.events.get(i);
            if (a.kind != StopEvent.KIND_STOP) {
                continue;
            }
            StopEvent dep = s.events.get(i + 1);
            if (dep.kind != StopEvent.KIND_DEPART) {
                continue;
            }
            StopEvent b = s.events.get(i + 2);
            if (b.kind != StopEvent.KIND_STOP) {
                continue;
            }
            long gapMs = b.ts - dep.ts;
            double dm = Geo.distance(a.lat, a.lon, b.lat, b.lon);
            if ("car".equals(mode) ? gapMs<=45000L && dm<=60 : gapMs<=300000L && dm<=350) {
                if (i + 3 < s.events.size() && s.events.get(i + 3).kind == StopEvent.KIND_DEPART) {
                    dep.ts = s.events.get(i + 3).ts;
                    s.events.remove(i + 3);
                    s.events.remove(i + 2);
                    a.durationMs = dep.ts - a.ts;
                } else {
                    s.events.remove(i + 2);
                    s.events.remove(i + 1);
                    a.durationMs = Math.max(0, t1 - a.ts);
                }
                i--;
            }
        }

        return s;
    }

    static double flightAllowance(double accuracy, double speed, double seconds) {
        return Math.max(3.0 * accuracy, Math.max(speed, 900.0) / 3.6 * seconds * 3.0 + 300.0);
    }

    int stopCount() {
        int c = 0;
        for (StopEvent e : events) {
            if (e.kind == StopEvent.KIND_STOP) {
                c++;
            }
        }
        return c;
    }
}
