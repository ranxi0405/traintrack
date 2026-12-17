"""模拟"位置连着漂"的坏数据：25 秒内匀速漂出去 2 公里再跳回来，速度列也报 288。
这种最坏情况专门用来验 95 分位兜底。"""
src = r'I:\dev\traintrack\tools\csv\car.csv'
rows = []
with open(src, encoding='utf-8-sig') as f:
    for line in f:
        if line.startswith('#') or line.startswith('时间'):
            continue
        rows.append(line.rstrip('\n').split(','))

b = [r[:] for r in rows]
base_lat = float(b[400][1])
for k, i in enumerate(range(400, 425)):
    b[i][1] = str(base_lat + 0.018 * (k + 1) / 25.0)
    b[i][4] = '288.0'
with open(r'I:\dev\traintrack\tools\csv\warp.csv', 'w', encoding='utf-8-sig', newline='') as f:
    f.write('时间,纬度,经度,海拔(米),速度(km/h),方位角,精度(米),补点\n')
    for r in b:
        f.write(','.join(r) + '\n')
print('done')
