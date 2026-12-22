#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""fix_csv_text.py v2 —— 只修「标签错位」，不动零宽空格（等长）。

为什么改口
----------
v1 把 zh-cn 列的 U+200B 全删了（22 万个），理由是「CJK 字体没这个字形，
每渲染一个都要走兜底」。实测证明这个判断是错的：

    ZWSP 是原版中文/日文的**换行点**。ja 列 12113 行、zh-cn 列 13853 行都带它，
    官方日文也这么写 —— 它是排版机制，不是脏字符。

删掉之后中文没有断行点，整段挤成一行，渲染器再把字号压小去适配，
于是「描述变成一行、字特别小」。所以 v2 把 ZWSP 全部保留。

v2 只保留 v1 里真正站得住的那部分：6 条「只有 [/s] 没有 [s:」的错位闭合，
全在 BOSS 台词 / NPC 对话里。做法仍是完整子串精确替换 + 唯一性校验。

等长
----
6 处里 3 处是 `[/s]`→`[/a]`（等长），3 处是删掉多余的 `[/s]`（各 -4 字节），
合计 -12 字节。补回来的办法：在最后一条 `//` 注释行的 KEY 前插入 12 个空格。
注释行本来就被游戏跳过，KEY 原来以 `//` 开头、插入空格后仍然是 `//` 开头，
列数不变（没有增删逗号），所以不会影响解析。

用法
----
    python fix_csv_text.py --dry [包路径]
    python fix_csv_text.py [包路径]      # 默认取 dev/modtool/_extract 的原版基准包
"""
import os
import re
import struct
import sys

TARGET = "data/text/combined.csv"

# (定位串, 把结尾的 [/s] 换成什么)。每条都必须在该文件里唯一。
# 定位串不含结尾的 [/s]，因为原文在字之间夹着 U+200B，匹配时要容错。
EXACT = [
    ("咕噜*", "[/a]"),            # BOSS_GUILLOTINA_3_QUOTE_2
    ("震天响*", "[/a]"),          # BOSS_GUILLOTINA_3_QUOTE_3
    ("咕哝，哼哧", "[/a]"),        # BOSS_ZARATANA_QUOTE_2
    ("该史蒂文上了！", ""),        # NPC_POPUP_STEVEN_SAVESCUM_4ALT3_4
    ("厉不厉害！", ""),            # NPC_FRANK_FRANK_ENDING_1
    ("别玩了！", ""),              # NPC_STEVEN_STEVEN_MILLIONTRASHED_5
]


def zwsp_pattern(s):
    """字与字之间允许夹 U+200B（官方中文用零宽空格当换行点）。"""
    return re.compile("\u200b*".join(re.escape(ch) for ch in s))


def apply_fix(text, key, tail):
    """把 `key[/s]` 里那 4 个字节的 `[/s]` 换成 tail，周围字节原样不动。"""
    pat = zwsp_pattern(key + "[/s]")
    ms = list(pat.finditer(text))
    if len(ms) != 1:
        raise ValueError("定位串出现 %d 次（必须唯一）：%s[/s]" % (len(ms), key))
    m = ms[0]
    inner = m.group(0).rfind("[/s]")
    at = m.start() + inner
    return text[:at] + tail + text[at + 4:], len(tail) - 4


def gpak_index(f):
    f.seek(0)
    n = struct.unpack("<i", f.read(4))[0]
    ents = []
    for _ in range(n):
        l = struct.unpack("<h", f.read(2))[0]
        path = f.read(l).decode("utf-8", "replace")
        size = struct.unpack("<i", f.read(4))[0]
        ents.append((path, size))
    head = f.tell()
    pos = head
    out = []
    for path, size in ents:
        out.append((path, size, pos))
        pos += size
    return out, head


def pad_comment_row(raw, need):
    """在最后一条 `//` 注释行的 KEY 之前插入 need 个空格（不改列数）。"""
    if need == 0:
        return raw
    i = raw.rfind(b"\n//")
    if i < 0:
        raise ValueError("找不到 // 注释行，无法补位")
    at = i + 1 + 2                     # 跳过 \n 和 //
    return raw[:at] + b" " * need + raw[at:]


def main():
    dry = "--dry" in sys.argv
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    here = os.path.dirname(os.path.abspath(__file__))
    pak = args[0] if args else os.path.join(here, "..", "_extract", "Mewgenics",
                                            "resources.gpak")
    # 默认路径是**原版基准**，往那儿写会毁掉基准。必须显式给包路径。
    if not args:
        print(__doc__)
        print("!! 不给路径就会写原版基准，拒绝执行。请显式指定 resources.gpak")
        return 2
    bak = os.path.join(here, "_combined.csv.bak")

    f = open(pak, "r+b")
    ents, _head = gpak_index(f)
    hit = [e for e in ents if e[0] == TARGET]
    if not hit:
        print("包里没有", TARGET)
        return 1
    _p, size, off = hit[0]
    print("条目大小 %d  offset %d" % (size, off))

    if not os.path.exists(bak):
        print("!! 缺少原版备份", bak)
        return 1
    raw = open(bak, "rb").read()
    print("基准（未改动的原文件）%d 字节" % len(raw))
    if len(raw) != size:
        print("!! 备份大小 %d 与条目大小 %d 不一致" % (len(raw), size))
        return 1

    text = raw.decode("utf-8")
    delta = 0
    for key, tail in EXACT:
        try:
            text, d = apply_fix(text, key, tail)
        except ValueError as e:
            print("!!", e)
            return 1
        delta += d
        print("  %-14s -> [%s]  %+d" % (key, tail, d))
    print("合计变化 %+d 字节" % delta)

    body = text.encode("utf-8")
    blob = pad_comment_row(body, -delta)
    if len(blob) != size:
        print("!! 长度对不上：%d != %d" % (len(blob), size))
        return 1
    if blob.count(b"\xe2\x80\x8b") != raw.count(b"\xe2\x80\x8b"):
        print("!! 零宽空格数量变了（不该变）")
        return 1
    print("最终 %d 字节，零宽空格 %d 个（与原文件相同）"
          % (len(blob), blob.count(b"\xe2\x80\x8b")))

    if dry:
        print("[dry] 不写入")
        return 0

    f.seek(off)
    f.write(blob)
    f.flush()
    os.fsync(f.fileno())
    f.close()
    print("已写入", pak)
    return 0


if __name__ == "__main__":
    sys.exit(main())
