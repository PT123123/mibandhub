#!/usr/bin/env python3
"""生成设计画布、参考线与配色板（126×294，Mi Band 5）。

产出到 design/：
  blank_126x294.png   1:1 透明空白画布（直接导入 PS / Aseprite / Figma / Krita）
  canvas_126x294.png  1:1 深色底 + 安全区参考线（可直接当表盘背景底图）
  guide_overlay.png   1:1 透明参考线叠加层（叠在任意设计稿上检查排版）
  layout_guide_3x.png 3:1 放大带文字标注的布局速查图
  palette.png         13 组现成配色板（含 HEX）
"""
from __future__ import annotations

import os
import sys

try:
    from PIL import Image, ImageDraw, ImageFont
except ImportError:
    import glob
    import subprocess
    for py in glob.glob(os.path.expanduser("~/.workbuddy/binaries/python/envs/*/Scripts/python.exe")):
        if os.path.abspath(py) != os.path.abspath(sys.executable):
            sys.exit(subprocess.run([py, __file__] + sys.argv[1:]).returncode)
    raise SystemExit("需要 Pillow")

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DESIGN = os.path.join(ROOT, "design")
W, H = 126, 294
S = 3

COLORS = [
    ("冰蓝",   (90, 200, 255),  (10, 13, 20),  (238, 246, 252), (150, 175, 195), (70, 100, 125)),
    ("玫红",   (255, 107, 138), (18, 10, 14),  (250, 235, 240), (205, 150, 168), (130, 80, 95)),
    ("橙阳",   (255, 154, 61),  (20, 16, 10),  (252, 242, 228), (210, 170, 130), (140, 105, 80)),
    ("森绿",   (123, 201, 111), (10, 18, 12),  (236, 248, 236), (150, 185, 158), (80, 120, 92)),
    ("青瓷",   (143, 214, 200), (12, 18, 16),  (210, 240, 232), (170, 205, 195), (95, 135, 125)),
    ("石墨",   (184, 196, 208), (16, 19, 24),  (225, 230, 238), (165, 175, 188), (105, 115, 128)),
    ("樱粉",   (245, 168, 192), (20, 13, 17),  (248, 232, 238), (210, 168, 184), (140, 95, 112)),
    ("葡紫",   (177, 140, 255), (15, 12, 20),  (240, 234, 250), (180, 165, 215), (115, 98, 150)),
    ("暗金",   (232, 193, 90),  (20, 17, 10),  (245, 235, 210), (200, 180, 140), (135, 115, 80)),
    ("天青",   (111, 195, 255), (10, 16, 24),  (232, 242, 250), (150, 185, 215), (70, 105, 140)),
    ("珊瑚",   (255, 127, 102), (23, 15, 13),  (252, 238, 232), (215, 160, 145), (145, 90, 78)),
    ("薰衣草", (195, 166, 255), (18, 15, 26),  (242, 236, 252), (190, 175, 220), (120, 105, 155)),
    ("酒红",   (224, 72, 90),   (22, 10, 14),  (248, 230, 235), (210, 145, 158), (140, 70, 85)),
]

# 参考区域：(名称, x0, y0, x1, y1, 颜色)
ZONES = [
    ("横向电量 + 84% + 蓝牙", 6, 4, 120, 34, (255, 154, 61, 255)),
    ("时间 24h 左右排 HH:MM", 6, 42, 122, 104, (90, 200, 255, 255)),
    ("星期 + 月 . 日", 8, 122, 122, 150, (195, 166, 255, 255)),
    ("天气图标 + 当前/最高/最低温", 8, 156, 122, 224, (123, 201, 111, 255)),
    ("昨睡 / 今起（借 Sunset/Alarm 槽）", 8, 230, 118, 288, (255, 107, 138, 255)),
]


def fnt(size: int):
    for name in ("msyh.ttc", "consola.ttf"):
        try:
            return ImageFont.truetype(f"C:/Windows/Fonts/{name}", size)
        except OSError:
            pass
    return ImageFont.load_default()


def draw_guides(img: Image.Image, scale: int = 1, labels: bool = False) -> None:
    d = ImageDraw.Draw(img)
    s = scale
    grid = (120, 120, 120, 45)
    safe = (90, 200, 255, 150)

    # 10px 网格
    for x in range(0, W, 10):
        d.line((x * s, 0, x * s, H * s), fill=grid, width=1)
    for y in range(0, H, 10):
        d.line((0, y * s, W * s, y * s), fill=grid, width=1)

    # 圆角安全区（屏幕可见范围）
    d.rounded_rectangle((2 * s, 2 * s, (W - 3) * s, (H - 3) * s),
                        radius=14 * s, outline=safe, width=max(1, s))
    d.rounded_rectangle((6 * s, 6 * s, (W - 7) * s, (H - 7) * s),
                        radius=10 * s, outline=(90, 200, 255, 90), width=1)

    # 中心十字
    d.line(((W // 2) * s, 0, (W // 2) * s, H * s), fill=(255, 255, 255, 40), width=1)
    d.line((0, (H // 2) * s, W * s, (H // 2) * s), fill=(255, 255, 255, 40), width=1)

    # 组件区域
    for name, x0, y0, x1, y1, col in ZONES:
        c = col[:3] + (150,)
        d.rectangle((x0 * s, y0 * s, x1 * s, y1 * s), outline=c, width=max(1, s))
        if labels:
            d.text((x0 * s + 4 * s, y0 * s + 2 * s), name, font=fnt(11 * s), fill=col)

    if labels:
        d.text((6 * s, 34 * s), "冒号 x=61", font=fnt(9 * s), fill=(90, 200, 255, 230))
        d.text((6 * s, 156 * s), "天气分隔线 y=156", font=fnt(9 * s), fill=(90, 200, 255, 230))


def make_palette() -> None:
    cw, ch = 240, 56
    img = Image.new("RGBA", (cw * 2 + 30, 44 + ch * 7 + 20), (18, 20, 26, 255))
    d = ImageDraw.Draw(img)
    d.text((16, 12), "Mi Band 5 表盘配色板（accent / bg / big / small / dim）",
           font=fnt(15), fill=(235, 240, 248, 255))
    for i, (name, accent, bg, big, small, dim) in enumerate(COLORS):
        x = 15 + (i % 2) * (cw + 10)
        y = 44 + (i // 2) * ch
        d.rectangle((x, y, x + cw, y + ch - 6), fill=bg + (255,), outline=(60, 66, 76, 255))
        for j, c in enumerate((accent, big, small, dim)):
            d.rectangle((x + 6 + j * 28, y + 6, x + 30 + j * 28, y + ch - 12), fill=c + (255,))
        d.text((x + 126, y + 8), name, font=fnt(13), fill=big + (255,))
        d.text((x + 126, y + 26), "#%02X%02X%02X" % accent, font=fnt(10), fill=small + (255,))
    img.save(os.path.join(DESIGN, "palette.png"))


def main() -> None:
    os.makedirs(DESIGN, exist_ok=True)
    Image.new("RGBA", (W, H), (0, 0, 0, 0)).save(os.path.join(DESIGN, "blank_126x294.png"))

    overlay = Image.new("RGBA", (W, H), (0, 0, 0, 0))
    draw_guides(overlay, 1, False)
    overlay.save(os.path.join(DESIGN, "guide_overlay.png"))

    canvas = Image.new("RGBA", (W, H), (11, 14, 19, 255))
    draw_guides(canvas, 1, False)
    canvas.save(os.path.join(DESIGN, "canvas_126x294.png"))

    guide3x = Image.new("RGBA", (W * S, H * S), (14, 17, 23, 255))
    draw_guides(guide3x, S, True)
    guide3x.save(os.path.join(DESIGN, "layout_guide_3x.png"))

    make_palette()
    print("design/ 已生成 5 张画布与参考图")


if __name__ == "__main__":
    main()
