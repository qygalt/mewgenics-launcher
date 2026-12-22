# -*- coding: utf-8 -*-
"""复刻 Mods.upgrade 的「断点续做」逻辑，验证三个中断点都能接上。

包布局故意做成 data/ 在中间、后面还有非 data 条目（正是真机包的样子），
这样才能抓出「重排时把 data 之后的非 data 条目写两遍」的 bug。
"""
import os
import struct
import sys
import tempfile
import zlib

BASE = [
    (b"audio/a.ogg", b"a" * 30),
    (b"audio/b.ogg", b"b" * 44),
    (b"data/classes/classes.gon", b"class Body\n" * 7),
    (b"data/items/weapons.gon", b"RailSpikes {\n a 1\n}\n"),
    (b"data/text/combined.csv", b"KEY,VALUE\n" + b"k,v\n" * 5),
]

# B 段（data 之后的非 data 条目）：真包是 levels 1.6GB，比 data 段大得多
BIG = (b"levels/l1.dat", b"L" * 60), (b"levels/b2.dat", b"B" * 400)
SMALL = (b"levels/l1.dat", b"L" * 4), (b"swfs/s1.swf", b"S" * 3)


class Pkg(object):
    def __init__(self, entries, tail=b""):
        self.entries = list(entries)
        self.tail = tail
        buf = bytearray(struct.pack("<i", len(self.entries)))
        for p, d in self.entries:
            buf += struct.pack("<h", len(p)) + p + struct.pack("<i", len(d))
        for _, d in self.entries:
            buf += d
        buf += tail
        self.buf = bytes(buf)


def geo(buf):
    n = struct.unpack("<i", buf[:4])[0]
    o = 4
    ents = []
    for _ in range(n):
        pl = struct.unpack("<h", buf[o:o + 2])[0]
        o += 2
        p = buf[o:o + pl]
        o += pl
        sz = struct.unpack("<i", buf[o:o + 4])[0]
        o += 4
        ents.append((p, sz))
    hdr = o
    off = hdr
    data = {}
    for p, sz in ents:
        data[p] = buf[off:off + sz]
        off += sz
    calc = off
    file_len = len(buf)
    tail_extra = file_len - calc
    dpos = [i for i, (p, s) in enumerate(ents) if p.startswith(b"data/")]
    d_len = sum(ents[i][1] for i in dpos)
    data_off = hdr + sum(ents[i][1] for i in range(dpos[0]))
    return dict(ents=ents, hdr=hdr, file_len=file_len, tail_extra=tail_extra,
                d_len=d_len, data_off=data_off, tail_start=data_off + d_len,
                data_at_end=file_len - tail_extra - d_len, data=data)


def new_header(ents):
    out = bytearray(struct.pack("<i", len(ents)))
    for p, sz in ents:
        if not p.startswith(b"data/"):
            out += struct.pack("<h", len(p)) + p + struct.pack("<i", sz)
    for p, sz in ents:
        if p.startswith(b"data/"):
            out += struct.pack("<h", len(p)) + p + struct.pack("<i", sz)
    return bytes(out)


def crc(b):
    return zlib.crc32(b) & 0xFFFFFFFF


def seg_valid(seg, file_len, d_len):
    if seg is None:
        return False
    if len(seg) not in (d_len + 8, d_len + 16):
        return False
    return struct.unpack("<q", seg[d_len:d_len + 8])[0] == file_len


def seg_prog(seg, d_len):
    return struct.unpack("<q", seg[d_len + 8:d_len + 16])[0] if len(seg) == d_len + 16 else -1


def set_prog(seg, d_len, done):
    if len(seg) == d_len + 8:
        seg = seg + struct.pack("<q", 0)
    return seg[:d_len + 8] + struct.pack("<q", done)


def upgrade(buf, seg=None, crash_after=None):
    """返回 (buf, seg)；crash_after 取 'move' / 'back' 模拟中断。"""
    g = geo(buf)
    d_len, data_at_end, data_off = g["d_len"], g["data_at_end"], g["data_off"]
    tail_start, file_len = g["tail_start"], g["file_len"]
    b_len = file_len - g["tail_extra"] - tail_start
    buf = bytearray(buf)

    backed = seg_valid(seg, file_len, d_len)
    tail_done = False
    prog = 0
    if backed:
        tail_done = crc(bytes(buf[data_at_end:data_at_end + d_len])) == crc(seg[:d_len])
        if not tail_done:
            prog = seg_prog(seg, d_len)
            if prog < 0:
                if crc(bytes(buf[data_off:data_off + d_len])) == crc(seg[:d_len]):
                    prog = 0
                    seg = seg + struct.pack("<q", 0)
                else:
                    raise AssertionError("旧版备份 + 已搬过 -> 只能重新导入")

    if not tail_done:
        if not backed:
            seg = bytes(buf[data_off:data_off + d_len]) + struct.pack("<q", file_len) \
                + struct.pack("<q", 0)
        cap = max(1, min(8 << 20, d_len))
        while prog < b_len:
            n = min(cap, b_len - prog)
            buf[data_off + prog:data_off + prog + n] = bytes(buf[tail_start + prog:tail_start + prog + n])
            prog += n
            seg = set_prog(seg, d_len, prog)
            if crash_after == "move" and prog >= b_len // 2:
                return bytes(buf), seg
        if crash_after == "move":
            pass
        buf[data_at_end:data_at_end + d_len] = seg[:d_len]
        if crash_after == "back":
            return bytes(buf), seg

    head = new_header(g["ents"])
    assert len(head) == g["hdr"], "条目表重排后长度变了: %d != %d（多了 %d）" % (
        len(head), g["hdr"], len(head) - g["hdr"])
    buf[0:len(head)] = head
    return bytes(buf), seg


def check(buf, pkg):
    g = geo(bytes(buf))
    ents = g["ents"]
    dpos = [i for i, (p, s) in enumerate(ents) if p.startswith(b"data/")]
    ready = (bool(dpos) and dpos[-1] == len(ents) - 1
             and dpos[-1] - dpos[0] + 1 == len(dpos)
             and g["tail_extra"] == len(pkg.tail)
             and g["d_len"] > 0)
    bad = [p for p, d in pkg.entries if g["data"][p] != d]
    return ready, bad, len(ents), g["tail_extra"]


def run(name, entries, tail, crash):
    pkg = Pkg(entries, tail)
    g = geo(pkg.buf)
    seg = pkg.buf[g["data_off"]:g["data_off"] + g["d_len"]] + struct.pack("<q", len(pkg.buf)) \
        + struct.pack("<q", 0)
    try:
        buf, seg = upgrade(pkg.buf, seg, crash)
        if crash:
            buf, seg = upgrade(buf, seg)  # 第二次点击，从断点续
    except AssertionError as e:
        print("  %-26s 拒绝续做（%s）" % (name, e))
        return "refused"
    ready, bad, n, extra = check(buf, pkg)
    ok = ready and not bad
    print("  %-26s 条目 %d · 尾部附加 %d · 内容一致 %s · %s"
          % (name, n, extra, "是" if not bad else bad[:2], "通过" if ok else "失败"))
    return ok


def main():
    okall = True
    tails = [("无尾部附加", b""), ("尾部多 40 字节", b"TAILMARK" * 5)]

    print("原包布局检查：")
    pkg = Pkg(BASE + list(BIG))
    g = geo(pkg.buf)
    dpos = [i for i, (p, s) in enumerate(g["ents"]) if p.startswith(b"data/")]
    print("  data 条目位于 %s / 共 %d 条，后面还有 %d 条非 data"
          % (dpos, len(g["ents"]), len(g["ents"]) - 1 - dpos[-1]))
    okall = okall and dpos[-1] != len(g["ents"]) - 1

    print("一次跑完：")
    for tn, tail in tails:
        okall = (run(tn, BASE + list(BIG), tail, None) is True) and okall

    print("搬到一半崩掉（B 已前移、data 未写回）：")
    for tn, tail in tails:
        okall = (run(tn, BASE + list(BIG), tail, "move") is True) and okall

    print("写回一半崩掉（data 已到末尾、条目表未更新）：")
    for tn, tail in tails:
        okall = (run(tn, BASE + list(BIG), tail, "back") is True) and okall

    print("退化包（B 比 data 段短，搬移时源区重叠）：")
    r = run("崩在搬移阶段", BASE + list(SMALL), b"", "move")
    okall = (r is True) and okall
    r = run("一次跑完", BASE + list(SMALL), b"", None)
    okall = (r is True) and okall

    print("旧版备份（没有进度记录）：")
    pkg = Pkg(BASE + list(BIG))
    g = geo(pkg.buf)
    old = pkg.buf[g["data_off"]:g["data_off"] + g["d_len"]] + struct.pack("<q", len(pkg.buf))
    # 一个字节都没搬 -> 可以重来
    buf, _ = upgrade(pkg.buf, old)
    ready, bad, n, extra = check(buf, pkg)
    print("  %-26s %s" % ("未开始", "通过" if ready and not bad else "失败"))
    okall = okall and ready and not bad
    # 搬到一半但没有进度记录 -> 只能重新导入
    moved = bytearray(pkg.buf)
    half = g["d_len"]
    moved[g["data_off"]:g["data_off"] + half] = pkg.buf[g["tail_start"]:g["tail_start"] + half]
    try:
        upgrade(bytes(moved), old)
        print("  %-26s 意外续做了 —— 失败" % "搬过一半")
        okall = False
    except AssertionError:
        print("  %-26s 已拒绝（不会继续破坏）—— 通过" % "搬过一半")

    print("结论:", "全部通过" if okall else "有问题")
    return 0 if okall else 1


if __name__ == "__main__":
    sys.exit(main())
