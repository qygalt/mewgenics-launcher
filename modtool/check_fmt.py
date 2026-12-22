# -*- coding: utf-8 -*-
"""对比中文模组烘焙产物与原始 gon 的格式化占位符。

事件文本里常见 "%s" / "%d" 这类占位符，游戏在运行时按参数个数做格式化。
中文翻译如果漏了或多了一个占位符，游戏往少了传参 = 越界读 / 崩，
典型表现就是「一进事件就闪退」。精英怪遭遇事件同理。
"""
import os
import re
import struct
import sys
import json

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import gonmerge

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
GPAK = os.path.join(ROOT, "modtool", "_extract", "Mewgenics", "resources.gpak")
MODS = os.path.join(ROOT, "mewgenics-touch-mod", "patch", "assets", "mods")

PLACE = re.compile(r"%[-+ 0#]*\d*(?:\.\d+)?(?:hh|h|ll|l|z|j|t)?[diouxXeEfgGaAcspn%]")


def load_gpak():
    f = open(GPAK, "rb")
    n = struct.unpack("<i", f.read(4))[0]
    ents = []
    for _ in range(n):
        ln = struct.unpack("<h", f.read(2))[0]
        path = f.read(ln).decode("utf-8", "replace")
        size = struct.unpack("<i", f.read(4))[0]
        ents.append((path, size))
    head = f.tell()
    offs = {}
    pos = head
    for path, size in ents:
        offs[path] = (pos, size)
        pos += size
    return f, offs


def walk(items, prefix=""):
    for nd in items:
        if nd.kind == "block":
            yield from walk(nd.children, prefix + nd.key + "/")
        else:
            yield prefix + nd.key, nd.value


def places(value):
    """只统计带引号的字符串里的占位符，并返回有序列表（顺序也有意义）。"""
    if not (value.startswith('"') and value.endswith('"')):
        return None
    body = value[1:-1]
    out = []
    for m in PLACE.finditer(body):
        tok = m.group(0)
        if tok == "%%":
            continue
        out.append(tok)
    return tuple(out)


def parse_text(text):
    toks = gonmerge.lex(text)
    items = gonmerge.parse(toks, text, 0)
    return dict(walk(items))


def main():
    man = json.load(open(os.path.join(MODS, "manifest.json"), encoding="utf-8"))
    f, offs = load_gpak()
    bad = []
    checked = 0
    for ent in man["baked"]:
        path = ent["path"]
        slug = ent["slug"]
        if path not in offs:
            print("MISS in gpak:", path)
            continue
        o, sz = offs[path]
        f.seek(o)
        base_text = f.read(sz).decode("utf-8", "replace")
        try:
            base = parse_text(base_text)
        except Exception as e:
            print("BASE PARSE FAIL", path, e)
            continue
        d = os.path.join(MODS, "baked", slug)
        if not os.path.isdir(d):
            continue
        for fn in sorted(os.listdir(d)):
            if not fn.endswith(".bin"):
                continue
            try:
                mod = parse_text(open(os.path.join(d, fn), encoding="utf-8",
                                      errors="replace").read())
            except Exception as e:
                print("MOD PARSE FAIL", slug, fn, e)
                continue
            for k, v in mod.items():
                p = places(v)
                if p is None:
                    continue
                checked += 1
                if k in base:
                    bp = places(base[k])
                    if bp is not None and bp != p:
                        bad.append((path, fn, k, bp, p))
                # 模组有、原始没有的键：新增文本，游戏不认识只会忽略，不在此列
    f.close()

    print("检查字符串字段 %d 个" % checked)
    print("占位符不一致 %d 处" % len(bad))
    for path, fn, k, bp, p in bad[:60]:
        print("  %-40s %s %s\n      原: %s\n      新: %s" % (path, fn, k, bp, p))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
