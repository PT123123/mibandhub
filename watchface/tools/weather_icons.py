"""Mi Band 5 表盘天气图标：按固件 WeatherCondition 枚举顺序自绘 26 帧。

顺序来自社区编辑器 `WatchFace.Parser` 的 `WeatherCondition` 枚举（0..25）：

    Unknown, PartlyCloudy, CloudyAndRain, CloudyAndSnow, Sunny, Cloudy,
    LightRain, LightSnow, Rain, Snow, HeavySnow, HeavyRain, SandStorm,
    SnowAndRain, Fog, Haze, Storm, VeryHeavySnow, FloatingDust, Downpour,
    Hail, HailStorm, HeavyDownpour, BlowingDust, Tornado, VeryHeavyDownpour

之前用的 Digital Codex 图标顺序是作者私有的，和固件枚举对不上，真机就会
拿「毛毛雨」去索引到扬沙/龙卷风的图 —— 这就是天气图标看着莫名其妙的原因。

每帧在 4× 画布上绘制再缩到 30×30，边缘有抗锯齿，真机上比 16×16 像素图清楚。
"""
from __future__ import annotations

from PIL import Image, ImageDraw

SIZE = 30
SS = 4  # 超采样倍数


def _new():
    return Image.new("RGBA", (SIZE * SS, SIZE * SS), (0, 0, 0, 0))


def _finish(im: Image.Image) -> Image.Image:
    return im.resize((SIZE, SIZE), Image.LANCZOS)


# ---- 坐标自动 ×SS 的小工具 ----
def _box(box):
    return [v * SS for v in box]


def _ell(d, box, **kw):
    d.ellipse(_box(box), **kw)


def _rrect(d, box, radius=0, **kw):
    d.rounded_rectangle(_box(box), radius=radius * SS, **kw)


def _line(d, xy, **kw):
    d.line([v * SS for v in xy], **kw)


def _poly(d, pts, **kw):
    d.polygon([(x * SS, y * SS) for x, y in pts], **kw)


def _cloud(d, cx, cy, w, h, color):
    """三团椭圆 + 圆角底座组成一朵云，坐标都是 30 空间。"""
    _ell(d, [cx - w * 0.42, cy - h * 0.22, cx - w * 0.04, cy + h * 0.40], fill=color)
    _ell(d, [cx - w * 0.20, cy - h * 0.62, cx + w * 0.24, cy + h * 0.02], fill=color)
    _ell(d, [cx + w * 0.04, cy - h * 0.30, cx + w * 0.42, cy + h * 0.34], fill=color)
    _rrect(d, [cx - w * 0.42, cy - h * 0.02, cx + w * 0.42, cy + h * 0.42], radius=h * 0.18, fill=color)


def _sun(d, cx, cy, r, color, rays=True):
    _ell(d, [cx - r, cy - r, cx + r, cy + r], fill=color)
    if rays:
        for dx, dy in ((1, 0), (0, 1), (0.72, 0.72), (0.72, -0.72)):
            _line(d, [cx + dx * (r + 1.2), cy + dy * (r + 1.2),
                      cx + dx * (r + 3.2), cy + dy * (r + 3.2)], fill=color, width=int(1.8 * SS))


def _drop(d, x, y, color, h=4.0):
    _line(d, [x, y, x, y + h], fill=color, width=int(1.9 * SS))
    _ell(d, [x - 1.0, y + h - 1.0, x + 1.0, y + h + 1.0], fill=color)


def _flake(d, x, y, color, r=2.0):
    for dx, dy in ((1, 0), (0, 1), (0.72, 0.72), (0.72, -0.72)):
        _line(d, [x - dx * r, y - dy * r, x + dx * r, y + dy * r],
              fill=color, width=int(1.25 * SS))


def _bolt(d, x, y, color):
    _poly(d, [(x - 1.6, y - 4.5), (x + 2.2, y - 4.5), (x - 0.4, y - 0.8),
              (x + 2.6, y - 0.8), (x - 1.6, y + 5.2), (x - 0.2, y + 1.0),
              (x - 2.8, y + 1.0)], fill=color)


def _fog(d, color, ys=(10, 15, 20), widths=(16, 18, 14)):
    for y, w in zip(ys, widths):
        _rrect(d, [15 - w / 2, y, 15 + w / 2, y + 2.2], radius=1.1, fill=color)


def _dots(d, pts, color, r=1.4):
    for x, y in pts:
        _ell(d, [x - r, y - r, x + r, y + r], fill=color)


def _swirl(d, color, offset=0.0):
    """扬沙/浮尘：三条被拉长的波浪线 + 少量点。"""
    for k, y in enumerate((12, 17, 22)):
        x0 = 6 + (offset if k % 2 else 0)
        _rrect(d, [x0, y + offset * 0.4, x0 + 14 - k * 2, y + 2.2 + offset * 0.4],
               radius=1.1, fill=color)
    _dots(d, [(7, 8), (12, 7), (20, 9), (24, 14), (9, 26), (22, 25)], color, 1.3)


def _tornado(d, color):
    for i, (y, w) in enumerate(((6, 16), (10, 13), (14, 10), (18, 7), (22, 4))):
        _ell(d, [15 - w / 2, y, 15 + w / 2, y + 2.6], fill=color)
    _rrect(d, [14.2, 24, 15.8, 27.5], radius=0.8, fill=color)


def _hail(d, pts, color):
    for x, y in pts:
        _ell(d, [x - 1.5, y - 1.5, x + 1.5, y + 1.5], outline=color, width=int(1.2 * SS))


def render(colors: dict) -> list[Image.Image]:
    """按固件枚举顺序返回 26 张 30×30 RGBA 图标。"""
    cloud = tuple(colors["big"]) + (255,)
    snow = tuple(colors["big"]) + (255,)
    rain = tuple(colors["cool"]) + (255,)
    sun = tuple(colors["warm"]) + (255,)
    gray = tuple(colors["small"]) + (255,)
    sand = tuple(colors["warm"]) + (255,)

    icons: list[Image.Image] = []

    def make(fn):
        im = _new()
        fn(ImageDraw.Draw(im))
        icons.append(_finish(im))

    # 0 Unknown：默认给「多云」，避免一个问号占着位置
    make(lambda d: (_sun(d, 9, 9, 4.5, sun), _cloud(d, 15, 16, 21, 11, cloud)))
    # 1 PartlyCloudy
    make(lambda d: (_sun(d, 9, 9, 4.8, sun), _cloud(d, 15, 16, 21, 11, cloud)))
    # 2 CloudyAndRain
    make(lambda d: (_sun(d, 9, 8, 4.2, sun), _cloud(d, 15, 15, 20, 10, cloud),
                    _drop(d, 12, 22, rain), _drop(d, 18, 24, rain)))
    # 3 CloudyAndSnow
    make(lambda d: (_sun(d, 9, 8, 4.2, sun), _cloud(d, 15, 15, 20, 10, cloud),
                    _flake(d, 12, 24, snow), _flake(d, 18, 26, snow)))
    # 4 Sunny
    make(lambda d: _sun(d, 15, 15, 7.2, sun))
    # 5 Cloudy
    make(lambda d: _cloud(d, 15, 16, 22, 12, cloud))
    # 6 LightRain
    make(lambda d: (_cloud(d, 15, 15, 21, 11, cloud), _drop(d, 15, 21, rain)))
    # 7 LightSnow
    make(lambda d: (_cloud(d, 15, 15, 21, 11, cloud), _flake(d, 15, 24, snow)))
    # 8 Rain
    make(lambda d: (_cloud(d, 15, 15, 21, 11, cloud),
                    _drop(d, 11, 21, rain), _drop(d, 19, 23, rain)))
    # 9 Snow
    make(lambda d: (_cloud(d, 15, 15, 21, 11, cloud),
                    _flake(d, 11, 24, snow), _flake(d, 19, 24, snow)))
    # 10 HeavySnow
    make(lambda d: (_cloud(d, 15, 14, 21, 10, cloud),
                    _flake(d, 8, 23, snow), _flake(d, 15, 26, snow),
                    _flake(d, 22, 23, snow)))
    # 11 HeavyRain
    make(lambda d: (_cloud(d, 15, 14, 21, 10, cloud),
                    _drop(d, 9, 21, rain), _drop(d, 15, 23, rain), _drop(d, 21, 21, rain)))
    # 12 SandStorm
    make(lambda d: _swirl(d, sand))
    # 13 SnowAndRain
    make(lambda d: (_cloud(d, 15, 14, 21, 10, cloud),
                    _drop(d, 11, 21, rain), _flake(d, 19, 24, snow)))
    # 14 Fog
    make(lambda d: _fog(d, gray))
    # 15 Haze
    make(lambda d: (_sun(d, 10, 10, 4.8, sun), _fog(d, gray, ys=(20, 24), widths=(16, 12))))
    # 16 Storm
    make(lambda d: (_cloud(d, 15, 13, 21, 10, cloud), _bolt(d, 15, 21, sun),
                    _drop(d, 9, 23, rain), _drop(d, 21, 23, rain)))
    # 17 VeryHeavySnow
    make(lambda d: (_cloud(d, 15, 13, 21, 10, cloud),
                    _flake(d, 7, 22, snow), _flake(d, 12, 25, snow),
                    _flake(d, 18, 22, snow), _flake(d, 23, 25, snow)))
    # 18 FloatingDust
    make(lambda d: (_dots(d, [(7, 9), (13, 7), (20, 9), (24, 14),
                              (9, 20), (18, 19), (13, 24), (22, 24)], sand),
                    _rrect(d, [6, 15, 24, 17], radius=1, fill=sand)))
    # 19 Downpour
    make(lambda d: (_cloud(d, 15, 13, 21, 10, cloud),
                    _drop(d, 8, 20, rain), _drop(d, 13, 22, rain),
                    _drop(d, 18, 20, rain), _drop(d, 23, 22, rain)))
    # 20 Hail
    make(lambda d: (_cloud(d, 15, 14, 21, 10, cloud),
                    _hail(d, [(10, 23), (15, 25), (20, 23)], snow)))
    # 21 HailStorm
    make(lambda d: (_cloud(d, 15, 13, 21, 10, cloud), _bolt(d, 12, 21, sun),
                    _hail(d, [(20, 23), (24, 25)], snow)))
    # 22 HeavyDownpour
    make(lambda d: (_cloud(d, 15, 12, 21, 9, cloud),
                    _drop(d, 7, 19, rain), _drop(d, 11, 21, rain), _drop(d, 15, 19, rain),
                    _drop(d, 19, 21, rain), _drop(d, 23, 19, rain)))
    # 23 BlowingDust
    make(lambda d: _swirl(d, sand, offset=1.5))
    # 24 Tornado
    make(lambda d: _tornado(d, gray))
    # 25 VeryHeavyDownpour
    make(lambda d: (_cloud(d, 15, 11, 21, 9, cloud),
                    _drop(d, 7, 18, rain), _drop(d, 11, 20, rain), _drop(d, 15, 18, rain),
                    _drop(d, 19, 20, rain), _drop(d, 23, 18, rain), _drop(d, 15, 23, rain)))

    assert len(icons) == 26, "天气图标必须正好 26 帧"
    return icons
