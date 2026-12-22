#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""统计 SWF 里位图标签的**解码后内存占用**。

SWF 位图标签两种：
  tag 20  DefineBitsLossless   （zlib 压缩的调色板/15/24 位）
  tag 36  DefineBitsLossless2  （zlib 压缩的 RGBA32）
两类在标签头里直接写了 width/height，所以不用真解压就能算出解码后的字节数。
游戏把位图上传成 GL 纹理时，非 2 的幂还会被补到 2 的幂，这里两种数都算。
"""
import os
import struct
import sys
import zlib


def gpak_index(path):
    with open(path, "rb") as f:
        n = struct.unpack("<i", f.read(4))[0]
        ents = []
        for _ in range(n):
            ln = struct.unpack("<h", f.read(2))[0]
            name = f.read(ln).decode("utf-8", "replace")
            size = struct.unpack("<i", f.read(4))[0]
            ents.append((name, size))
        head = f.tell()
    pos = head
    out = {}
    for name, size in ents:
        out[name] = (pos, size)
        pos += size
    return out


def rect_len(d, off):
    nbits = d[off] >> 3
    return (5 + 4 * nbits + 7) // 8


def pow2(n):
    p = 1
    while p < n:
        p <<= 1
    return p


def tag_iter(d):
    start = 8 + rect_len(d, 8) + 4
    pos = start
    while pos < len(d) - 1:
        h = struct.unpack("<H", d[pos:pos + 2])[0]
        pos += 2
        code = h >> 6
        ln = h & 0x3F
        if ln == 0x3F:
            ln = struct.unpack("<I", d[pos:pos + 4])[0]
            pos += 4
        body = d[pos:pos + ln]
        yield code, body, ln
        pos += ln


def main():
    gpak = sys.argv[1] if len(sys.argv) > 1 else "resources.gpak"
    idx = gpak_index(gpak)
    names = [n for n in idx if n.endswith(".swf")]
    f = open(gpak, "rb")
    rows = []
    total_raw = 0
    total_p2 = 0
    for name in sorted(names):
        off, size = idx[name]
        f.seek(off)
        d = f.read(size)
        n20 = n36 = 0
        raw = 0
        p2 = 0
        pixels = 0
        broken = 0
        for code, body, ln in tag_iter(d):
            if code not in (20, 36) or len(body) < 8:
                continue
            # 布局：CharacterID(2) BitmapFormat(1) Width(2) Height(2) ...
            fmt = body[2]
            w = struct.unpack("<H", body[3:5])[0]
            h = struct.unpack("<H", body[5:7])[0]
            if w == 0 or h == 0 or w > 8192 or h > 8192:
                broken += 1
                continue
            if code == 36:
                n36 += 1
            else:
                n20 += 1
            # 上传成 GL 纹理一律 4 字节/像素（RGBA8）
            raw += w * h * 4
            p2 += pow2(w) * pow2(h) * 4
            pixels += w * h
        if raw:
            rows.append((raw, p2, name, n20, n36, pixels, broken, size))
            total_raw += raw
            total_p2 += p2
    rows.sort(reverse=True)
    print("%-38s %10s %10s %6s %6s %8s" % ("SWF", "解码 MB", "2幂 MB", "LL", "LL2", "文件 MB"))
    for raw, p2, name, n20, n36, px, broken, size in rows[:25]:
        print("%-38s %10.1f %10.1f %6d %6d %8.1f" % (name, raw / 1048576, p2 / 1048576,
                                                     n20, n36, size / 1048576))
    print()
    print("位图总计：解码 %.1f MB，补 2 的幂后 %.1f MB" % (total_raw / 1048576, total_p2 / 1048576))
    print("有解吗：%-3s" % ("否" if total_raw == 0 else "是"))


if __name__ == "__main__":
    main()
