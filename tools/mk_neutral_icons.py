# -*- coding: utf-8 -*-
"""生成中性列车图标（仓库版用）：中性列车图标 + 透明前景层。
用法：python tools\mk_neutral_icons.py   （会先备份原图到 %TEMP%\tt_icon_bak110）
"""
import os, shutil, sys
from PIL import Image, ImageDraw

ROOT = r"I:\dev\traintrack\app\src\main\res"
BAK = os.path.join(os.environ.get("TEMP", "."), "tt_icon_bak110")
DENS = [("mdpi", 48, 108), ("hdpi", 72, 162), ("xhdpi", 96, 216),
        ("xxhdpi", 144, 324), ("xxxhdpi", 192, 432)]

BG_TOP = (47, 224, 200)
BG_BOT = (14, 150, 140)


def draw_train(size, fg_only=False, glyph_ratio=0.62):
    """画一个朝前的列车：圆角车身 + 两块车窗 + 前灯 + 车头灯带"""
    s = size
    img = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)

    if not fg_only:
        # 渐变底 + 圆角
        grad = Image.new("RGB", (1, s))
        for y in range(s):
            t = y / max(1, s - 1)
            grad.putpixel((0, y), tuple(int(BG_TOP[i] * (1 - t) + BG_BOT[i] * t) for i in range(3)))
        grad = grad.resize((s, s))
        mask = Image.new("L", (s, s), 0)
        ImageDraw.Draw(mask).rounded_rectangle([0, 0, s - 1, s - 1], radius=int(s * 0.22), fill=255)
        img.paste(grad, (0, 0), mask)

    # 车身尺寸（按边长比例）
    w = s * glyph_ratio
    h = w * 0.92
    x0 = (s - w) / 2
    y0 = (s - h) / 2 + s * 0.02
    r = w * 0.16
    white = (255, 255, 255, 255)
    glass = (18, 40, 52, 255)
    d.rounded_rectangle([x0, y0, x0 + w, y0 + h], radius=r, fill=white)
    # 车顶小弧（单头高铁感）
    d.rounded_rectangle([x0 + w * 0.22, y0 - h * 0.06, x0 + w * 0.78, y0 + h * 0.10],
                        radius=w * 0.12, fill=white)
    # 两块车窗
    gw = w * 0.30
    gh = h * 0.26
    gy = y0 + h * 0.20
    d.rounded_rectangle([x0 + w * 0.12, gy, x0 + w * 0.12 + gw, gy + gh], radius=gw * 0.16, fill=glass)
    d.rounded_rectangle([x0 + w * 0.58, gy, x0 + w * 0.58 + gw, gy + gh], radius=gw * 0.16, fill=glass)
    # 车头灯带
    d.rounded_rectangle([x0 + w * 0.20, y0 + h * 0.58, x0 + w * 0.80, y0 + h * 0.70],
                        radius=h * 0.05, fill=glass)
    # 两个前灯
    ly = y0 + h * 0.80
    lr = w * 0.055
    d.ellipse([x0 + w * 0.22 - lr, ly - lr, x0 + w * 0.22 + lr, ly + lr], fill=(255, 220, 130, 255))
    d.ellipse([x0 + w * 0.78 - lr, ly - lr, x0 + w * 0.78 + lr, ly + lr], fill=(255, 220, 130, 255))
    return img


def main():
    if not os.path.isdir(ROOT):
        sys.exit("res 目录不存在：" + ROOT)
    os.makedirs(BAK, exist_ok=True)
    for name, px, fg_px in DENS:
        d = os.path.join(ROOT, "mipmap-" + name)
        if not os.path.isdir(d):
            continue
        for fn in ("ic_launcher.png", "ic_launcher_fg.png"):
            p = os.path.join(d, fn)
            if os.path.exists(p):
                shutil.copy2(p, os.path.join(BAK, "{}_{}".format(name, fn)))
        draw_train(px, fg_only=False).save(os.path.join(d, "ic_launcher.png"))
        draw_train(fg_px, fg_only=True).save(os.path.join(d, "ic_launcher_fg.png"))
    print("中性图标已写入；原图备份在", BAK)


if __name__ == "__main__":
    main()
