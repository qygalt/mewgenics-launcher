#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""font_scan.py —— 从 resources.gpak 里读字体 SWF，提取每个字体实际覆盖的字符集。

用途：游戏是「按字符查字形」渲染文本的。文本里出现字体没有的字时，引擎要
走 fallback；fallback 也没有，就只能拿到空字形。这一步把「字库到底有哪些字」
摊开，再和中文文本比对，就能知道哪些字符是危险的。

SWF 结构（DefineFont3, tag 75）：
    UI16 FontID
    UI8  Flags          MSB-first: HasLayout / ShiftJIS / SmallText / ANSI /
                        WideOffsets / WideCodes / Italic / Bold
    UI8  LangCode
    UI8  NameLen
    UI8  Name[NameLen]
    UI16 NumGlyphs
    UI32|UI16 OffsetTable[NumGlyphs]
    UI32|UI16 CodeTableOffset
    shape GlyphShapeTable[]
    UI16|UI8  CodeTable[NumGlyphs]      ← 这里就是字符编码
"""
import os
import struct
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
GPak = os.path.join(ROOT, "dev", "modtool", "_extract", "Mewgenics", "resources.gpak")


def gpak_entry(pak, want):
    f = open(pak, "rb")
    n = struct.unpack("<i", f.read(4))[0]
    ents = []
    for _ in range(n):
        l = struct.unpack("<h", f.read(2))[0]
        path = f.read(l).decode("utf-8", "replace")
        size = struct.unpack("<i", f.read(4))[0]
        ents.append((path, size))
    head = f.tell()
    pos = head
    for path, size in ents:
        if path == want:
            f.seek(pos)
            d = f.read(size)
            f.close()
            return d
        pos += size
    f.close()
    return None


def swf_tags(d):
    nbits = d[8] >> 3
    pos = 8 + (5 + 4 * nbits + 7) // 8 + 4
    while pos < len(d) - 1:
        h = struct.unpack("<H", d[pos:pos + 2])[0]
        pos += 2
        code = h >> 6
        ln = h & 0x3F
        if ln == 0x3F:
            ln = struct.unpack("<I", d[pos:pos + 4])[0]
            pos += 4
        yield code, d[pos:pos + ln], pos
        pos += ln


def parse_fonts(d):
    """-> {fontID: {'name':..,'glyphs':n,'codes':set(),'bytes':n}}"""
    fonts = {}
    for code, body, _ in swf_tags(d):
        if code != 75 or len(body) < 8:
            continue
        fid = struct.unpack("<H", body[0:2])[0]
        flags = body[2]
        nl = body[4]
        name = body[5:5 + nl].decode("utf-8", "replace").strip("\x00 ")
        q = 5 + nl
        num = struct.unpack("<H", body[q:q + 2])[0]
        q += 2
        wide_off = (flags >> 3) & 1
        wide_code = (flags >> 2) & 1
        if wide_off:
            q += num * 4
            cto = struct.unpack("<I", body[q:q + 4])[0] if q + 4 <= len(body) else 0
            q += 4
        else:
            q += num * 2
            cto = struct.unpack("<H", body[q:q + 2])[0] if q + 2 <= len(body) else 0
            q += 2
        codes = set()
        cpos = q + cto
        if wide_code:
            if cpos + num * 2 <= len(body):
                codes = set(struct.unpack("<%dH" % num, body[cpos:cpos + num * 2]))
        else:
            if cpos + num <= len(body):
                codes = set(body[cpos:cpos + num])
        fonts[fid] = {"name": name, "glyphs": num, "codes": codes, "bytes": len(body)}
    return fonts


def symbol_map(d):
    for code, body, _ in swf_tags(d):
        if code != 76 or len(body) < 2:
            continue
        cnt = struct.unpack("<H", body[0:2])[0]
        q = 2
        out = {}
        for _ in range(cnt):
            tid = struct.unpack("<H", body[q:q + 2])[0]
            q += 2
            e = body.index(b"\x00", q)
            out[tid] = body[q:e].decode("utf-8", "replace")
            q = e + 1
        return out
    return {}


def load(pak=None):
    pak = pak or GPak
    d = gpak_entry(pak, "swfs/international_fonts.swf")
    if d is None:
        raise SystemExit("资源包里没有 international_fonts.swf")
    fonts = parse_fonts(d)
    sym = symbol_map(d)
    out = {}
    for fid, info in fonts.items():
        key = sym.get(fid) or info["name"]
        out[key] = info
    return out


def main():
    fonts = load(sys.argv[1] if len(sys.argv) > 1 and sys.argv[1].endswith(".gpak") else None)
    rows = sorted(fonts.items(), key=lambda kv: -kv[1]["bytes"])
    print("%-22s %10s %8s %10s" % ("字体", "字节", "字形", "字符集"))
    tot = 0
    for name, info in rows:
        tot += info["bytes"]
        print("%-22s %10d %8d %10d" % (name, info["bytes"], info["glyphs"], len(info["codes"])))
    print("合计 %.2f MB" % (tot / 1048576.0))


if __name__ == "__main__":
    main()
