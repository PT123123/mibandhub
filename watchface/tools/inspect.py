#!/usr/bin/env python3
"""表盘 .bin 检查 / 解包器。

用法：
    python tools/inspect.py                       # 检查 output/ 下所有 .bin
    python tools/inspect.py path/to/face.bin      # 检查并解包到 refs/inspected/<name>/
    python tools/inspect.py face.bin --no-extract # 只看头信息，不解包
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

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MAX_BYTES = 615 * 1024
UIHH_ID_OFFSET = 18


WFJS_CLI = os.path.join(ROOT, "node_modules", "watchface-js", "dist", "commands", "index.js")


def wfjs(args: list[str], cwd: str) -> str:
    r = subprocess.run(["node", WFJS_CLI] + args, cwd=cwd,
                       capture_output=True, text=True, encoding="utf-8", errors="replace")
    if r.returncode != 0 or "Error:" in r.stdout + r.stderr:
        raise RuntimeError(f"wfjs {' '.join(args)} 失败:\n{r.stdout}\n{r.stderr}")
    return r.stdout + r.stderr


def inspect(path: str, extract: bool, model: str = "miband5") -> None:
    data = open(path, "rb").read()
    size = len(data)
    magic = data[:4]
    wid = struct.unpack_from("<I", data, UIHH_ID_OFFSET)[0] if len(data) > 22 else 0
    crc = zlib.crc32(data) & 0xFFFFFFFF
    print(f"== {os.path.basename(path)} ==")
    print(f"  大小   : {size} B ({size/1024:.1f} KB)  {'OK' if size <= MAX_BYTES else '超出 615 KB 上限'}")
    print(f"  魔数   : {magic!r} ({'UIHH 合法' if magic == b'UIHH' else '非法容器'})")
    print(f"  表盘ID : 0x{wid:08X}  (选槽命令用 39 00 00 ff ff ff + {data[18:22].hex(' ').upper()})")
    print(f"  CRC32  : {crc:08x}")
    if not extract or magic != b"UIHH":
        return

    out_dir = os.path.join(ROOT, "refs", "inspected", os.path.splitext(os.path.basename(path))[0])
    os.makedirs(out_dir, exist_ok=True)
    stem = os.path.splitext(os.path.basename(path))[0]
    with tempfile.TemporaryDirectory() as td:
        tmp = os.path.join(td, f"{stem}.bin")
        shutil.copyfile(path, tmp)
        wfjs(["readBin", "-i", tmp, "-m", model], cwd=td)
        extracted = os.path.join(td, f"{stem}_extracted")
        if not os.path.isdir(extracted):
            print("  解包失败：未生成目录")
            return
        if os.path.isdir(out_dir):
            shutil.rmtree(out_dir)
        shutil.copytree(extracted, out_dir)

    imgs = [f for f in os.listdir(out_dir) if f.endswith(".png")]
    spec = json.load(open(os.path.join(out_dir, "watchface.json"), encoding="utf-8"))
    print(f"  解包至 : {out_dir}")
    print(f"  素材   : {len(imgs)} 张 PNG")
    print(f"  组件   : {', '.join(spec.keys())}")


def main() -> int:
    args = sys.argv[1:]
    no_extract = "--no-extract" in args
    paths = [a for a in args if not a.startswith("--")]
    if not paths:
        out = os.path.join(ROOT, "output")
        paths = sorted(os.path.join(out, f) for f in os.listdir(out) if f.lower().endswith(".bin")) \
            if os.path.isdir(out) else []
        if not paths:
            print("output/ 下暂无 .bin，请指定文件路径")
            return 1
    for p in paths:
        inspect(os.path.abspath(p), not no_extract)
    return 0


if __name__ == "__main__":
    sys.exit(main())
