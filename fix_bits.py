#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把 gen/*.c 里的 tzcnt / lzcnt / pextrd 换成真实语义（幂等，二进制安全）。

崩溃现场（v50 的 runtime.log）：
    [todo] 0x140a593d0: tzcnt rax, rcx
    guest rip 0x140a597de   <- 用 tzcnt 的结果当索引
    rax 0x8a8a8a8a7e6cc27e  <- 结果没写进 rax，调用者的旧值被拿去 >> 3 当偏移

0x140A593D0 的函数体就是 `tzcnt rax,rcx; shr eax,3; ret` —— 位图扫描里的
“第几个字节”，返回值直接当数组下标。跳过 tzcnt 就必然越界。

所以这里只补三类语义明确、生成代码形式固定的指令：
    tzcnt r,r      -> __builtin_ctz(ll)（源为 0 时返回 32/64，同时 CF=ZF=1）
    lzcnt r,r      -> __builtin_clz(ll)
    pextrd r,xmm,i -> xmm.u32[i]（注意这是 SSE4.1 的提取，不是 BMI2 的 pext）

全部写成自包含语句块，不依赖新头文件，只重编真正含这些指令的单元。

用法: python fix_bits.py [gen 目录]
"""
import os
import re
import sys
import time

R32 = {'eax': 'rax', 'ebx': 'rbx', 'ecx': 'rcx', 'edx': 'rdx',
       'esi': 'rsi', 'edi': 'rdi', 'ebp': 'rbp', 'esp': 'rsp'}
for _i in range(8, 16):
    R32['r%dd' % _i] = 'r%d' % _i
REG64 = {'rax', 'rbx', 'rcx', 'rdx', 'rsi', 'rdi', 'rbp', 'rsp'} | {'r%d' % i for i in range(8, 16)}


def bits_code(op, dst, src):
    """tzcnt / lzcnt：dst = 前导/尾随零个数，源为 0 时返回位宽并置 CF=ZF=1。"""
    if dst not in R32 and dst not in REG64:
        raise ValueError('dst %s' % dst)
    if src not in R32 and src not in REG64:
        raise ValueError('src %s' % src)
    d = R32.get(dst, dst)
    s = R32.get(src, src)
    if dst in R32:          # 32 位形式，结果零扩展到 64
        builtin = '__builtin_ctz' if op == 'tzcnt' else '__builtin_clz'
        return ('{ uint32_t _v = (uint32_t)R32(c->%s); c->cf = c->zf = (_v == 0); '
                'SET32(c->%s, _v ? (uint32_t)%s(_v) : 32u); }' % (s, d, builtin))
    builtin = '__builtin_ctzll' if op == 'tzcnt' else '__builtin_clzll'
    return ('{ uint64_t _v = R64(c->%s); c->cf = c->zf = (_v == 0); '
            'SET64(c->%s, _v ? (uint64_t)%s(_v) : 64u); }' % (s, d, builtin))


PAT_BITS = re.compile(rb'RECOMP_TODO\((0x[0-9A-Fa-f]+), "(t|l)zcnt ([a-z0-9]+), ([a-z0-9]+)"\);')
PAT_PEXTRD = re.compile(rb'RECOMP_TODO\((0x[0-9A-Fa-f]+), "pextrd ([a-z0-9]+), (xmm\d+), (\d+)"\);')


def main():
    gen = sys.argv[1] if len(sys.argv) > 1 else os.path.join(
        os.path.dirname(os.path.abspath(__file__)), 'src', 'gen')
    total = files = 0
    per = {}
    for name in sorted(os.listdir(gen)):
        if not name.endswith('.c'):
            continue
        path = os.path.join(gen, name)
        with open(path, 'rb') as f:
            data = f.read()
        if b'tzcnt' not in data and b'lzcnt' not in data and b'pextrd' not in data:
            continue
        n = [0]

        def sub_bits(m):
            op = m.group(2).decode() + 'zcnt'
            code = bits_code(op, m.group(3).decode(), m.group(4).decode())
            n[0] += 1
            per[op] = per.get(op, 0) + 1
            return code.encode()

        def sub_pex(m):
            dst = m.group(2).decode()
            lane = int(m.group(4))
            xr = int(m.group(3).decode()[3:])
            if dst not in R32:
                return m.group(0)
            code = '{ SET32(c->%s, (uint32_t)c->xmm[%d].u32[%d]); }' % (R32[dst], xr, lane)
            n[0] += 1
            per['pextrd'] = per.get('pextrd', 0) + 1
            return code.encode()

        new = PAT_BITS.sub(sub_bits, data)
        new = PAT_PEXTRD.sub(sub_pex, new)
        if n[0]:
            for _ in range(60):
                try:
                    with open(path, 'r+b') as f:
                        f.write(new)
                        f.truncate()
                    break
                except PermissionError:
                    time.sleep(0.5)
            else:
                raise SystemExit('locked: %s' % path)
            files += 1
            total += n[0]
            print('%-28s %3d' % (name, n[0]), flush=True)
    print('--- patched %d sites / %d files' % (total, files))
    for k, v in sorted(per.items()):
        print('    %-8s %d' % (k, v))
    left = 0
    for name in sorted(os.listdir(gen)):
        if name.endswith('.c'):
            with open(os.path.join(gen, name), 'rb') as f:
                d = f.read()
            left += d.count(b'"tzcnt ') + d.count(b'"lzcnt ') + d.count(b'"pextrd ')
    print('remaining: %d' % left)


if __name__ == '__main__':
    main()
