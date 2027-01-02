#!/usr/bin/env python3
"""往 app 内加小米手环 8 Pro 内置表盘的辅助工具。

用法：
    python tools/watchfaces8pro/prepare_faces.py <表盘目录>

表盘目录里放从别处弄来的小米容器文件（.bin / .face，5A A5 头）。脚本会：
  1. 校验文件头（5A A5）、表盘 id（0x28 起的 ASCII 数字串）、名字（0x68 起）；
  2. 扫描所有文件里的 id，重复的（比如官方示例共用一个 id）按序补丁成唯一 id，
     避免装到手上后互相覆盖；
  3. 按应用内同款解码逻辑解出内嵌预览图，存成 <名字>.preview.png（app 不再现场解码）；
  4. 打印一段可直接粘进 app/src/main/assets/watchfaces8pro/manifest.json 的 JSON 片段。

确认没问题后，把 <名字>.bin 和 <名字>.preview.png 拷进 assets/watchfaces8pro/，
manifest 片段补进清单即可。清单里的 author / license / note 字段请自己核实后填写。
"""

import json
import os
import struct
import sys
import zlib

RLE_HDR = bytes([0xE0, 0x21, 0xA5, 0x5A])
VALID_FORMATS = {0, 1, 4, 7, 16}


def rle_v1(d):
    if len(d) < 8 or d[:4] != RLE_HDR:
        return None
    cs = d[4] & 0x0F or 1
    out = bytearray()
    off = 8
    while off < len(d):
        c = d[off]
        off += 1
        n = c & 0x7F
        if c & 0x80:
            if off + cs > len(d):
                return None
            out += d[off:off + cs] * (n + 1)
            off += cs
        else:
            need = cs * (n + 1)
            if off + need > len(d):
                return None
            out += d[off:off + need]
            off += need
    return bytes(out)


def rle_v2(d):
    if len(d) < 8 or d[:4] != RLE_HDR:
        return None
    cs = d[4] & 0x0F or 1
    out = bytearray()
    off = 8
    while off < len(d):
        c = d[off]
        off += 1
        n = c & 0x7F
        if off + cs > len(d):
            return None
        chunk = d[off:off + cs]
        off += cs
        out += chunk * n
    return bytes(out)


def decode_preview(d):
    prev = struct.unpack('<I', d[0x20:0x24])[0]
    if prev == 0 or prev + 12 > len(d):
        return None
    bt, ct = d[prev], d[prev + 1]
    w, h = struct.unpack('<HH', d[prev + 4:prev + 8])
    bsz = struct.unpack('<I', d[prev + 8:prev + 12])[0]
    data = d[prev + 12:prev + 12 + bsz]
    if ct == 4:
        data = rle_v2(data)
    elif ct == 8:
        data = rle_v1(data)
    elif ct != 0:
        return None
    if data is None or bt not in VALID_FORMATS:
        return None
    px_bpp = {0: 4, 1: 2, 4: 2, 7: 2, 16: 1}.get(bt)
    if px_bpp * w * h > len(data):
        return None
    px = bytearray()
    for i in range(w * h):
        if bt == 0:
            r, g, b, _ = data[i * 4:i * 4 + 4]
        elif bt == 16:
            pal = data[:256 * 4]
            idx = data[256 * 4 + i]
            r, g, b, _ = pal[idx * 4:idx * 4 + 4]
        else:
            c = struct.unpack('<H' if bt != 7 else '>H', data[i * 2:i * 2 + 2])[0]
            r = (c >> 11) << 3
            g = ((c >> 5) & 0x3F) << 2
            b = (c & 0x1F) << 3
        px += bytes((r, g, b))
    raw = b''.join(b'\x00' + bytes(px[y * w * 3:(y + 1) * w * 3]) for y in range(h))

    def chunk(t, d2):
        return (struct.pack('>I', len(d2)) + t + d2 +
                struct.pack('>I', zlib.crc32(t + d2) & 0xFFFFFFFF))

    png = b'\x89PNG\r\n\x1a\n'
    png += chunk(b'IHDR', struct.pack('>IIBBBBB', w, h, 8, 2, 0, 0, 0))
    png += chunk(b'IDAT', zlib.compress(raw))
    png += chunk(b'IEND', b'')
    return png, w, h


def face_id(d):
    return d[0x28:0x68].split(b'\0')[0].decode('ascii', 'replace')


def face_name(d):
    if d[0x68:0x6C] == b'\xff\xff\xff\xff':
        return None  # 多语言表，名字提取略（本工具不管这种）
    return d[0x68:0x68 + 64].split(b'\0')[0].decode('utf-8', 'replace')


def patch_id(d, new_id):
    b = bytearray(d)
    nb = new_id.encode()
    assert len(nb) <= 0x40
    b[0x28:0x28 + len(nb)] = nb
    b[0x28 + len(nb):0x68] = b'\0' * (0x68 - 0x28 - len(nb))
    return bytes(b)


def main():
    if len(sys.argv) != 2:
        print(__doc__)
        return 1
    src = sys.argv[1]
    faces = []
    for f in sorted(os.listdir(src)):
        if not f.lower().endswith(('.bin', '.face')):
            continue
        d = open(os.path.join(src, f), 'rb').read()
        if d[:2] != b'\x5a\xa5':
            print(f'[跳过] {f}: 文件头不是 5A A5，不是小米容器')
            continue
        fid = face_id(d)
        if not fid.isdigit():
            print(f'[跳过] {f}: id 不合法（{fid!r}）')
            continue
        faces.append({'file': f, 'data': d, 'id': fid, 'name': face_name(d)})
    if not faces:
        print('没找到可用的表盘文件')
        return 1

    # id 去重：同 id 的按序补丁成 1672100xx
    seen = {}
    for i, fa in enumerate(faces):
        if fa['id'] in seen:
            new_id = f'167210{60 + i:02d}'
            print(f"[补丁] {fa['file']}: id {fa['id']} -> {new_id}（重复）")
            fa['data'] = patch_id(fa['data'], new_id)
            fa['id'] = new_id
        else:
            seen[fa['id']] = fa

    out_dir = os.path.join(src, 'prepared')
    os.makedirs(out_dir, exist_ok=True)
    print('\n--- manifest 片段（author/license 请自己核实后填）---')
    entries = []
    for fa in faces:
        stem = os.path.splitext(fa['file'])[0]
        bin_name = stem + '.bin'
        open(os.path.join(out_dir, bin_name), 'wb').write(fa['data'])
        prev = decode_preview(fa['data'])
        preview_name = None
        if prev:
            png, w, h = prev
            preview_name = stem + '.preview.png'
            open(os.path.join(out_dir, preview_name), 'wb').write(png)
        else:
            print(f"[警告] {bin_name}: 内嵌预览解不出来（app 内也会显示无图）")
        entry = {
            'id': fa['id'],
            'name': fa['name'] or fa['id'],
            'author': 'TODO',
            'source': 'TODO',
            'license': 'TODO',
            'file': bin_name,
            'preview': preview_name or '',
            'sizeBytes': len(fa['data']),
            'note': None,
        }
        entries.append(entry)
        print(json.dumps(entry, ensure_ascii=False, indent=2))
    print(f'\n产物已写到 {out_dir}/，确认后拷入 assets/watchfaces8pro/')
    return 0


if __name__ == '__main__':
    sys.exit(main())
