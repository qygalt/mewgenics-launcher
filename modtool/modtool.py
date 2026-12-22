#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Mewgenics 安卓版 mod 打包工具。

游戏的资源全部放在 resources.gpak 里，格式极简、无压缩：

    int32  count                      条目数（小端）
    repeat count:
        int16  path_len               UTF-8 路径长度
        bytes  path                   相对路径，正斜杠
        int32  file_len               数据长度
    bytes  data[count]                按上面顺序首尾相接

所以"装 mod"= 解包 → 把 mod 的文件覆盖进去 → 重新打包 → 推回手机。
游戏没有校验和，换掉 gpak 不会被启动器拦下。

用法：
    python modtool.py info    resources.gpak
    python modtool.py unpack  resources.gpak ./src [--only data]
    python modtool.py pack    ./src out.gpak
    python modtool.py apply   resources.gpak --mods mods/A mods/B -o modded.gpak [--dry-run]

mod 目录结构（与 Mewtator 一致）：
    mods/某个mod/
        description.json     ← 元数据，不会进 gpak
        preview.png          ← 预览图，不会进 gpak
        data/items.gon       ← 整文件替换
        data/items.gon.merge ← 交由游戏自己合并，原样放进去即可
"""
import argparse
import os
import struct
import sys

SKIP_NAMES = {"description.json", "info.json", "modinfo.json",
              "preview.png", "preview.jpg", "preview.jpeg", "preview.webp",
              "readme.md", "readme.txt"}
SKIP_PREFIX = ("_", ".")


def read_index(path):
    """读出条目表，返回 [(name, data_offset, length)] 和数据区起点。"""
    entries = []
    with open(path, "rb") as f:
        raw = f.read(4)
        if len(raw) < 4:
            raise ValueError("不是有效的 gpak（文件太短）")
        count = struct.unpack("<i", raw)[0]
        if count < 0 or count > 5_000_000:
            raise ValueError("不是有效的 gpak（条目数异常：%d）" % count)
        for _ in range(count):
            n = struct.unpack("<h", f.read(2))[0]
            if n < 0 or n > 4096:
                raise ValueError("路径长度异常：%d" % n)
            name = f.read(n).decode("utf-8")
            length = struct.unpack("<i", f.read(4))[0]
            entries.append([name, None, length])
        start = f.tell()
    off = start
    for e in entries:
        e[1] = off
        off += e[2]
    if off != os.path.getsize(path):
        raise ValueError("条目表与文件大小不符（%d != %d），可能不是本游戏的 gpak"
                         % (off, os.path.getsize(path)))
    return entries, start


def human(n):
    for unit in ("B", "KB", "MB", "GB"):
        if n < 1024 or unit == "GB":
            return "%.1f %s" % (n, unit)
        n /= 1024.0


def cmd_info(args):
    entries, start = read_index(args.gpak)
    total = sum(e[2] for e in entries)
    print("条目数 : %d" % len(entries))
    print("头部   : %s" % human(start))
    print("数据区 : %s" % human(total))
    print("文件   : %s" % human(os.path.getsize(args.gpak)))
    groups = {}
    for name, _, ln in entries:
        top = name.split("/")[0] if "/" in name else "(根目录)"
        g = groups.setdefault(top, [0, 0])
        g[0] += 1
        g[1] += ln
    print("\n顶层目录：")
    for top, (n, ln) in sorted(groups.items(), key=lambda kv: -kv[1][1]):
        print("  %-12s %6d 个  %s" % (top, n, human(ln)))
    if args.grep:
        print("\n匹配 %r 的条目：" % args.grep)
        hit = [e[0] for e in entries if args.grep.lower() in e[0].lower()]
        for name in hit[:80]:
            print("  " + name)
        print("  共 %d 个" % len(hit))


def cmd_unpack(args):
    entries, _ = read_index(args.gpak)
    picked = [e for e in entries if not args.only or e[0].startswith(args.only)]
    if not picked:
        print("没有匹配的条目")
        return
    os.makedirs(args.out, exist_ok=True)
    done = 0
    total = len(picked)
    with open(args.gpak, "rb") as f:
        for name, off, ln in picked:
            dst = os.path.join(args.out, name.replace("/", os.sep))
            os.makedirs(os.path.dirname(dst), exist_ok=True)
            f.seek(off)
            left = ln
            with open(dst, "wb") as o:
                while left > 0:
                    chunk = f.read(min(1 << 20, left))
                    if not chunk:
                        raise IOError("文件被截断：" + name)
                    o.write(chunk)
                    left -= len(chunk)
            done += 1
            if done % 500 == 0 or done == total:
                print("\r  %d/%d" % (done, total), end="", flush=True)
    print("\n解包到 %s" % os.path.abspath(args.out))


def cmd_pack(args):
    files = []
    root = os.path.abspath(args.dir)
    for base, dirs, names in os.walk(root):
        for n in names:
            full = os.path.join(base, n)
            rel = os.path.relpath(full, root).replace(os.sep, "/")
            files.append((rel, full))
    files.sort()
    if not files:
        print("目录是空的")
        return
    with open(args.out, "wb") as f:
        f.write(struct.pack("<i", len(files)))
        for rel, full in files:
            b = rel.encode("utf-8")
            f.write(struct.pack("<h", len(b)))
            f.write(b)
            f.write(struct.pack("<i", os.path.getsize(full)))
        for rel, full in files:
            with open(full, "rb") as src:
                while True:
                    chunk = src.read(1 << 20)
                    if not chunk:
                        break
                    f.write(chunk)
    print("打包完成：%s（%d 个文件，%s）"
          % (os.path.abspath(args.out), len(files), human(os.path.getsize(args.out))))


def collect_mod_files(mod_dirs):
    """mod 目录 → {相对路径: 本地文件}，后面的 mod 覆盖前面的。"""
    overlay, sources = {}, {}
    for md in mod_dirs:
        if not os.path.isdir(md):
            raise SystemExit("mod 目录不存在：%s" % md)
        for base, _, names in os.walk(md):
            for n in names:
                full = os.path.join(base, n)
                rel = os.path.relpath(full, md).replace(os.sep, "/")
                low = rel.lower()
                if low in SKIP_NAMES or os.path.basename(low).startswith(SKIP_PREFIX):
                    continue
                overlay[rel] = full
                sources[rel] = md
    return overlay, sources


def cmd_apply(args):
    entries, _ = read_index(args.gpak)
    overlay, sources = collect_mod_files(args.mods)
    if not overlay:
        raise SystemExit("这些 mod 里没有可用的资源文件（只有 description.json？）")

    names = set(e[0] for e in entries)
    replaced = [r for r in overlay if r in names]
    added = [r for r in overlay if r not in names]

    print("mod 文件 %d 个：替换 %d，新增 %d" % (len(overlay), len(replaced), len(added)))
    for r in replaced[:20]:
        print("  替换  " + r)
    if len(replaced) > 20:
        print("  ... 还有 %d 个替换" % (len(replaced) - 20))
    for r in added[:20]:
        print("  新增  " + r)
    if len(added) > 20:
        print("  ... 还有 %d 个新增" % (len(added) - 20))

    if args.dry_run:
        print("\n--dry-run：只看不改，没有写文件")
        return

    new_list = []
    for name, off, ln in entries:
        if name in overlay:
            ln = os.path.getsize(overlay[name])
        new_list.append((name, off, ln, overlay.get(name)))
    for r in sorted(added):
        new_list.append((r, -1, os.path.getsize(overlay[r]), overlay[r]))

    out = args.out
    tmp = out + ".part"
    with open(args.gpak, "rb") as fi, open(tmp, "wb") as fo:
        fo.write(struct.pack("<i", len(new_list)))
        for name, off, ln, src in new_list:
            b = name.encode("utf-8")
            if len(b) > 32767:
                raise ValueError("路径太长：" + name)
            fo.write(struct.pack("<h", len(b)))
            fo.write(b)
            fo.write(struct.pack("<i", ln))

        done = 0
        total = len(new_list)
        for name, off, ln, src in new_list:
            if src is not None:
                with open(src, "rb") as s:
                    while True:
                        chunk = s.read(1 << 20)
                        if not chunk:
                            break
                        fo.write(chunk)
            else:
                fi.seek(off)
                left = ln
                while left > 0:
                    chunk = fi.read(min(1 << 20, left))
                    if not chunk:
                        raise IOError("源文件被截断：" + name)
                    fo.write(chunk)
                    left -= len(chunk)
            done += 1
            if done % 2000 == 0 or done == total:
                print("\r  写出 %d/%d" % (done, total), end="", flush=True)
    os.replace(tmp, out)
    print("\n完成：%s（%s）" % (os.path.abspath(out), human(os.path.getsize(out))))
    print("把它覆盖到手机的 Android/data/ch.plum.mewgenics/files/game/resources.gpak 即可")


def main():
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except Exception:
        pass
    ap = argparse.ArgumentParser(description="Mewgenics resources.gpak 打包工具")
    sub = ap.add_subparsers(dest="cmd", required=True)

    p = sub.add_parser("info", help="看包结构")
    p.add_argument("gpak")
    p.add_argument("--grep", help="筛出包含关键字的路径")
    p.set_defaults(func=cmd_info)

    p = sub.add_parser("unpack", help="解包")
    p.add_argument("gpak")
    p.add_argument("out")
    p.add_argument("--only", help="只解某个顶层目录，如 data")
    p.set_defaults(func=cmd_unpack)

    p = sub.add_parser("pack", help="把目录打成 gpak")
    p.add_argument("dir")
    p.add_argument("out")
    p.set_defaults(func=cmd_pack)

    p = sub.add_parser("apply", help="把 mod 覆盖进 gpak")
    p.add_argument("gpak")
    p.add_argument("--mods", nargs="+", required=True, help="按顺序覆盖的 mod 目录")
    p.add_argument("-o", "--out", required=True)
    p.add_argument("--dry-run", action="store_true", help="只列改动，不写文件")
    p.set_defaults(func=cmd_apply)

    args = ap.parse_args()
    args.func(args)


if __name__ == "__main__":
    main()
