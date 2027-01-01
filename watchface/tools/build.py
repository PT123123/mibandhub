#!/usr/bin/env python3
"""Mi Band 5 表盘：素材生成 → wfjs 打包 → 唯一 ID 补丁 → 往返校验 → 预览图。

由 config.json 驱动，支持：左右排 24 小时制时间、中文星期+月日、横向电量条、
蓝牙状态、天气图标+当前/白天(最高)/夜间(最低)气温，以及借两个低频时间槽
（Alarm 闹钟 / Time.SunsetTimeNumber 日落）显示昨睡、今起时间。

用法：
    python tools/build.py                 # 全流程
    python tools/build.py --assets-only   # 只生成 src/ 素材和 watchface.json
    python tools/build.py --pack-only     # 只把现有 src/ 打包（手工改过 PNG 后用）

素材索引（固定，手工替换 PNG 时保持编号与尺寸）：
  0-9    时间数字      10-19  日期数字      20-29  当前气温数字
  30-39  高低温数字    40-49  电量数字      50-59  步数数字（备用）
  60-68  横向电量 9 帧 69 '%'  70 '°'  71 '-'
  72-73  蓝牙 ON/OFF   74-80  中文星期 周一..周日
  81-106 天气图标 26 帧（沿用真机验证表盘的索引顺序）
  107    背景          108    预览图
  109-118 睡眠时间数字 0-9   119 ':' 分隔符
  120-122 闹钟图标 ON / OFF / NoData
"""
from __future__ import annotations

import json
import os
import shutil
import struct
import subprocess
import sys
import tempfile
import zlib

# 自动切到带 Pillow 的 Python（用子进程而非 execv，避免输出丢失）
try:
    from PIL import Image, ImageDraw, ImageFont
except ImportError:
    import glob as _glob
    candidates = (
        _glob.glob(os.path.expanduser("~/.workbuddy/binaries/python/envs/*/Scripts/python.exe"))
        + [os.path.expanduser("~/AppData/Local/Python/bin/python.exe")]
    )
    for py in candidates:
        if os.path.isfile(py) and os.path.abspath(py) != os.path.abspath(sys.executable):
            sys.exit(subprocess.run([py, __file__] + sys.argv[1:]).returncode)
    raise SystemExit("找不到带 Pillow 的 Python，请先安装：pip install Pillow")

W, H = 126, 294
MAX_BYTES = 615 * 1024
UIHH_ID_OFFSET = 18
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, "src")
OUT = os.path.join(ROOT, "output")
CONFIG = os.path.join(ROOT, "config.json")
WEATHER_REF = os.path.join(ROOT, "design", "weather_icons")
WFJS_CLI = os.path.join(ROOT, "node_modules", "watchface-js", "dist", "commands", "index.js")

# 每个数字/图标范围都用独立的素材段 —— 真机固件对共享同一 ImageIndex 的
# ImageRange 有坑：时间 Hours/Minutes 共用一个段时，只画得出一边（实测只出分钟）。
# 参考表盘 Digital Codex 也是每个时间数字条一段。
IDX_TIME_H, IDX_TIME_M = 0, 10
IDX_MONTH, IDX_DAY = 20, 30
IDX_TEMP, IDX_HIGH, IDX_LOW = 40, 50, 60
IDX_BATNUM = 70
IDX_BED, IDX_WAKE = 80, 90
IDX_WEEK = 100
IDX_WEATHER = 107          # 107..132（26 帧）
IDX_BATBAR = 133           # 133..141（9 帧）
IDX_BT = 142               # 142..143（ON/OFF）
IDX_PCT, IDX_DEG, IDX_MINUS = 144, 145, 146
IDX_BG, IDX_PREVIEW, IDX_COLON = 147, 148, 149
IDX_ALARM_ON = 150         # 150..152（ON/OFF/NoData）
IDX_STEPS = 153            # 备用
IDX_BLANK = 163            # 1×1 全透明，给借槽 Alarm 的 On/Off/NoData 占位
TOTAL_IMAGES = 164


def rgba(c, alpha=255):
    return tuple(c[:3]) + (alpha,)


def font(cfg: dict) -> ImageFont.FreeTypeFont:
    return ImageFont.truetype(os.path.join("C:/Windows/Fonts", cfg["file"]), cfg["size"])


def glyph(ch: str, f, box: tuple[int, int], color) -> Image.Image:
    img = Image.new("RGBA", box, (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    l, t, r, b = d.textbbox((0, 0), ch, font=f)
    d.text(((box[0] - (r - l)) / 2 - l, (box[1] - (b - t)) / 2 - t), ch, font=f, fill=color)
    return img


def glyph_fit(ch: str, f, box: tuple[int, int], color) -> Image.Image:
    """把字形拉伸填满素材框（用于把时间做得又高又窄）。

    普通 glyph() 只居中不缩放，字号放大后会被素材框裁掉；表盘上的时间
    需要占满整行宽度，只能渲染后按框做非等比缩放。
    """
    tmp = Image.new("RGBA", (1, 1), (0, 0, 0, 0))
    l, t, r, b = ImageDraw.Draw(tmp).textbbox((0, 0), ch, font=f)
    w, h = max(1, r - l), max(1, b - t)
    glyph_img = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    ImageDraw.Draw(glyph_img).text((-l, -t), ch, font=f, fill=color)
    glyph_img = glyph_img.resize((box[0] - 2, box[1] - 2), Image.LANCZOS)
    out = Image.new("RGBA", box, (0, 0, 0, 0))
    out.alpha_composite(glyph_img, (1, 1))
    return out


def digit_strip(f, box, color, fit: bool = False) -> list[Image.Image]:
    make = glyph_fit if fit else glyph
    return [make(str(i), f, box, color) for i in range(10)]


def number(tl, br, image_index, alignment="CenterLeft", count=10):
    return {
        "TopLeftX": tl[0], "TopLeftY": tl[1],
        "BottomRightX": br[0], "BottomRightY": br[1],
        "Alignment": alignment, "SpacingX": 0, "SpacingY": 0,
        "ImageIndex": image_index, "ImagesCount": count,
    }


def place(x, y, image_index, count=1):
    return {"X": x, "Y": y, "ImageIndex": image_index, "ImagesCount": count}


def composite(bg, layers):
    out = bg.copy()
    for im, x, y in layers:
        out.alpha_composite(im, (int(x), int(y)))
    return out


def horizontal_battery(p, size=(24, 9)) -> list[Image.Image]:
    """9 帧横向电量条：左侧填充递增，0-1 红、2-4 橙、5-8 绿。"""
    w, h = size
    frames = []
    for i in range(9):
        img = Image.new("RGBA", (w + 2, h), (0, 0, 0, 0))
        d = ImageDraw.Draw(img)
        col = rgba(p["lowbat"]) if i < 2 else rgba(p["warm"]) if i < 5 else rgba(p["accent"])
        d.rounded_rectangle((0, 0, w - 1, h - 1), radius=3, outline=rgba(p["dim"]), width=2)
        d.rectangle((w, h // 2 - 3, w + 1, h // 2 + 2), fill=rgba(p["dim"]))
        fill_w = int((w - 6) * (i + 1) / 9)
        if fill_w > 0:
            d.rounded_rectangle((3, 3, 3 + fill_w, h - 4), radius=1, fill=col)
        frames.append(img)
    return frames


def bluetooth_icons(p, size=(16, 16)) -> list[Image.Image]:
    """蓝牙 ON / OFF 两张图。"""
    out = []
    for on in (True, False):
        img = Image.new("RGBA", size, (0, 0, 0, 0))
        d = ImageDraw.Draw(img)
        col = rgba(p["bt"]) if on else rgba(p["dim"])
        cx, cy = size[0] // 2, size[1] // 2
        d.line((cx, 2, cx, 14), fill=col, width=2)
        d.line((cx - 4, 5, cx + 4, 11), fill=col, width=2)
        d.line((cx - 4, 11, cx + 4, 5), fill=col, width=2)
        d.line((cx - 2, 3, cx, 1, cx, 15, cx - 2, 13), fill=col, width=2)
        out.append(img)
    return out


def alarm_icons(p, size=(12, 12)) -> list[Image.Image]:
    """闹钟 ON / OFF / NoData 三态图标。ON 用白色，不再跟“今起”标签一起发绿。"""
    out = []
    for col in (rgba(p["big"]), rgba(p["dim"]), rgba(p["dim"])):
        img = Image.new("RGBA", size, (0, 0, 0, 0))
        d = ImageDraw.Draw(img)
        d.ellipse((2, 4, 10, 11), outline=col, width=1)
        d.line((6, 7, 6, 5), fill=col, width=1)
        d.line((6, 7, 8, 8), fill=col, width=1)
        d.line((3, 1, 5, 3), fill=col, width=1)
        d.line((9, 1, 7, 3), fill=col, width=1)
        out.append(img)
    return out


def weather_icons(p) -> list[Image.Image]:
    """26 帧天气图标：按固件 WeatherCondition 枚举顺序自绘（见 tools/weather_icons.py）。

    之前用的 Digital Codex 图标顺序是作者私有的，和固件枚举对不上；真机拿
    当前天气码去索引就会指到扬沙/龙卷风之类的图上，看着完全莫名其妙。
    """
    import weather_icons as wi
    return [im.resize((26, 26), Image.LANCZOS) for im in wi.render(p)]


def build_assets(cfg: dict) -> None:
    from PIL import Image as _Image  # noqa: F401（触发 Pillow 已就绪）
    p = cfg["palette"]
    f = cfg["fonts"]
    l = cfg["layout"]
    e = cfg["elements"]
    pv = cfg["preview"]

    images: list[Image.Image] = [None] * TOTAL_IMAGES  # type: ignore[list-item]

    def put(idx, strip):
        for k, im in enumerate(strip):
            assert idx + k < TOTAL_IMAGES, f"素材索引越界: {idx}+{k}"
            images[idx + k] = im

    strips = {
        "time": digit_strip(font(f["time"]), tuple(f["time"]["box"]),
                            rgba(p[f["time"]["color"]]), fit=bool(f["time"].get("fit"))),
        "date": digit_strip(font(f["date"]), tuple(f["date"]["box"]), rgba(p[f["date"]["color"]])),
        "temp": digit_strip(font(f["temp"]), tuple(f["temp"]["box"]), rgba(p[f["temp"]["color"]])),
        "minmax": digit_strip(font(f["minmax"]), tuple(f["minmax"]["box"]), rgba(p["small"])),
        "high": digit_strip(font(f["high"]), tuple(f["high"]["box"]), rgba(p[f["high"]["color"]])),
        "low": digit_strip(font(f["low"]), tuple(f["low"]["box"]), rgba(p[f["low"]["color"]])),
        "bat": digit_strip(font(f["bat"]), tuple(f["bat"]["box"]), rgba(p[f["bat"]["color"]])),
        "steps": digit_strip(font(f["steps"]), tuple(f["steps"]["box"]), rgba(p[f["steps"]["color"]])),
        "sleep": digit_strip(font(f["sleep"]), tuple(f["sleep"]["box"]), rgba(p[f["sleep"]["color"]])),
    }
    # 同一个字形条可以复用外观，但写进 bin 时必须落在不同的 ImageIndex 段：
    # Hours/Minutes、Month/Day、高/低温、昨睡/今起 都各占一段。
    for key, idx in [
        ("time", IDX_TIME_H), ("time", IDX_TIME_M),
        ("date", IDX_MONTH), ("date", IDX_DAY),
        ("temp", IDX_TEMP),
        ("high", IDX_HIGH), ("low", IDX_LOW),
        ("bat", IDX_BATNUM),
        ("sleep", IDX_BED), ("sleep", IDX_WAKE),
        ("steps", IDX_STEPS),
    ]:
        put(idx, strips[key])

    put(IDX_BATBAR, horizontal_battery(p))
    colon = Image.new("RGBA", (4, 18), (0, 0, 0, 0))
    ImageDraw.Draw(colon).ellipse((1, 5, 3, 7), fill=rgba(p["small"]))
    ImageDraw.Draw(colon).ellipse((1, 12, 3, 14), fill=rgba(p["small"]))
    images[IDX_COLON] = colon
    put(IDX_ALARM_ON, alarm_icons(p))
    images[IDX_PCT] = glyph("%", font({"file": f["bat"]["file"], "size": 11}), (10, 14), rgba(p["small"]))
    # 温度度数画成上标小圆圈，避免看起来像连字符
    deg = Image.new("RGBA", (5, 5), (0, 0, 0, 0))
    ImageDraw.Draw(deg).ellipse((0, 0, 4, 4), outline=rgba(p["small"]), width=1)
    images[IDX_DEG] = deg
    images[IDX_MINUS] = glyph("-", font({"file": f["minmax"]["file"], "size": 9}), (5, 7), rgba(p["small"]))
    put(IDX_BT, bluetooth_icons(p))
    put(IDX_WEEK, [glyph(d, font(f["week"]), tuple(f["week"]["box"]), rgba(p[f["week"]["color"]]))
                   for d in ["周一", "周二", "周三", "周四", "周五", "周六", "周日"]])
    put(IDX_WEATHER, weather_icons(p))
    # 1×1 不透明黑：给借槽 Alarm 的 On/Off/NoData 当占位。用透明图时
    # 固件可能把它当成「没有图标」而整块 Alarm（含 Number）都不画。
    images[IDX_BLANK] = Image.new("RGBA", (1, 1), (0, 0, 0, 255))

    # ---- 背景 ----
    # 真机是 126×294 满屏 OLED：底色用纯黑才能与屏幕边框融为一体。
    # 不要画四周的圆角外框 —— 戴在手上会被看成「表盘没占满屏幕」。
    style = cfg.get("background", "minimal")
    if style in ("amber", "purple", "gradient"):
        # 竖向渐变：顶部用主背景色，底部渐到纯黑，给暗色表盘一点层次
        top = p["bg"]
        strip = Image.new("RGB", (1, H))
        for y in range(H):
            t = y / max(1, H - 1)
            strip.putpixel(
                (0, y),
                tuple(int(top[i] * (1 - t)) for i in range(3)),
            )
        bg = strip.resize((W, H)).convert("RGBA")
    else:
        bg = Image.new("RGBA", (W, H), rgba(p["bg"]))
    d = ImageDraw.Draw(bg)
    if style == "terminal":
        # 终端风：隔行扫描线，用暗色、不抢内容
        for y in range(0, H, 4):
            d.line((0, y, W - 1, y), fill=rgba(p["dim"], 45), width=1)
    elif style == "dots":
        # 石墨/网格风：稀疏点阵
        for y in range(4, H, 8):
            for x in range(4, W, 8):
                d.point((x, y), fill=rgba(p["dim"], 90))
    # 区块分隔线铺满整屏宽度，让内容看起来是“长在屏幕上”的
    for y in cfg.get("dividers", [24, 140, 182, 238]):
        d.line((0, y, W - 1, y), fill=rgba(p["dim"], 130), width=1)
    # 双行时间之间可以有一条强调色分隔线（薄荷/琥珀极简的原始设计）
    ts = cfg.get("timeSeparator")
    if ts:
        d.line((0, ts["y"], W - 1, ts["y"]), fill=rgba(p[ts.get("color", "accent")]), width=1)
    # 时/分之间的冒号（静态画在背景上）；双行时间版式没有冒号，配置里给 null
    colon = cfg.get("timeColon")
    if colon:
        cx = colon["x"]
        cw = colon.get("w", 6)
        ch = colon.get("h", 6)
        time_col = rgba(p[f["time"]["color"]])
        for y in colon["dotY"]:
            d.ellipse((cx, y, cx + cw, y + ch), fill=time_col)
    # 月/日之间的圆点：不再用绿色
    date_dot = cfg.get("dateDot")
    if date_dot:
        d.ellipse(
            (date_dot[0] - 2, date_dot[1], date_dot[0] + 2, date_dot[1] + 4),
            fill=rgba(p["small"]),
        )
    # 最低温 — 最高温：用一根细横线分隔，不画箭头/三角
    sep = cfg.get("rangeSep")
    if sep:
        d.line((sep["x1"], sep["y"], sep["x2"], sep["y"]), fill=rgba(p["small"]), width=1)

    if e.get("sleepViaBorrowedSlots"):
        # 静态中文标签；时间数字由手环的 Sunrise/SunsetTimeNumber 槽位动态填入。
        # 两行分开：单行时两个「标签+时间」并排太挤，换成两行后字号能放大。
        sleep_label = font(f["sleepLabel"])
        d.text((l["sleep"]["bedLabel"][0], l["sleep"]["bedLabel"][1]),
               "昨睡", font=sleep_label, fill=rgba(p["small"]))
        d.text((l["sleep"]["wakeLabel"][0], l["sleep"]["wakeLabel"][1]),
               "今起", font=sleep_label, fill=rgba(p["small"]))
    else:
        d.rounded_rectangle(tuple(l["steps"]["icon"]), radius=4, outline=rgba(p["dim"], 200), width=2)

    if style == "purple":
        # 紫夜：四角小点，呼应紫色渐变
        for cx, cy in ((5, 5), (W - 6, 5), (5, H - 6), (W - 6, H - 6)):
            d.ellipse((cx - 1, cy - 1, cx + 1, cy + 1), fill=rgba(p["accent"]))

    images[IDX_BG] = bg

    # ---- 预览图 ----
    def num_layers(text, box, strip, align="CenterLeft", suffix_idx=None, minus_idx=None):
        tl, br = box
        w, h = strip[0].size
        total = len(text) * w
        x = br[0] - total if align == "CenterRight" else tl[0]
        if align == "TopRight":
            x = br[0] - total
        y = tl[1] + ((br[1] - tl[1]) - h) / 2
        out = []
        if minus_idx is not None and text.startswith("-"):
            text = text[1:]
            minus = images[minus_idx]
            out.append((minus, x - minus.width - 1, y + (h - minus.height) / 2))
        for i, ch in enumerate(text):
            out.append((strip[int(ch)], x + i * w, y))
        if suffix_idx is not None:
            suf = images[suffix_idx]
            out.append((suf, x + len(text) * w, y + (h - suf.height) / 2))
        return out

    def time_layers(text, box, strip, colon_idx):
        """HH:MM 数字 + 分隔符冒号（与固件 numberWithDelimiter 的排布一致）。"""
        tl, br = box
        w, h = strip[0].size
        colon = images[colon_idx]
        total = 4 * w + colon.width
        x = tl[0]
        y = tl[1] + ((br[1] - tl[1]) - h) / 2
        out = [(colon, x + 2 * w, y + (h - colon.height) / 2)]
        for i, ch in enumerate(text.replace(":", "")):
            out.append((strip[int(ch)], x + i * w + (colon.width if i >= 2 else 0), y))
        return out

    hh, mm = pv["time"].split(":")
    tl, tr = l["time"], strips["time"]
    layers = [
        (tr[int(hh[0])], *tl["hTens"]), (tr[int(hh[1])], *tl["hOnes"]),
        (tr[int(mm[0])], *tl["mTens"]), (tr[int(mm[1])], *tl["mOnes"]),
    ]
    # 状态栏
    bat = int(pv["battery"])
    layers.append((images[IDX_BATBAR + min(8, bat * 9 // 100)], *l["battery"]["bar"]))
    layers += num_layers(str(bat), l["battery"]["text"], strips["bat"], suffix_idx=IDX_PCT)
    if e.get("bluetooth", True) and pv["bluetooth"]:
        layers.append((images[IDX_BT], *l["battery"]["bt"]))
    # 日期
    layers.append((images[IDX_WEEK + int(pv["weekday"])], *l["date"]["week"]))
    layers += num_layers(str(pv["month"]).zfill(2), l["date"]["month"], strips["date"])
    layers += num_layers(str(pv["day"]).zfill(2), l["date"]["day"], strips["date"])
    # 天气
    layers.append((images[IDX_WEATHER + int(pv["weather"])], *l["weather"]["icon"]))
    layers += num_layers(str(pv["temp"]), l["weather"]["current"], strips["temp"],
                         "CenterRight", IDX_DEG, IDX_MINUS)
    layers += num_layers(str(pv["low"]), l["weather"]["low"], strips["low"], "CenterRight", None, IDX_MINUS)
    layers += num_layers(str(pv["high"]), l["weather"]["high"], strips["high"], "CenterLeft", None, IDX_MINUS)
    # 底部
    if e.get("sleepViaBorrowedSlots"):
        layers += time_layers(pv["bed"], l["sleep"]["bedTime"], strips["sleep"], IDX_COLON)
        layers += time_layers(pv["wake"], l["sleep"]["wakeTime"], strips["sleep"], IDX_COLON)
    elif e.get("steps", True):
        layers += num_layers(str(pv["steps"]), l["steps"]["box"], strips["steps"])

    images[IDX_PREVIEW] = composite(bg, layers)

    assert all(im is not None for im in images), "有素材槽位未填充"
    os.makedirs(SRC, exist_ok=True)
    os.makedirs(OUT, exist_ok=True)
    for i, im in enumerate(images):
        im.save(os.path.join(SRC, f"{i}.png"))
    images[IDX_PREVIEW].save(os.path.join(OUT, f"{cfg['name']}_preview.png"))

    # ---- watchface.json ----
    spec = {
        "Background": {
            "Image": {"X": 0, "Y": 0, "ImageIndex": IDX_BG},
            "PreviewEN": {"X": 0, "Y": 0, "ImageIndex": IDX_PREVIEW},
            "PreviewCN": {"X": 0, "Y": 0, "ImageIndex": IDX_PREVIEW},
            "PreviewCN2": {"X": 0, "Y": 0, "ImageIndex": IDX_PREVIEW},
        },
        "Time": {
            # ImagesCount 必须显式给 10：默认 1 时手环只认 ImageIndex 那一张，
            # 其余数字会整位空白（真机表现：时间只剩一个 0）。
            # Hours 和 Minutes 必须各用一段素材 —— 共用一个段时真机只画得出分钟。
            "Hours": {"Tens": place(*tl["hTens"], IDX_TIME_H, 10), "Ones": place(*tl["hOnes"], IDX_TIME_H, 10)},
            "Minutes": {"Tens": place(*tl["mTens"], IDX_TIME_M, 10), "Ones": place(*tl["mOnes"], IDX_TIME_M, 10)},
            "DrawingOrder": False,
        },
        "Date": {
            "MonthAndDayAndYear": {
                "Separate": {
                    "Month": number(l["date"]["month"][0], l["date"]["month"][1], IDX_MONTH),
                    "Day": number(l["date"]["day"][0], l["date"]["day"][1], IDX_DAY),
                },
                "TwoDigitsMonth": True, "TwoDigitsDay": True,
            },
            # 真机固件只认 ENWeekDays（内置表盘与社区表盘都用它）；CNWeekDays
            # 在 Mi Band 5 上不渲染，而且同时存在时可能把 EN 槽一起带没了。
            # 星期图沿用中文「周一…周日」，EN 槽只是固件的入口名。
            "ENWeekDays": place(*l["date"]["week"], IDX_WEEK, 7),
        },
        "Weather": {
            "Icon": {
                "CustomIcon": place(*l["weather"]["icon"], IDX_WEATHER, 26),
                # 真机按 Position1/Position2 定位图标（CustomIcon 的 X/Y 只是
                # 编辑器预览用）。缺这两项时图标会画到左上角或干脆不画。
                "Position1": {"X": l["weather"]["icon"][0], "Y": l["weather"]["icon"][1]},
                "Position2": {"X": l["weather"]["icon"][0], "Y": l["weather"]["icon"][1]},
            },
            "Temperature": {
                "Current": {
                    "Number": number(l["weather"]["current"][0], l["weather"]["current"][1],
                                     IDX_TEMP, "CenterRight"),
                    "MinusImageIndex": IDX_MINUS, "SuffixImageIndex": IDX_DEG,
                },
                "Today": {"Separate": {
                    "Day": {
                        "Number": number(l["weather"]["high"][0], l["weather"]["high"][1],
                                         IDX_HIGH, "CenterLeft"),
                        "MinusImageIndex": IDX_MINUS,
                    },
                    "Night": {
                        "Number": number(l["weather"]["low"][0], l["weather"]["low"][1],
                                         IDX_LOW, "CenterRight"),
                        "MinusImageIndex": IDX_MINUS,
                    },
                }},
            },
        },
        "Battery": {
            "BatteryText": {
                "Number": number(l["battery"]["text"][0], l["battery"]["text"][1], IDX_BATNUM),
                "SuffixImageIndex": IDX_PCT,
            },
            "BatteryIcon": place(*l["battery"]["bar"], IDX_BATBAR, 9),
        },
    }
    if e.get("bluetooth", True):
        spec["Status"] = {"Bluetooth": {
            "Coordinates": {"X": l["battery"]["bt"][0], "Y": l["battery"]["bt"][1]},
            "OnImageIndex": IDX_BT, "OffImageIndex": IDX_BT + 1,
        }}
    if e.get("sleepViaBorrowedSlots"):
        # 借两个时间槽：SunsetTimeNumber = 昨睡，SunriseTimeNumber = 今起。
        # 两者在同一个日出/日落报文里，App 一次写入；不再借 Alarm（闹钟块
        # 在真机上不稳定，而且会真的在起床时间振动）。
        spec["Time"]["SunsetTimeNumber"] = number(
            l["sleep"]["bedTime"][0], l["sleep"]["bedTime"][1], IDX_BED, "CenterLeft")
        spec["Time"]["SunsetTimeDelimiterImageIndex"] = IDX_COLON
        spec["Time"]["SunriseTimeNumber"] = number(
            l["sleep"]["wakeTime"][0], l["sleep"]["wakeTime"][1], IDX_WAKE, "CenterLeft")
        spec["Time"]["SunriseTimeDelimiterImageIndex"] = IDX_COLON
    elif e.get("steps", True):
        spec["Activity"] = {
            "Steps": {"Number": number(l["steps"]["box"][0], l["steps"]["box"][1], IDX_STEPS)},
            "UnknownV7": 0,
        }

    # 真机踩坑回归：数字条少写 ImagesCount，手环会整位空白；天气图标缺 Position 会画歪。
    for part in ("Hours", "Minutes"):
        for digit in ("Tens", "Ones"):
            assert spec["Time"][part][digit]["ImagesCount"] == 10, \
                f"Time.{part}.{digit} 必须 ImagesCount=10，否则真机只显示一个 0"
    assert spec["Time"]["Hours"]["Tens"]["ImageIndex"] != spec["Time"]["Minutes"]["Tens"]["ImageIndex"], \
        "Hours / Minutes 必须各用一段素材，共用时真机只画得出分钟"
    assert spec["Date"]["ENWeekDays"]["ImagesCount"] == 7, "ENWeekDays 必须 7 帧（真机只认这个槽）"
    assert "CNWeekDays" not in spec["Date"], "CNWeekDays 在 Mi Band 5 上不渲染，写了反而可能顶掉 EN 槽"
    assert spec["Weather"]["Icon"]["CustomIcon"]["ImagesCount"] == 26, "天气图标必须 26 帧"
    assert "Position1" in spec["Weather"]["Icon"] and "Position2" in spec["Weather"]["Icon"], \
        "Weather.Icon 缺 Position1/Position2，真机会把图标画到左上角"

    with open(os.path.join(SRC, "watchface.json"), "w", encoding="utf-8") as fp:
        json.dump(spec, fp, indent=2, ensure_ascii=False)
    print(f"[1/4] 素材已写入 src/（{TOTAL_IMAGES} 张 PNG + watchface.json），预览 output/{cfg['name']}_preview.png")


def wfjs(args: list[str], cwd=ROOT) -> str:
    r = subprocess.run(["node", WFJS_CLI] + args, cwd=cwd,
                       capture_output=True, text=True, encoding="utf-8", errors="replace")
    if r.returncode != 0 or "Error:" in r.stdout + r.stderr:
        raise RuntimeError(f"wfjs {' '.join(args)} 失败:\n{r.stdout}\n{r.stderr}")
    return r.stdout + r.stderr


def pack(cfg: dict) -> None:
    name = cfg["name"]
    model = cfg.get("model", "miband5")
    os.makedirs(OUT, exist_ok=True)

    print(f"[2/4] 打包中（watchface-js / {model}）...")
    wfjs(["writeBin", "-i", "src", "-m", model])
    raw = os.path.join(ROOT, "src_packed.bin")
    if not os.path.isfile(raw):
        raise FileNotFoundError(f"未找到 wfjs 输出：{raw}")
    data = bytearray(open(raw, "rb").read())
    os.remove(raw)

    if data[:4] != b"UIHH":
        raise ValueError("输出不是 UIHH 容器，无法补丁表盘 ID")

    wid = int(str(cfg["watchfaceId"]), 0)
    struct.pack_into("<I", data, UIHH_ID_OFFSET, wid)
    final = os.path.join(OUT, f"{name}.bin")
    with open(final, "wb") as fp:
        fp.write(data)

    size = len(data)
    crc = zlib.crc32(data) & 0xFFFFFFFF
    print(f"[3/4] 已写入 {final} | ID 0x{wid:08X} | {size} B ({size/1024:.1f} KB) | CRC32 {crc:08x}")
    if size > MAX_BYTES:
        raise ValueError(f"超过 {MAX_BYTES//1024} KB 上限（{size/1024:.1f} KB），手环会拒收，请缩小素材")

    with tempfile.TemporaryDirectory() as td:
        test_bin = os.path.join(td, f"{name}.bin")
        shutil.copyfile(final, test_bin)
        wfjs(["readBin", "-i", test_bin, "-m", model], cwd=td)
        if not os.path.isfile(os.path.join(td, f"{name}_extracted", "watchface.json")):
            raise RuntimeError("往返校验未完整还原 watchface.json")
    print("[4/4] readBin 往返校验通过 ✅")


def main() -> int:
    argv = sys.argv[1:]
    config_path = CONFIG
    if "--config" in argv:
        i = argv.index("--config")
        if i + 1 >= len(argv):
            raise SystemExit("--config 需要配置文件路径")
        config_path = os.path.join(ROOT, argv[i + 1])
        del argv[i:i + 2]
    args = set(argv)
    cfg = json.load(open(config_path, encoding="utf-8"))
    if "--pack-only" not in args:
        build_assets(cfg)
    if "--assets-only" not in args:
        pack(cfg)
    return 0


if __name__ == "__main__":
    sys.exit(main())
