# -*- coding: utf-8 -*-
"""生成"模拟行程"CSV：格式与 App 导出的完全一致（时间,纬度,经度,海拔,速度,方位角,精度,补点），
但坐标是一条虚构的直线走廊，跟任何真实行程无关。发布到公开仓库的示例数据都由它生成。

用法：python gen_sample.py 输出目录
"""
import math, os, random, sys, io
from datetime import datetime, timedelta

random.seed(20261217)

LAT0, LON0 = 30.500000, 110.500000      # 虚构起点（山里，不对应任何真实出行）
M_PER_DEG_LAT = 111320.0


def step(lat, lon, dist_m, bearing_deg):
    b = math.radians(bearing_deg)
    dn = dist_m * math.cos(b)
    de = dist_m * math.sin(b)
    lat2 = lat + dn / M_PER_DEG_LAT
    lon2 = lon + de / (M_PER_DEG_LAT * math.cos(math.radians(lat)))
    return lat2, lon2


def write(path, rows):
    with io.open(path, 'w', encoding='utf-8') as f:
        f.write(u'时间,纬度,经度,海拔(米),速度(km/h),方位角,精度(米),补点\n')
        for ts, la, lo, alt, sp, br, acc, ip in rows:
            f.write(u'%s,%.6f,%.6f,%.3f,%.3f,%.3f,%.3f,%d\n'
                    % (ts.strftime('%Y-%m-%d %H:%M:%S'), la, lo, alt, sp, br, acc, ip))


def run(kind, out_dir):
    rows = []
    ts = datetime(2026, 11, 3, 9, 0, 0)
    lat, lon = LAT0, LON0
    brg = 60.0
    # 每段：(目标速度, 持续秒, 结尾停站秒)
    if kind == 'train':
        plan = [(120, 40, 0), (260, 60, 0), (305, 180, 0), (300, 120, 0),
                (0, 320, 0), (290, 150, 0), (180, 60, 0), (60, 40, 0), (0, 200, 0)]
        acc_step = 2.2           # km/h per second
        noise_m = 6.0
    else:
        plan = [(60, 40, 0), (88, 90, 0), (0, 200, 0), (45, 30, 0), (80, 60, 0),
                (0, 260, 0), (92, 80, 0), (0, 340, 0), (70, 40, 0), (0, 180, 0)]
        acc_step = 4.0
        noise_m = 4.0
    cur = 0.0
    for target, secs, _ in plan:
        for _ in range(secs):
            if cur < target:
                cur = min(target, cur + acc_step)
            elif cur > target:
                cur = max(target, cur - acc_step * 1.4)
            v = max(0.0, cur + random.uniform(-1.2, 1.2))
            d = v / 3.6
            lat, lon = step(lat, lon, d, brg + random.uniform(-0.4, 0.4))
            jit = (0.25 + 0.03 * v) / M_PER_DEG_LAT    # 静止时抖动小：真实 GPS 停下来就是一两米
            la = lat + random.uniform(-jit, jit)
            lo = lon + random.uniform(-jit, jit)
            alt = 60.0 + random.uniform(-1.5, 1.5)
            acc = random.uniform(4.0, 12.0)
            rows.append((ts, la, lo, alt, v, brg, acc, 0))
            ts += timedelta(seconds=1)
    if kind == 'car_bad':
        # 每隔几分钟插一帧"1 秒飘 300 米"的坏点，外加一段 90 秒的丢星
        rows2 = []
        for i, r in enumerate(rows):
            if i % 400 == 200:
                bad = list(r)
                bad[1] = r[1] + 0.0027
                rows2.append(tuple(bad))
            if 900 <= i < 990:
                continue          # 丢星 90 秒
            rows2.append(r)
        rows = rows2
    path = os.path.join(out_dir, 'sample_%s.csv' % kind)
    write(path, rows)
    print('写出', path, len(rows), '行')


if __name__ == '__main__':
    out = sys.argv[1] if len(sys.argv) > 1 else '.'
    if not os.path.isdir(out):
        os.makedirs(out)
    for k in ('train', 'car', 'car_bad'):
        run(k, out)
