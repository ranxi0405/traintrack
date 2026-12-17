# -*- coding: utf-8 -*-
"""造一份"真机 12:00 那趟"的坏样本：长时丢星（跨 45 分钟的帧）+ 大几十米到一公里的坐标漂移。
用法：python mkbad3.py 输入.csv 输出.csv
"""
import sys, io

src, dst = sys.argv[1], sys.argv[2]
lines = io.open(src, encoding='utf-8').read().splitlines()
head, rows = [], []
for ln in lines:
    if ln.startswith('#'):
        head.append(ln)
        continue
    if not ln.strip() or not ln.strip()[0].isdigit():
        head.append(ln)
        continue
    c = ln.split(',')
    if len(c) < 8:
        continue
    rows.append(c)

n = len(rows)
out = []
# 1) 丢掉中间 600 个点：前后两帧跨了约 10 分钟，等于丢星
drop_from, drop_to = n // 3, n // 3 + 600
# 2) 丢星之后整体平移 1200 米（0.011 度纬度），模拟"信号回来时坐标跳了一大截"
shift = 0.0
for i, c in enumerate(rows):
    if i == drop_from:
        shift = 0.011
    if drop_from <= i < drop_to:
        continue
    if shift:
        c = list(c)
        c[1] = '%.6f' % (float(c[1]) + shift)
    # 3) 另外插一帧"1 秒挪 300 米"的跳点
    if i == drop_to + 40:
        bad = list(c)
        bad[1] = '%.6f' % (float(c[1]) + 0.0027)
        out.append(','.join(bad))
    out.append(','.join(c))

with io.open(dst, 'w', encoding='utf-8') as f:
    for h in head:
        f.write(h + u'\n')
    for r in out:
        f.write(r + u'\n')
print('写入', dst, len(out), '行')
