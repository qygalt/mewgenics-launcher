#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
patch_gpak_shader.py —— 在 resources.gpak 里原地替换单个文件（等长改写）

为什么要「原地」，为什么要「等长」
--------------------------------------------------------------------------
gpak 没有偏移表，条目数据按条目表顺序首尾相接：

    int32 count
    repeat count: int16 pathLen / bytes path / int32 size
    bytes data[count]          ← 从这里开始，一个挨一个

所以每个文件的物理位置 = 头部长度 + 前面所有文件 size 之和。替换后的
字节数只要 **和原来完全一致**，后面所有文件的偏移都不动，条目表也不用
重写，5 GB 里只有那几千字节发生变化。

长度一变就得整体挪位（v20 的旧重排包就是这么来的，后来发现会让游戏
闪退，已废弃）。所以这里强制「等长」，多出来的空间用 shader 注释 +
空格补齐 —— GLSL 里文件末尾的注释和空白是合法的，编译器会直接忽略。

用法
--------------------------------------------------------------------------
    # 生成改好的新包（不覆盖原包）
    python patch_gpak_shader.py 原包 新包 shaders/noise_and_vignette.shader 新shader文件

    # 只校验一份包
    python patch_gpak_shader.py --verify 新包 shaders/noise_and_vignette.shader
"""
import os
import struct
import sys
import zlib


def read_index(f, n=None):
    """读条目表 -> [(path, size, offset)]，不读数据。"""
    f.seek(0)
    raw = f.read(4)
    if len(raw) != 4:
        raise ValueError("文件太短，不是 gpak")
    count = struct.unpack("<i", raw)[0]
    entries = []
    for _ in range(count):
        l = struct.unpack("<h", f.read(2))[0]
        path = f.read(l).decode("utf-8", "replace")
        size = struct.unpack("<i", f.read(4))[0]
        entries.append((path, size))
    head = f.tell()
    out = []
    pos = head
    for path, size in entries:
        out.append((path, size, pos))
        pos += size
    return out, head


def data_fingerprint(entries):
    """data/ 段 227 条 (path,size) 的 CRC32 —— 与启动器、modready.py 同算法。"""
    c = 0
    for path, size, _ in entries:
        if path.startswith("data/"):
            c = zlib.crc32((path + "\n" + str(size) + "\n").encode("utf-8"), c)
    return "%08x" % (c & 0xFFFFFFFF)


def pad_to(data, size):
    """用注释 + 空格把内容补到 size 字节。"""
    if len(data) == size:
        return data
    need = size - len(data)
    if need < 4:
        return data + b" " * need
    head = b"\r\n// [mewfix] pad: keep this entry's byte length identical\r\n"
    if len(head) > need:
        head = b"\r\n//" + b"-" * (need - 4) + b"\r\n"
        return data + head
    return data + head + b" " * (need - len(head))


def copy_range(src, dst, start, length, block=8 << 20):
    src.seek(start)
    dst.seek(start)
    left = length
    while left > 0:
        n = min(block, left)
        buf = src.read(n)
        if not buf:
            raise IOError("源文件提前结束")
        dst.write(buf)
        left -= n


def main():
    args = sys.argv[1:]
    verify_only = False
    if args and args[0] == "--verify":
        verify_only = True
        args = args[1:]
    if verify_only:
        if len(args) < 1:
            print(__doc__)
            return 2
        pak = args[0]
        want = args[1] if len(args) > 1 else "shaders/noise_and_vignette.shader"
        with open(pak, "rb") as f:
            entries, head = read_index(f)
            hit = [e for e in entries if e[0] == want]
            if not hit:
                print("MISS", want)
                return 1
            path, size, off = hit[0]
            f.seek(off)
            blob = f.read(size)
        print("文件大小", os.path.getsize(pak))
        print("条目数", len(entries), "头部", head)
        print("数据指纹", data_fingerprint(entries))
        print("目标条目", path, size, "offset", off, "crc %08x" % (zlib.crc32(blob) & 0xFFFFFFFF))
        print("含模糊半径 blurstrx:", b"blurstrx" in blob)
        print("含 mewfix 标记:", b"[mewfix]" in blob)
        return 0

    if len(args) < 4:
        print(__doc__)
        return 2
    src_path, dst_path, want, new_path = args[0], args[1], args[2], args[3]

    with open(src_path, "rb") as f:
        entries, head = read_index(f)
        hit = [e for e in entries if e[0] == want]
        if not hit:
            print("源包里没有", want)
            return 1
        path, size, off = hit[0]
        f.seek(off)
        old = f.read(size)
        print("源包条目", path, size, "offset", off, "crc %08x" % (zlib.crc32(old) & 0xFFFFFFFF))
        print("源包大小", os.path.getsize(src_path), "条目数", len(entries), "数据指纹", data_fingerprint(entries))

        new = open(new_path, "rb").read()
        if len(new) > size:
            print("新文件 %d 字节，比原条目 %d 还大，无法原地替换" % (len(new), size))
            return 1
        blob = pad_to(new, size)
        assert len(blob) == size

        print("复制到", dst_path)
        with open(dst_path, "wb") as g:
            copy_range(f, g, 0, os.path.getsize(src_path))
            g.seek(off)
            g.write(blob)
            g.flush()
            os.fsync(g.fileno())
    print("写入完成，校验中……")
    with open(dst_path, "rb") as f:
        entries2, head2 = read_index(f)
        hit2 = [e for e in entries2 if e[0] == want]
        path2, size2, off2 = hit2[0]
        f.seek(off2)
        blob2 = f.read(size2)
    ok = True
    if entries2 != entries:
        print("!! 条目表变了")
        ok = False
    if data_fingerprint(entries2) != data_fingerprint(entries):
        print("!! 数据指纹变了")
        ok = False
    if blob2 != blob or off2 != off:
        print("!! 写入内容/位置不对")
        ok = False
    if os.path.getsize(dst_path) != os.path.getsize(src_path):
        print("!! 文件大小变了")
        ok = False
    print("新包大小", os.path.getsize(dst_path), "条目数", len(entries2),
          "数据指纹", data_fingerprint(entries2))
    print("条目 crc %08x" % (zlib.crc32(blob2) & 0xFFFFFFFF), "大小", len(blob2))
    print("结果", "OK" if ok else "FAIL")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
