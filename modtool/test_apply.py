#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""PC 端复刻 Mods.java 的算法，用来验证合并结果与 gpak 写回是否正确。

只做验证，不参与打包。
"""
import io
import json
import os
import re
import struct
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
GP = os.path.join(HERE, 'build', 'resources.gpak')
AM = os.path.join(ROOT, 'mewgenics-touch-mod', 'patch', 'assets', 'mods')
MAN = os.path.join(HERE, 'build', 'manifest.json')


# ------------------------------------------------------------------ gon 合并

def match_brace(s, open_i):
    depth = 0
    in_str = False
    i = open_i
    n = len(s)
    while i < n:
        c = s[i]
        if in_str:
            if c == '\\':
                i += 2
                continue
            if c == '"':
                in_str = False
            i += 1
            continue
        if c == '"':
            in_str = True
        elif c == '/' and i + 1 < n and s[i + 1] == '/':
            while i < n and s[i] != '\n':
                i += 1
            continue
        elif c == '{':
            depth += 1
        elif c == '}':
            depth -= 1
            if depth == 0:
                return i
        i += 1
    return -1


def scan_gon(s, out, stray):
    i, n = 0, len(s)
    while i < n:
        c = s[i]
        if c == '\ufeff' or c.isspace():
            i += 1
            continue
        if c == '/' and i + 1 < n and s[i + 1] == '/':
            while i < n and s[i] != '\n':
                i += 1
            continue
        st = i
        while i < n and not s[i].isspace() and s[i] != '{':
            i += 1
        name = s[st:i]
        j = i
        while j < n and s[j].isspace():
            j += 1
        if j < n and s[j] == '{':
            close = match_brace(s, j)
            if close < 0:
                stray.append(s[st:])
                return
            body = s[j + 1:close].strip()
            if name in out:
                out[name] += '\n' + body
            else:
                out[name] = body
            i = close + 1
        else:
            eol = s.find('\n', st)
            if eol < 0:
                eol = n
            stray.append(s[st:eol] + '\n')
            i = eol


def merge_gon(parts):
    out = {}
    stray = []
    for p in parts:
        scan_gon(p.decode('utf-8'), out, stray)
    sb = ''.join(stray)
    for k, v in out.items():
        sb += '%s {\n%s\n}\n' % (k, v.strip())
    return sb.encode('utf-8')


def concat_csv(parts):
    sb = []
    header = False
    for p in parts:
        s = p.decode('utf-8')
        if s.startswith('\ufeff'):
            s = s[1:]
        for ln in re.split(r'\r?\n', s):
            if not ln.strip():
                continue
            if ln.startswith('KEY,'):
                if not header:
                    sb.append(ln)
                    header = True
                continue
            sb.append(ln)
    return ('\n'.join(sb) + '\n').encode('utf-8')


# ------------------------------------------------------------------ gpak io

def read_index(path):
    f = open(path, 'rb')
    n = struct.unpack('<i', f.read(4))[0]
    ents = []
    for _ in range(n):
        l = struct.unpack('<h', f.read(2))[0]
        p = f.read(l).decode('utf-8')
        sz = struct.unpack('<i', f.read(4))[0]
        ents.append([p, sz])
    hdr = f.tell()
    f.close()
    off = hdr
    for e in ents:
        e.append(off)
        off += e[1]
    return ents, hdr, off


def main():
    ents, hdr, total = read_index(GP)
    print('条目 %d 头部 %d 总长 %d' % (len(ents), hdr, total))
    man = json.load(io.open(MAN, encoding='utf-8'))
    data_start = next(i for i, e in enumerate(ents) if e[0].startswith('data/'))
    assert all(e[0].startswith('data/') for e in ents[data_start:]), 'data 段不连续'
    data_off = ents[data_start][2]
    print('data 段 #%d 起于 %d 共 %d 条' % (data_start, data_off, len(ents) - data_start))

    enabled = [] if '--none' in sys.argv else [m for m in man['mods'] if m['default']]
    on = {m['id']: set(f['path'] for f in m['files']) for m in enabled}
    print('默认启用：', [m['id'] for m in enabled])

    base_dir = os.path.join(AM, '_base')
    fresh = set(man['newPaths'])

    def content(path, old):
        parts = []
        for m in enabled:
            if path in on[m['id']]:
                with open(os.path.join(AM, m['id'], path.replace('/', os.sep)), 'rb') as fh:
                    parts.append(fh.read())
        if not parts:
            bp = os.path.join(base_dir, path.replace('/', os.sep))
            if os.path.exists(bp):
                with open(bp, 'rb') as fh:
                    return fh.read()
            if path in fresh:
                return b''
            return old
        if len(parts) == 1:
            return parts[0]
        if path.endswith('.gon.merge') or path.endswith('.gon.patch'):
            return merge_gon(parts)
        if path.endswith('.csv.append'):
            return concat_csv(parts)
        return parts[0]

    f = open(GP, 'rb')
    f.seek(data_off)
    old = f.read(total - data_off)
    f.close()

    # 逐条重建 data 段
    out = io.BytesIO()
    sizes = [e[1] for e in ents]
    o = 0
    stats = []
    for i in range(data_start, len(ents)):
        path, sz, _ = ents[i]
        blob = content(path, old[o:o + sz])
        o += sz
        sizes[i] = len(blob)
        stats.append((path, sz, len(blob)))
        out.write(blob)
    body = out.getvalue()

    # 头部
    hb = io.BytesIO()
    hb.write(struct.pack('<i', len(ents)))
    for i, e in enumerate(ents):
        pb = e[0].encode('utf-8')
        hb.write(struct.pack('<h', len(pb)))
        hb.write(pb)
        hb.write(struct.pack('<i', sizes[i]))
    head = hb.getvalue()
    assert len(head) == hdr, (len(head), hdr)

    # 写回
    f = open(GP, 'r+b')
    f.seek(0)
    f.write(head)
    f.seek(data_off)
    f.write(body)
    f.truncate(data_off + len(body))
    f.close()

    changed = [s for s in stats if s[1] != s[2]]
    print('改动的 data 条目 %d 个：' % len(changed))
    for p, a, b in changed:
        print('   %-48s %8d -> %8d' % (p, a, b))
    print('新总长 %d' % (data_off + len(body)))

    # 复检
    ents2, hdr2, total2 = read_index(GP)
    assert hdr2 == hdr, '头部长度变了'
    assert total2 == os.path.getsize(GP), '长度不自洽'
    print('复检通过：条目 %d，长度 %d' % (len(ents2), total2))


if __name__ == '__main__':
    main()
