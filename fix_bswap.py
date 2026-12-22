#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把 gen/*.c 里被提升器标成 RECOMP_TODO 的 bswap 改成真实语义（幂等，二进制安全）。

仓库自带的 gen/ 是旧版 pcrecomp 生成的，那时 64 位提升器还不支持 bswap，
于是全部退化成 RECOMP_TODO（只打日志、寄存器不变）。游戏的位流解包用
bswap + shr 27 取高 5 位，不改就会算错索引、越界读写，表现为进游戏黑屏后
SIGSEGV。当前 third_party/pcrecomp 已支持 bswap（lift64_cpu.py:1329），
这里按同样的写法回填生成代码。

用法: python fix_bswap.py [gen 目录]
"""
import os
import re
import sys

R32 = {'eax': 'rax', 'ebx': 'rbx', 'ecx': 'rcx', 'edx': 'rdx',
       'esi': 'rsi', 'edi': 'rdi', 'ebp': 'rbp', 'esp': 'rsp'}
for _i in range(8, 16):
    R32['r%dd' % _i] = 'r%d' % _i
REG64 = {'rax', 'rbx', 'rcx', 'rdx', 'rsi', 'rdi', 'rbp', 'rsp'} | {'r%d' % i for i in range(8, 16)}

PAT = re.compile(rb'RECOMP_TODO\((0x[0-9A-Fa-f]+), "bswap ([a-z0-9]+)"\);')


def make_code(reg):
    reg = reg.decode()
    if reg in R32:
        r = R32[reg]
        return ('SET32(c->%s, (uint64_t)__builtin_bswap32((uint32_t)(R32(c->%s))));' % (r, r)).encode()
    if reg in REG64:
        return ('SET64(c->%s, __builtin_bswap64(c->%s));' % (reg, reg)).encode()
    raise ValueError('unknown register: %s' % reg)


def main():
    gen = sys.argv[1] if len(sys.argv) > 1 else os.path.join(
        os.path.dirname(os.path.abspath(__file__)), 'src', 'gen')
    total = files = 0
    for name in sorted(os.listdir(gen)):
        if not name.endswith('.c'):
            continue
        path = os.path.join(gen, name)
        with open(path, 'rb') as f:
            data = f.read()
        if b'bswap' not in data:
            continue
        n = [0]

        def sub(m):
            n[0] += 1
            return make_code(m.group(2))

        new = PAT.sub(sub, data)
        if n[0]:
            for attempt in range(60):
                try:
                    with open(path, 'r+b') as f:
                        f.write(new)
                        f.truncate()
                    break
                except PermissionError:
                    import time
                    time.sleep(0.5)
            else:
                raise SystemExit('locked: %s' % path)
            files += 1
            total += n[0]
            print('%-28s %3d' % (name, n[0]))
    print('--- patched %d sites / %d files' % (total, files))
    left = 0
    for name in sorted(os.listdir(gen)):
        if name.endswith('.c'):
            with open(os.path.join(gen, name), 'rb') as f:
                left += f.read().count(b'"bswap ')
    print('remaining bswap TODO: %d' % left)


if __name__ == '__main__':
    main()
