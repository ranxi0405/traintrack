"""从真机 CSV 造两个坏样本，验证清洗能不能把假高速挡住。
1) fake_speed.csv：位置不动，速度列写成 288 km/h（停车时 GPS 乱报）
2) teleport.csv：中间 40 帧瞬移到 20 公里外再回来，速度也写 288
"""
src = r'I:\dev\traintrack\tools\csv\car.csv'
rows = []
with open(src, encoding='utf-8-sig') as f:
    for line in f:
        if line.startswith('#') or line.startswith('时间'):
            continue
        rows.append(line.rstrip('\n').split(','))
print('rows', len(rows))

a = [r[:] for r in rows]
lat0, lon0 = a[400][1], a[400][2]
for i in range(400, 460):
    a[i][1] = lat0
    a[i][2] = lon0
    a[i][4] = '288.0'
with open(r'I:\dev\traintrack\tools\csv\fake_speed.csv', 'w', encoding='utf-8-sig', newline='') as f:
    f.write('时间,纬度,经度,海拔(米),速度(km/h),方位角,精度(米),补点\n')
    for r in a:
        f.write(','.join(r) + '\n')

b = [r[:] for r in rows]
for i in range(400, 440):
    b[i][1] = str(float(b[i][1]) + 0.18)
    b[i][4] = '288.0'
with open(r'I:\dev\traintrack\tools\csv\teleport.csv', 'w', encoding='utf-8-sig', newline='') as f:
    f.write('时间,纬度,经度,海拔(米),速度(km/h),方位角,精度(米),补点\n')
    for r in b:
        f.write(','.join(r) + '\n')
print('done')
