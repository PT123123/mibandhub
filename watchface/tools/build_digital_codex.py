"""把 Digital Codex 改成「去掉步数/心率、保留时间/日期/星期/天气/电量/蓝牙/睡眠」版。

直接复用解包出来的 94 张素材与 watchface.json，只做三处修改：
  1. 删掉 Activity（步数/心率）和 Alarm（闹钟）两个块；
  2. ENWeekDays 从底部 y=236 挪到日期上方 y=176；
  3. 在底部两行加 Time.SunsetTimeNumber / SunriseTimeNumber（复用日期/温度的
     14×24 数字段 52 与冒号 91），背景擦掉原来的斜杠/爱心并写「睡 / 起」标签。
"""
from __future__ import annotations

import json
import os
import shutil
import struct
import subprocess
import tempfile
import zlib

from PIL import Image, ImageDraw, ImageFont

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, "refs", "digital-codex", "extracted")
OUT = os.path.join(ROOT, "output")
WFJS = os.path.join(ROOT, "node_modules", "watchface-js", "dist", "commands", "index.js")
ID = 0x4D59000D
NAME = "digital-codex"


def main() -> None:
    build = os.path.join(ROOT, "build", NAME + "-mod")
    if os.path.isdir(build):
        shutil.rmtree(build)
    shutil.copytree(SRC, build)

    imgs = {i: Image.open(os.path.join(build, f"{i}.png")).convert("RGBA") for i in range(94)}
    spec = json.load(open(os.path.join(build, "watchface.json"), encoding="utf-8"))

    # DC 原来的「日」数字段 53..62 是 1..9 + 闹钟图标，且和温度/电量共用的
    # 52..61 重叠（日期 21 会被画成 32）。不要动 52..61，另起一段 94..103
    # 放 0..9 的日数字，再把 Date.Day 指过去。
    for i in range(10):
        im = imgs[52 + i]
        imgs[94 + i] = im
        im.save(os.path.join(build, f"{94 + i}.png"))

    # 天气图标换成按固件 WeatherCondition 顺序自绘的 26 帧（缩到 16×16），
    # 否则 DC 自带的私有顺序会在真机上显示成扬沙/漏斗。
    import weather_icons as wi
    dc_pal = {"big": [220, 225, 235], "cool": [120, 180, 255],
              "warm": [255, 200, 90], "small": [160, 170, 190]}
    for i, im in enumerate(wi.render(dc_pal)):
        im = im.resize((16, 16), Image.LANCZOS)
        imgs[63 + i] = im
        im.save(os.path.join(build, f"{63 + i}.png"))

    # ---- 背景：擦掉底部斜杠/爱心，写「睡 / 起」标签 ----
    bg = imgs[92].copy()
    bg.paste((0, 0, 0, 0), (0, 230, 126, 294))
    d = ImageDraw.Draw(bg)
    label_font = ImageFont.truetype("C:/Windows/Fonts/msyhbd.ttc", 10)
    label_col = (200, 200, 200, 230)
    d.text((2, 244), "睡", font=label_font, fill=label_col)
    d.text((2, 272), "起", font=label_font, fill=label_col)
    bg.save(os.path.join(build, "92.png"))

    # ---- 预览图：统一 126×294，和背景一样画标签，再叠一层示意数据 ----
    prev = bg.copy()
    layers = [
        (0, 0, 6), (7, 43, 6), (12, 0, 86), (19, 43, 86),          # 07 / 29
        (20, 4, 204), (22, 18, 204), (96, 41, 204), (95, 55, 204),  # 02 / 21
        (32, 4, 176),                                               # Wednesday
        (63, 101, 176),                                             # 天气图标
        (53, 85, 204), (54, 99, 204), (90, 113, 204),               # 12°
        (60, 90, 6), (56, 104, 6),                                  # 84
        (42, 97, 38),                                               # 电池条
        (37, 96, 101), (40, 95, 68),                                # 蓝牙 / 锁
        (52, 14, 240), (56, 28, 240), (91, 42, 240), (56, 51, 240), (59, 65, 240),
        (53, 14, 268), (52, 28, 268), (91, 42, 268), (54, 51, 268), (56, 65, 268),
    ]
    for idx, x, y in layers:
        prev.alpha_composite(imgs[idx], (x, y))
    prev.save(os.path.join(build, "93.png"))
    prev.save(os.path.join(OUT, f"{NAME}_preview.png"))

    # ---- 参数：删步数/心率/闹钟，挪星期，加睡眠两行 ----
    spec.pop("Activity", None)
    spec.pop("Alarm", None)
    spec["Date"]["ENWeekDays"]["X"] = 4
    spec["Date"]["ENWeekDays"]["Y"] = 176
    spec["Date"]["MonthAndDayAndYear"]["Separate"]["Day"]["ImageIndex"] = 94
    spec["Time"]["SunsetTimeNumber"] = {
        "TopLeftX": 14, "TopLeftY": 240, "BottomRightX": 120, "BottomRightY": 264,
        "Alignment": "CenterLeft", "SpacingX": 0, "SpacingY": 0,
        "ImageIndex": 52, "ImagesCount": 10,
    }
    spec["Time"]["SunsetTimeDelimiterImageIndex"] = 91
    spec["Time"]["SunriseTimeNumber"] = {
        "TopLeftX": 14, "TopLeftY": 268, "BottomRightX": 120, "BottomRightY": 292,
        "Alignment": "CenterLeft", "SpacingX": 0, "SpacingY": 0,
        "ImageIndex": 52, "ImagesCount": 10,
    }
    spec["Time"]["SunriseTimeDelimiterImageIndex"] = 91
    for k in ("PreviewEN", "PreviewCN", "PreviewCN2"):
        spec["Background"][k] = {"X": 0, "Y": 0, "ImageIndex": 93}
    json.dump(spec, open(os.path.join(build, "watchface.json"), "w", encoding="utf-8"),
              indent=2, ensure_ascii=False)

    # ---- 打包 + 唯一 ID + 往返校验 ----
    r = subprocess.run(["node", WFJS, "writeBin", "-i", build, "-m", "miband5"],
                       capture_output=True, text=True, encoding="utf-8", errors="replace")
    if r.returncode != 0 or "Error:" in (r.stdout + r.stderr):
        raise RuntimeError(r.stdout + r.stderr)
    packed = os.path.join(ROOT, os.path.basename(build) + "_packed.bin")
    data = bytearray(open(packed, "rb").read())
    os.remove(packed)
    if data[:4] != b"UIHH":
        raise ValueError("输出不是 UIHH")
    struct.pack_into("<I", data, 18, ID)
    final = os.path.join(OUT, f"{NAME}.bin")
    open(final, "wb").write(data)
    print(f"{final} | ID 0x{ID:08X} | {len(data)} B ({len(data)/1024:.1f} KB) | CRC32 {zlib.crc32(data)&0xffffffff:08x}")
    with tempfile.TemporaryDirectory() as td:
        test = os.path.join(td, NAME + ".bin")
        shutil.copyfile(final, test)
        rr = subprocess.run(["node", WFJS, "readBin", "-i", test, "-m", "miband5"],
                            cwd=td, capture_output=True, text=True, encoding="utf-8", errors="replace")
        ok = os.path.isfile(os.path.join(td, NAME + "_extracted", "watchface.json"))
        print("readBin verify:", "OK" if ok else rr.stdout + rr.stderr)


if __name__ == "__main__":
    main()
