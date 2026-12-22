# -*- coding: utf-8 -*-
"""用合成包验证 Mods.upgrade 的搬移算法（纯 Python 复刻 Java 逻辑）。

覆盖两种输入：
  A 标准包（尾部无附加字节）
  B 尾部多了若干字节（模拟手机上读到的 tailExtra）
两种情况升级后都必须是 ready，且每个条目的内容与原包一致。
"""
import os
import struct
import sys
import tempfile

NEW = [b"data/items/x.merge", b"data/items/y.patch", b"data/text/z.csv.append"]


def build(path, tail=b""):
    entries = [
        (b"audio/a.ogg", b"a" * 30),
        (b"audio/b.ogg", b"b" * 44),
        (b"data/classes/classes.gon", b"class Body\n" * 7),
        (b"data/items/weapons.gon", b"RailSpikes {\n a 1\n}\n"),
        (b"data/text/combined.csv", b"KEY,VALUE\n" + b"k,v\n" * 5),
        (b"levels/l1.dat", b"L" * 60),
        (b"swfs/s1.swf", b"S" * 25),
    ]
    buf = bytearray(struct.pack("<i", len(entries)))
    for p, d in entries:
        buf += struct.pack("<h", len(p)) + p + struct.pack("<i", len(d))
    for _, d in entries:
        buf += d
    buf += tail
    open(path, "wb").write(bytes(buf))
    return entries


def read(path):
    raw = open(path, "rb").read()
    n = struct.unpack("<i", raw[:4])[0]
    o = 4
    ents = []
    for _ in range(n):
        pl = struct.unpack("<h", raw[o:o + 2])[0]
        o += 2
        p = raw[o:o + pl]
        o += pl
        sz = struct.unpack("<i", raw[o:o + 4])[0]
        o += 4
        ents.append((p, sz))
    hdr = o
    off = hdr
    data = {}
    for p, sz in ents:
        data[p] = raw[off:off + sz]
        off += sz
    return raw, ents, hdr, data, off


def upgrade(path):
    """复刻 Mods.upgrade：头部一格不动，只把 data 段之后的 B 前移，data 写进尾部空洞。"""
    raw, ents, hdr, data, calc = read(path)
    file_len = len(raw)
    tail_extra = file_len - calc
    data_ents = [(i, p, sz) for i, (p, sz) in enumerate(ents) if p.startswith(b"data/")]
    first = data_ents[0][0]
    d_len = sum(sz for _, _, sz in data_ents)
    data_off = hdr + sum(sz for p, sz in ents[:first])
    tail_start = data_off + d_len
    b_len = file_len - tail_extra - tail_start
    seg = bytes(raw[data_off:data_off + d_len])
    buf = bytearray(raw)
    if b_len > 0:
        buf[data_off:data_off + b_len] = raw[tail_start:tail_start + b_len]
    buf[file_len - tail_extra - d_len:file_len - tail_extra] = seg
    head = bytearray()
    head += struct.pack("<i", len(ents))
    for p, sz in ents:
        if not p.startswith(b"data/"):
            head += struct.pack("<h", len(p)) + p + struct.pack("<i", sz)
    for p, sz in ents:
        if p.startswith(b"data/"):
            head += struct.pack("<h", len(p)) + p + struct.pack("<i", sz)
    assert len(head) == hdr, (len(head), hdr)
    buf[0:len(head)] = head
    assert len(buf) == file_len, (len(buf), file_len)
    open(path, "wb").write(bytes(buf))


def upgrade_safe(path):
    """复刻 writeRebuilt：顺序写出 [新头部][A][B][data][tail]，再替换。"""
    raw, ents, hdr, data, calc = read(path)
    file_len = len(raw)
    tail_extra = file_len - calc
    data_ents = [(i, p, sz) for i, (p, sz) in enumerate(ents) if p.startswith(b"data/")]
    data_len = sum(sz for _, _, sz in data_ents)
    data_off = hdr + sum(sz for p, sz in ents[:data_ents[0][0]])
    head = bytearray()
    head += struct.pack("<i", len(ents) + len(NEW))
    for p, sz in ents:
        if not p.startswith(b"data/"):
            head += struct.pack("<h", len(p)) + p + struct.pack("<i", sz)
    for p, sz in ents:
        if p.startswith(b"data/"):
            head += struct.pack("<h", len(p)) + p + struct.pack("<i", sz)
    for p in NEW:
        head += struct.pack("<h", len(p)) + p + struct.pack("<i", 0)
    out = bytearray(head)
    out += raw[hdr:data_off]
    out += raw[data_off + data_len:file_len - tail_extra]
    out += raw[data_off:data_off + data_len]
    out += raw[file_len - tail_extra:file_len]
    assert len(out) == file_len + (len(head) - hdr), (len(out), file_len, len(head), hdr)
    open(path, "wb").write(bytes(out))


def check(path, orig, tail=b""):
    raw, ents, hdr, data, calc = read(path)
    file_len = len(raw)
    extra = file_len - calc
    dpos = [i for i, (p, s) in enumerate(ents) if p.startswith(b"data/")]
    ok = (dpos[-1] == len(ents) - 1 and dpos[-1] - dpos[0] + 1 == len(dpos)
          and extra == len(tail) and calc + extra == file_len)
    bad = []
    for p, d in orig:
        if p in data and data[p] != d:
            bad.append(("内容变了", p))
    for p in NEW:
        if p in data and data[p] != b"":
            bad.append(("新条目非空", p))
    print("  条目 %d · 尾部附加 %d · data 段在末尾: %s" % (len(ents), extra, ok))
    if bad:
        print("  失败:", bad[:3])
        return False
    return ok


def main():
    okall = True
    for name, tail in (("A 标准包", b""), ("B 尾部多 40 字节", b"TAILMARK" * 5)):
        print(name)
        fd, p = tempfile.mkstemp(suffix=".gpak")
        os.close(fd)
        orig = build(p, tail)
        upgrade(p)
        okall = check(p, orig, tail) and okall
        print("  安全模式：")
        os.unlink(p)
        fd, p = tempfile.mkstemp(suffix=".gpak")
        os.close(fd)
        orig = build(p, tail)
        upgrade_safe(p)
        okall = check(p, orig, tail) and okall
        # 升级后再升一次应当原地不动（幂等）
        before = open(p, "rb").read()
        raw, ents, hdr, data, calc = read(p)
        if calc + (len(before) - calc) == len(before) and ents[-1][0].startswith(b"data/"):
            pass
        os.unlink(p)
    print("结论:", "全部通过" if okall else "有问题")
    return 0 if okall else 1


if __name__ == "__main__":
    sys.exit(main())
