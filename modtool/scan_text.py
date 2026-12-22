#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""scan_text.py —— 检查中文翻译文本里的三类地雷。

1. 富文本标记配对：游戏自己的语法是 [c:228b22]...[/c]、[s:.7]...[/s]。
   翻译时标签少一个、顺序错、或漏写右括号，解析器按栈弹出就可能越界。
2. 零宽/不可见字符：从网页复制译文最容易带进来。它们是格式控制符，
   没有字形，引擎去查字形表拿到空指针的概率最高。
3. 占位符：%s / %d 的顺序与个数（和英文原文比对）。

只读，不修改任何文件。
"""
import csv
import io
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
MODS = os.path.join(ROOT, "dev", "mewgenics-touch-mod", "patch", "assets", "mods")

TAG = re.compile(r"\[/?(?:c|s|b|i|u|k|v|h|w|f|t|p|a|d|n|g|r|l|m|o|e|x|y|z)[^\]]{0,24}\]", re.I)
PLACE = re.compile(r"%[-+ 0#]*\d*(?:\.\d+)?(?:hh|h|ll|l|z|j|t)?[diouxXeEfgGaAcspn%]")

# 不可见 / 零宽 / 格式控制符 —— 这些没有字形
INVISIBLE = {
    0x00AD: "SOFT HYPHEN",
    0x200B: "ZERO WIDTH SPACE",
    0x200C: "ZWNJ",
    0x200D: "ZWJ",
    0x200E: "LRM",
    0x200F: "RLM",
    0x202A: "LRE",
    0x202B: "RLE",
    0x202C: "PDF",
    0x202D: "LRO",
    0x202E: "RLO",
    0x2060: "WORD JOINER",
    0xFEFF: "BOM",
    0x061C: "ARABIC LETTER MARK",
    0xFFFD: "REPLACEMENT CHAR",
}


def tags(s):
    return [t.lower().replace(" ", "") for t in TAG.findall(s or "")]


def places(s):
    out = []
    for m in PLACE.finditer(s or ""):
        if m.group(0) != "%%":
            out.append(m.group(0))
    return out


def invis(s):
    return [(ord(ch), INVISIBLE[ord(ch)]) for ch in (s or "") if ord(ch) in INVISIBLE]


def scan_csv(path, bad_tags, bad_inv, bad_ph):
    raw = open(path, "rb").read()
    txt = raw.decode("utf-8-sig", "replace")
    rows = list(csv.reader(io.StringIO(txt)))
    if not rows:
        return 0
    head = [c.strip() for c in rows[0]]
    for col in ("en", "zh-cn"):
        if col not in head:
            return 0
    ie, iz = head.index("en"), head.index("zh-cn")
    n = 0
    for i, r in enumerate(rows[1:], 2):
        if len(r) <= max(ie, iz):
            continue
        en, zh = r[ie], r[iz]
        if not zh.strip():
            continue
        # 纯英文译文（没翻译）跳过
        if not any("\u4e00" <= ch <= "\u9fff" for ch in zh):
            continue
        n += 1
        key = r[0]
        te, tz = tags(en), tags(zh)
        if te != tz:
            bad_tags.append((path, i, key, te, tz))
        pe, pz = places(en), places(zh)
        if pe != pz:
            bad_ph.append((path, i, key, pe, pz))
        inv = invis(zh)
        if inv:
            bad_inv.append((path, i, key, inv))
    return n


def scan_gon(path, bad_inv):
    d = open(path, "rb").read().decode("utf-8", "replace")
    for m in re.finditer(r'"([^"\n]*)"', d):
        s = m.group(1)
        if not any("\u4e00" <= ch <= "\u9fff" for ch in s):
            continue
        inv = invis(s)
        if inv:
            bad_inv.append((path, 0, s[:40], inv))


def main():
    bad_tags, bad_inv, bad_ph = [], [], []
    total = 0
    csvs = []
    gons = []
    for dp, _dn, fns in os.walk(MODS):
        for fn in fns:
            p = os.path.join(dp, fn)
            if fn.endswith(".append"):
                csvs.append(p)
            elif fn.endswith((".merge", ".patch")) and not p.endswith(".shader"):
                gons.append(p)
    for p in csvs:
        total += scan_csv(p, bad_tags, bad_inv, bad_ph)
    for p in gons:
        scan_gon(p, bad_inv)

    print("翻译过的文本行 %d 条（%d 个 csv，%d 个 gon）" % (total, len(csvs), len(gons)))
    print()
    print("富文本标记不一致 %d 处" % len(bad_tags))
    for p, i, k, te, tz in bad_tags[:20]:
        print("  %s:%d  %s" % (os.path.basename(os.path.dirname(os.path.dirname(p))), i, k))
        print("      英: %s" % ("、".join(te) or "（无）"))
        print("      中: %s" % ("、".join(tz) or "（无）"))
    print()
    print("零宽/不可见字符 %d 处" % len(bad_inv))
    for p, i, k, inv in bad_inv[:20]:
        desc = "、".join("U+%04X %s" % (c, n) for c, n in inv)
        print("  %s  %s  -> %s" % (os.path.basename(p), (k or "")[:36], desc))
    print()
    print("占位符不一致 %d 处" % len(bad_ph))
    for p, i, k, pe, pz in bad_ph[:20]:
        print("  %s:%d  %s  英 %s / 中 %s" % (os.path.basename(p), i, k, pe, pz))
    return 0


if __name__ == "__main__":
    sys.exit(main())
