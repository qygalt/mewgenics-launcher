#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""找出“只被取地址、从未被直接调用”的 guest 函数（= 翻译器里缺失的条目）。

崩溃现场（v51 的 runtime.log）：
    FATAL: dispatch to unknown guest address 0x1408e3c20
    rip 0x1408e78d0  r8 0x1408e3c20
调用点 0x1408e46db 是 `callq 0x1408e7890`，之前一条是
    leaq -0xab5(%rip), %r8      # 0x1408e3c20
也就是说 0x1408e3c20 是当**函数指针**传进去的谓词（std::erase_if 的比较器）。
pdata 只记录需要展开的函数，纯叶子（不分配栈、不调用别人）没有条目，
所以我们的 catalog 里没有它；generate64 的闭包只看 `dispatch(c, 0x..)` 字面量，
指针形式的回调它就看不到了。

于是这里直接扫：把 catalog 每个函数的机器码反汇编一遍，收集所有
`lea reg,[rip+disp]` 落回 .text 的目标，再筛掉不像函数的（跳表、字符串）。
"""
import os
import re
import struct
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.join(HERE, 'src')
LIFT = os.path.join(SRC, 'third_party', 'pcrecomp', 'tools', 'lift')
sys.path.insert(0, LIFT)

import capstone
from generate64 import read_pe, make_reader, plausible_code


def load_ranges(funcs_path):
    out = []
    with open(funcs_path) as f:
        for ln in f:
            p = ln.split()
            if len(p) < 2:
                continue
            out.append((int(p[0], 16), int(p[1], 16)))
    out.sort()
    return out


def load_known(dispatch_c):
    s = open(dispatch_c, encoding='utf-8', errors='replace').read()
    return set(int(m.group(1), 16) for m in re.finditer(r'\{\s*0x([0-9A-Fa-f]+)ull,', s))


def main():
    exe = os.path.join(SRC, 'ref', 'Mewgenics.exe')
    funcs = os.path.join(SRC, 'work', 'funcs.txt')
    disp = os.path.join(SRC, 'gen', 'recomp_dispatch.c')
    data, base, soi, entry, secs, imp, reloc, relocsz = read_pe(exe)
    read_va = make_reader(data, base, secs)
    text_lo = base + [s for s in secs if s[0] == '.text'][0][1]
    text_hi = text_lo + [s for s in secs if s[0] == '.text'][0][2]
    known = load_known(disp)
    ranges = load_ranges(funcs)
    print('[*] catalog ranges %d, dispatch entries %d' % (len(ranges), len(known)), flush=True)

    md = capstone.Cs(capstone.CS_ARCH_X86, capstone.CS_MODE_64)
    md.detail = True
    hits = {}
    n = 0
    for lo, size in ranges:
        try:
            code = read_va(lo, size)
        except KeyError:
            continue
        for ins in md.disasm(code, lo):
            n += 1
            if ins.mnemonic == 'lea' and len(ins.operands) == 2:
                m = ins.operands[1]
                if m.type == capstone.x86.X86_OP_MEM and m.mem.base == capstone.x86.X86_REG_RIP:
                    t = (ins.address + ins.size + m.mem.disp) & 0xFFFFFFFFFFFFFFFF
                    if text_lo <= t < text_hi:
                        hits.setdefault(t, []).append(ins.address)
    print('[*] %d instructions, %d distinct lea targets into .text' % (n, len(hits)), flush=True)

    cand = {}
    for t, srcs in hits.items():
        if t in known:
            continue
        if plausible_code(read_va, t):
            cand[t] = srcs
    print('[*] %d are not catalogued but decode as code' % len(cand), flush=True)
    al = sorted(t for t in cand if t % 16 == 0)
    print('[*] of those %d are 16-byte aligned' % len(al), flush=True)
    out = os.path.join(HERE, 'work', 'callback_addrs.txt')
    os.makedirs(os.path.dirname(out), exist_ok=True)
    with open(out, 'w') as f:
        for t in sorted(cand):
            f.write('%X %d\n' % (t, len(cand[t])))
    print('[*] written', out)
    for t in al[:40]:
        print('    %#x  <- %s' % (t, ', '.join('%#x' % s for s in cand[t][:3])))


if __name__ == '__main__':
    main()
