#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
生成 GymBuddy 手环快应用的桌面图标（192x192，Vela 官方要求的尺寸）。

图标不是随手画的：形状、渐变、描边全部照抄手机版 gymbuddy 工程
（app/src/main/res/drawable/ic_launcher_foreground.xml）里的矢量数据 ——
中间银色杆 + 左右各两片"冰川蓝"渐变杠铃片，保证手环图标和手机 App 一致。

用法：
    python tools/make-icon.py [原版工程目录]
默认原版工程目录：C:\\Users\\ted\\Desktop\\project\\gymbuddy
产物：src/common/logo.png（192x192，深色圆底 + 原版杠铃）
"""

import os
import sys

from PIL import Image, ImageDraw

DEFAULT_PROJECT = r"C:\Users\ted\Desktop\project\gymbuddy"
OUT = os.path.join("src", "common", "icon.png")

# 手环图标画布：96x96。Vela manifest 文档写 192x192，但 8 Pro 真机上
# 192 会被桌面按原尺寸铺进宫格（占 2×2/3×3 格），其他正常显示成 1×1 的
# 三方快应用用的都是 96×96 —— 以真机为准。
SIZE = 96
SS = 4

# 灰色圆底：手环桌面是纯黑，纯黑/近黑的圆底会和背景糊在一起、显脏；
# 中灰圆把图标轮廓立起来，蓝杠铃在灰底上对比也够。别改回深色。
BG_COLOR = (84, 92, 103, 255)  # #545C67

# 原版矢量（24 单位坐标系，ic_launcher_foreground.xml 里的 group）
# 杠铃整体 x: 2 -> 22, y: 7.6 -> 16.4
GLYPH_X0, GLYPH_X1 = 2.0, 22.0
GLYPH_Y0, GLYPH_Y1 = 7.6, 16.4
GLYPH_W_RATIO = 0.80  # 杠铃占图标的宽度比例（96px 下略放大，太瘦会发糊）

SILVER_STOPS = [(0.0, "#F0F4F7"), (0.45, "#B9C4CD"), (1.0, "#7A8792")]
BLUE_STOPS = [(0.0, "#A8E6FF"), (0.45, "#5CC8FF"), (1.0, "#2B82C4")]

# (x0, y0, x1, y1, radius, fills, stroke_color, stroke_w, highlights)
SHAPES = [
    # 中间杆：不锈钢银色
    (7.0, 11.0, 17.0, 13.0, 0.5, SILVER_STOPS, "#5A6670", 0.4, [
        (7.3, 11.2, 16.7, 11.7, 0.25, 0.7),
    ]),
    # 内侧铃片（左右）
    (5.2, 7.6, 7.0, 16.4, 0.6, BLUE_STOPS, "#1F6AA5", 0.5, [
        (5.5, 8.0, 6.7, 8.5, 0.25, 0.5),
    ]),
    (17.0, 7.6, 18.8, 16.4, 0.6, BLUE_STOPS, "#1F6AA5", 0.5, [
        (17.3, 8.0, 18.5, 8.5, 0.25, 0.5),
    ]),
    # 外侧铃片（左右）
    (2.0, 9.0, 4.6, 15.0, 0.8, BLUE_STOPS, "#1F6AA5", 0.5, [
        (2.4, 9.4, 4.2, 10.0, 0.3, 0.5),
    ]),
    (19.4, 9.0, 22.0, 15.0, 0.8, BLUE_STOPS, "#1F6AA5", 0.5, [
        (19.8, 9.4, 21.6, 10.0, 0.3, 0.5),
    ]),
]


def hex2rgba(s, alpha=255):
    s = s.lstrip("#")
    r, g, b = int(s[0:2], 16), int(s[2:4], 16), int(s[4:6], 16)
    return (r, g, b, alpha)


def lerp(c1, c2, t):
    return tuple(round(a + (b - a) * t) for a, b in zip(c1, c2))


def gradient_columns(w, h, stops):
    """垂直渐变：每行按 stops(0..1) 插值，返回整块 w x h 的 RGBA 图。"""
    img = Image.new("RGBA", (w, h))
    px = img.load()
    for y in range(h):
        t = y / max(1, h - 1)
        for (off1, c1), (off2, c2) in zip(stops, stops[1:]):
            if t <= off2 or (off2 == 1.0 and t >= off2):
                tt = 0.0 if off2 == off1 else (t - off1) / (off2 - off1)
                tt = min(1.0, max(0.0, tt))
                color = lerp(hex2rgba(c1), hex2rgba(c2), tt)
                break
        else:
            color = hex2rgba(stops[-1][1])
        for x in range(w):
            px[x, y] = color
    return img


def main():
    canvas = SIZE * SS
    # 杠铃在 24 单位坐标系 -> 图标像素
    unit = canvas * GLYPH_W_RATIO / (GLYPH_X1 - GLYPH_X0)
    cx = canvas / 2
    cy = canvas / 2

    icon = Image.new("RGBA", (canvas, canvas), (0, 0, 0, 0))
    draw = ImageDraw.Draw(icon)
    # 深色圆底
    draw.ellipse([0, 0, canvas - 1, canvas - 1], fill=BG_COLOR)

    def to_px(x, y):
        return (cx + (x - 12.0) * unit, cy + (y - 12.0) * unit)

    for x0, y0, x1, y1, r, stops, stroke, sw, highlights in SHAPES:
        px0, py0 = to_px(x0, y0)
        px1, py1 = to_px(x1, y1)
        w, h = int(round(px1 - px0)), int(round(py1 - py0))
        radius = int(r * unit)
        # 渐变填充
        grad = gradient_columns(w, h, stops)
        mask = Image.new("L", (w, h), 0)
        ImageDraw.Draw(mask).rounded_rectangle(
            [0, 0, w - 1, h - 1], radius=radius, fill=255
        )
        icon.paste(grad, (int(round(px0)), int(round(py0))), mask)
        # 描边
        draw.rounded_rectangle(
            [px0, py0, px1, py1],
            radius=radius,
            outline=hex2rgba(stroke),
            width=max(1, int(round(sw * unit))),
        )
        # 高光（半透明白条）
        for hx0, hy0, hx1, hy1, hr, alpha in highlights:
            hpx0, hpy0 = to_px(hx0, hy0)
            hpx1, hpy1 = to_px(hx1, hy1)
            draw.rounded_rectangle(
                [hpx0, hpy0, hpx1, hpy1],
                radius=int(hr * unit),
                fill=hex2rgba("#FFFFFF", int(255 * alpha)),
            )

    icon = icon.resize((SIZE, SIZE), Image.LANCZOS)
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    icon.save(OUT, "PNG")
    print("已生成", OUT, icon.size)


if __name__ == "__main__":
    os.chdir(os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
    main()
