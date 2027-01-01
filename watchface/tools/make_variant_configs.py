"""从 config.json 生成 4 套风格变体的配置文件（watchface/configs/）。

只改变配色、字体和背景样式；数据槽位、布局、素材索引全部沿用已验证的 base。
"""
from __future__ import annotations

import copy
import json
import os

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
BASE = os.path.join(ROOT, "config.json")
OUT = os.path.join(ROOT, "configs")


def num_fonts(file_name: str, date: int, temp: int, minmax: int, bat: int, sleep: int) -> dict:
    """数字类字体统一换一种字族；time 保留 Impact + fit，week/sleepLabel 仍用中文黑体。"""
    base = json.load(open(BASE, encoding="utf-8"))["fonts"]
    fonts = copy.deepcopy(base)
    for key, size in (("date", date), ("temp", temp), ("minmax", minmax), ("bat", bat), ("sleep", sleep)):
        fonts[key] = {
            "file": file_name,
            "size": size,
            "box": base[key]["box"],
            "color": base[key]["color"],
        }
    fonts["high"] = {
        "file": file_name,
        "size": 15,
        "box": base["high"]["box"],
        "color": base["high"]["color"],
    }
    fonts["low"] = {
        "file": file_name,
        "size": 15,
        "box": base["low"]["box"],
        "color": base["low"]["color"],
    }
    return fonts


VARIANTS = {
    "terminal-green": {
        "label": "终端绿",
        "watchfaceId": "0x4D590003",
        "background": "terminal",
        "palette": {
            "bg": [2, 8, 5], "accent": [51, 255, 153],
            "big": [220, 255, 235], "small": [90, 170, 120],
            "dim": [20, 70, 45], "warm": [180, 255, 120],
            "cool": [51, 255, 153], "lowbat": [255, 80, 80],
            "bt": [51, 200, 255], "bed": [90, 170, 120],
            "wake": [51, 255, 153],
        },
        "fonts": num_fonts("consolab.ttf", 22, 24, 9, 15, 18),
        # 版式 B：时间双行（上时下分），日期/天气/睡眠在下半屏
        "font_overrides": {
            "time": {"file": "impact.ttf", "size": 64, "box": [28, 52], "color": "cool", "fit": True},
            "high": {"file": "consolab.ttf", "size": 13, "box": [10, 12], "color": "warm"},
            "low": {"file": "consolab.ttf", "size": 13, "box": [10, 12], "color": "cool"},
        },
        "layout": {
            "time": {"hTens": [35, 30], "hOnes": [63, 30], "mTens": [35, 86], "mOnes": [63, 86], "colonX": 60},
            "date": {"week": [8, 146], "month": [[42, 142], [76, 162]], "day": [[84, 142], [118, 162]]},
            "weather": {"icon": [0, 192], "current": [[30, 192], [66, 212]], "low": [[68, 198], [88, 210]], "high": [[96, 198], [116, 210]]},
            "sleep": {"bedLabel": [8, 238], "bedTime": [[40, 236], [104, 254]], "wakeLabel": [8, 260], "wakeTime": [[40, 258], [104, 276]]},
        },
        "dividers": [24, 142, 176, 230],
        "timeColon": None,
        "dateDot": [78, 151],
        "rangeSep": {"x1": 90, "x2": 94, "y": 204},
    },
    "amber-night": {
        "label": "琥珀夜",
        "watchfaceId": "0x4D590004",
        "background": "amber",
        "palette": {
            "bg": [20, 12, 6], "accent": [255, 178, 90],
            "big": [255, 235, 210], "small": [190, 150, 110],
            "dim": [80, 55, 30], "warm": [255, 140, 60],
            "cool": [255, 210, 150], "lowbat": [255, 96, 96],
            "bt": [255, 210, 150], "bed": [190, 150, 110],
            "wake": [255, 178, 90],
        },
        "fonts": num_fonts("bahnschrift.ttf", 22, 24, 9, 15, 18),
    },
    "minimal-white": {
        "label": "极简白",
        "watchfaceId": "0x4D590005",
        "background": "minimal",
        "palette": {
            "bg": [0, 0, 0], "accent": [220, 226, 234],
            "big": [245, 247, 250], "small": [150, 158, 168],
            "dim": [55, 60, 68], "warm": [255, 255, 255],
            "cool": [210, 220, 230], "lowbat": [255, 110, 110],
            "bt": [200, 215, 230], "bed": [150, 158, 168],
            "wake": [245, 247, 250],
        },
        # 极简白沿用 Impact/Arial Black，只换配色
    },
    "purple-night": {
        "label": "紫夜",
        "watchfaceId": "0x4D590006",
        "background": "purple",
        "palette": {
            "bg": [10, 6, 18], "accent": [170, 130, 255],
            "big": [240, 235, 255], "small": [155, 135, 185],
            "dim": [55, 40, 80], "warm": [255, 120, 210],
            "cool": [185, 150, 255], "lowbat": [255, 90, 130],
            "bt": [120, 200, 255], "bed": [155, 135, 185],
            "wake": [200, 170, 255],
        },
        "fonts": num_fonts("bahnschrift.ttf", 22, 24, 9, 15, 18),
    },
    "ocean-night": {
        "label": "深海",
        "watchfaceId": "0x4D590007",
        "background": "gradient",
        "palette": {
            "bg": [4, 10, 24], "accent": [80, 200, 255],
            "big": [220, 240, 255], "small": [120, 160, 200],
            "dim": [25, 45, 80], "warm": [120, 220, 255],
            "cool": [80, 180, 255], "lowbat": [255, 90, 110],
            "bt": [120, 220, 255], "bed": [120, 160, 200],
            "wake": [120, 220, 255],
        },
        "fonts": num_fonts("bahnschrift.ttf", 22, 24, 9, 15, 18),
        # 版式 C：日期在上，时间双行居中，天气/睡眠在下
        "font_overrides": {
            "time": {"file": "impact.ttf", "size": 74, "box": [28, 60], "color": "cool", "fit": True},
            "high": {"file": "bahnschrift.ttf", "size": 12, "box": [10, 12], "color": "warm"},
            "low": {"file": "bahnschrift.ttf", "size": 12, "box": [10, 12], "color": "cool"},
        },
        "layout": {
            "time": {"hTens": [35, 60], "hOnes": [63, 60], "mTens": [35, 124], "mOnes": [63, 124], "colonX": 60},
            "date": {"week": [8, 30], "month": [[42, 26], [76, 46]], "day": [[84, 26], [118, 46]]},
            "weather": {"icon": [0, 198], "current": [[30, 198], [66, 218]], "low": [[68, 203], [86, 214]], "high": [[94, 203], [112, 214]]},
            "sleep": {"bedLabel": [8, 244], "bedTime": [[40, 242], [104, 260]], "wakeLabel": [8, 264], "wakeTime": [[40, 262], [104, 280]]},
        },
        "dividers": [24, 58, 188, 234],
        "timeColon": None,
        "dateDot": [78, 35],
        "rangeSep": {"x1": 88, "x2": 92, "y": 209},
    },
    "sakura": {
        "label": "樱花",
        "watchfaceId": "0x4D590008",
        "background": "gradient",
        "palette": {
            "bg": [24, 8, 16], "accent": [255, 150, 190],
            "big": [255, 235, 245], "small": [200, 150, 175],
            "dim": [80, 40, 60], "warm": [255, 180, 210],
            "cool": [255, 120, 170], "lowbat": [255, 90, 120],
            "bt": [255, 180, 210], "bed": [200, 150, 175],
            "wake": [255, 150, 190],
        },
        "fonts": num_fonts("bahnschrift.ttf", 22, 24, 9, 15, 18),
    },
    "graphite": {
        "label": "石墨",
        "watchfaceId": "0x4D590009",
        "background": "dots",
        "palette": {
            "bg": [10, 11, 13], "accent": [160, 170, 185],
            "big": [235, 238, 242], "small": [140, 148, 160],
            "dim": [50, 54, 62], "warm": [210, 215, 225],
            "cool": [180, 190, 205], "lowbat": [255, 100, 100],
            "bt": [190, 205, 220], "bed": [140, 148, 160],
            "wake": [220, 225, 235],
        },
    },
    "gold": {
        "label": "暗金",
        "watchfaceId": "0x4D59000A",
        "background": "gradient",
        "palette": {
            "bg": [18, 14, 6], "accent": [230, 190, 100],
            "big": [250, 240, 210], "small": [190, 170, 120],
            "dim": [70, 60, 30], "warm": [255, 210, 110],
            "cool": [230, 200, 140], "lowbat": [255, 100, 90],
            "bt": [230, 210, 150], "bed": [190, 170, 120],
            "wake": [230, 190, 100],
        },
        "fonts": num_fonts("bahnschrift.ttf", 22, 24, 9, 15, 18),
    },
}


def main() -> None:
    os.makedirs(OUT, exist_ok=True)
    base = json.load(open(BASE, encoding="utf-8"))
    for name, over in VARIANTS.items():
        cfg = copy.deepcopy(base)
        cfg["name"] = name
        cfg["label"] = over["label"]
        cfg["watchfaceId"] = over["watchfaceId"]
        cfg["background"] = over["background"]
        cfg["palette"] = over["palette"]
        if "fonts" in over:
            cfg["fonts"] = over["fonts"]
        if "font_overrides" in over:
            cfg["fonts"].update(over["font_overrides"])
        if "layout" in over:
            cfg["layout"].update(over["layout"])
        for key in ("dividers", "timeColon", "dateDot", "rangeSep"):
            if key in over:
                cfg[key] = over[key]
        with open(os.path.join(OUT, f"{name}.json"), "w", encoding="utf-8") as fp:
            json.dump(cfg, fp, indent=2, ensure_ascii=False)
        print("wrote", name)


if __name__ == "__main__":
    main()
