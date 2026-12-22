#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把 catalog 漏掉的 guest 函数补翻译进 gen（幂等）。

背景：.pdata 不记录“纯叶子”函数，我们的 funcs.txt 就是这么来的，所以
像 0x1408E3C20 这种只被 lea 取地址、当回调传出去的函数没有条目，
运行到它就 FATAL: dispatch to unknown guest address。

find_callbacks.py 已经把这些地址扫出来了（work/callback_addrs.txt）。
这里只做三件事：
  1. 用与 generate64.py 完全相同的 Lifter 设置翻译这些地址，并做一轮闭包
     （新函数体里出现的 dispatch(c, 0x..) 字面量、以及它们 lea 取到的地址）；
  2. 函数体追加到 gen/recomp_funcs_0140.c（最后一个单元）末尾，带标记，重跑时先截断；
  3. 声明与分发表条目写进 gen/recomp_dispatch.c（整表重写，计数同步）。

只碰这两个 .c，不新增编译单元 —— 新增文件会触发 CMake glob 重配置，
而这台机器上 cmake 会在 SDL3 的 try_compile 上卡好几分钟。也绝不碰
recomp_funcs.h：那个头被 141 个单元包含，动一下就是全量重编。

用法: python lift_extra.py [地址清单]
"""
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.join(HERE, 'src')
GEN = os.path.join(SRC, 'gen')
LIFT = os.path.join(SRC, 'third_party', 'pcrecomp', 'tools', 'lift')
sys.path.insert(0, LIFT)

import lift64_cpu
from generate64 import read_pe, make_reader, plausible_code, eh_tables

DISPATCH_RE = re.compile(r'dispatch(?:_jmp)?\(c, 0x([0-9A-Fa-f]+)ull\)')

BODY_UNIT = os.path.join(GEN, 'recomp_funcs_0140.c')
DISP_C = os.path.join(GEN, 'recomp_dispatch.c')
MARK_BODY = '/* ==== extras: catalog-missing callbacks (lift_extra.py) ==== */\n'
MARK_DECL = '/* ==== extras: declarations (lift_extra.py) ==== */\n'


def write_locked(path, text, enc='utf-8', err='surrogateescape'):
    """Windows: 杀软/索引会短暂占住文件，'w' 直接 PermissionError。用 r+b 写回。"""
    import time
    data = text.encode(enc, err)
    for _ in range(60):
        try:
            if os.path.exists(path):
                with open(path, 'r+b') as f:
                    f.write(data)
                    f.truncate()
            else:
                with open(path, 'wb') as f:
                    f.write(data)
            return
        except PermissionError:
            time.sleep(0.5)
    raise SystemExit('locked: %s' % path)


def load_addrs(path):
    out = []
    for ln in open(path):
        p = ln.split()
        if p:
            out.append(int(p[0], 16))
    return out


def main():
    addrs_path = sys.argv[1] if len(sys.argv) > 1 else os.path.join(HERE, 'work', 'callback_addrs.txt')
    exe = os.path.join(SRC, 'ref', 'Mewgenics.exe')
    funcs = os.path.join(SRC, 'work', 'funcs.txt')

    data, base, soi, entry, secs, imp, reloc, relocsz = read_pe(exe)
    lift64_cpu.IMAGE_BASE = base
    read_va = make_reader(data, base, secs)
    text_lo = base + [s for s in secs if s[0] == '.text'][0][1]
    text_hi = text_lo + [s for s in secs if s[0] == '.text'][0][2]

    lf = lift64_cpu.Lifter(image_size=soi, read_va=read_va, image_base=base)
    eh_starts, _handlers = eh_tables(data, base, secs)
    lf.eh_funcs = eh_starts

    disp_src = open(DISP_C, encoding='utf-8').read()
    known = set(int(m.group(1), 16) for m in re.finditer(r'\{\s*0x([0-9A-Fa-f]+)ull,', disp_src))
    for ln in open(funcs):
        p = ln.split()
        if p:
            known.add(int(p[0], 16))
    base_known = set(known)                      # 原始表，写回时以它为准

    pending = [a for a in dict.fromkeys(load_addrs(addrs_path))]
    print('[*] extras to lift: %d, known entries %d' % (len(pending), len(base_known)), flush=True)

    bodies = {}
    order = []
    rounds = 0
    while pending and rounds < 8:
        rounds += 1
        starts = sorted(known)
        import bisect
        nxt = set()
        for va in pending:
            i = bisect.bisect_right(starts, va)
            end = starts[i] if i < len(starts) else text_hi
            size = min(end - va, 0x10000)
            if size <= 0:
                print('    skip %#x (empty extent)' % va)
                continue
            name = 'L_%012X' % va
            try:
                body = lf.lift_function(read_va(va, size), va, name=name)
            except Exception as e:
                body = ('/* ERROR %#x: %s */\nvoid %s(CPU *c_) { (void)c_; '
                        'RECOMP_TODO(%#x, "lift error"); }' % (va, e, name, va))
            bodies[va] = body
            order.append(va)
            known.add(va)
            order = [a for a in dict.fromkeys(order)]
            for m in DISPATCH_RE.finditer(body):
                t = int(m.group(1), 16)
                if text_lo <= t < text_hi and t not in known:
                    nxt.add(t)
            for t in lf.lea_targets:
                if text_lo <= t < text_hi and t not in known and plausible_code(read_va, t):
                    nxt.add(t)
            lf.lea_targets.clear()
        pending = sorted(nxt)
        if pending:
            print('[*] closure round %d: +%d more' % (rounds, len(pending)), flush=True)
    lf.lea_targets.clear()

    order = sorted(set(order))

    # ---- 1. 函数体追加到最后一个单元 ----
    src = open(BODY_UNIT, encoding='utf-8', errors='surrogateescape').read()
    i = src.find(MARK_BODY)
    if i >= 0:
        src = src[:i]
    if not src.endswith('\n'):
        src += '\n'
    block = MARK_BODY
    for va in order:
        block += bodies[va].rstrip('\n') + '\n\n'
    write_locked(BODY_UNIT, src + block)
    print('[*] %d bodies appended to recomp_funcs_0140.c' % len(order))

    # ---- 2. 分发表整体重写（原表 + extras） ----
    entries = re.findall(r'\{\s*0x([0-9A-Fa-f]+)ull,\s*(L_[0-9A-F]+)\s*\}', disp_src)
    table = {}
    for va_s, fn in entries:
        table[int(va_s, 16)] = fn
    for va in order:
        table.setdefault(va, 'L_%012X' % va)
    tail = disp_src[disp_src.index('const uint32_t recomp_dispatch_count'):]
    prefix = disp_src[:disp_src.index('const recomp_entry_t recomp_dispatch_table[] = {')]
    # 去掉上一次写进去的声明块
    j = prefix.find(MARK_DECL)
    if j >= 0:
        prefix = prefix[:j]
    decls = MARK_DECL + ''.join('void L_%012X(CPU *c);\n' % va for va in order) + '\n'
    out = [prefix.rstrip('\n') + '\n\n', decls,
           'const recomp_entry_t recomp_dispatch_table[] = {\n']
    for va in sorted(table):
        out.append('    { 0x%Xull, %s },\n' % (va, table[va]))
    out.append('};\n\nconst uint32_t recomp_dispatch_count = %d;\n' % len(table))
    write_locked(DISP_C, ''.join(out))
    print('[*] dispatch table rewritten: %d entries (was %d), %d extras'
          % (len(table), len(entries), len(order)))
    nerr = sum(1 for v in order if bodies[v].startswith('/* ERROR'))
    ntodo = sum(bodies[v].count('RECOMP_TODO(') for v in order)
    print('[*] %d lift errors, %d RECOMP_TODO in the new bodies' % (nerr, ntodo))
    for va in order[:5]:
        print('    %#x -> %d bytes of C' % (va, len(bodies[va])))


if __name__ == '__main__':
    main()
