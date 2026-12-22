#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把 gen/*.c 里未实现的 SIMD 整数/转换指令换成真实语义（幂等，二进制安全）。

与 fix_bswap.py 同源：仓库自带 gen/ 是旧提升器产物，pmuludq 之类直接
RECOMP_TODO 跳过（寄存器原样）。xxHash 的长输入循环是
pshufd/paddq/pmuludq 拼的，跳过 pmuludq 后哈希全错，查表拿不到条目，
表现为“加载一会儿再 NULL 崩溃”。

只处理寄存器-寄存器形式，且只处理语义能一一对应的几条：
pmuludq / pmulld / cvttpd2dq / cvtpd2dq / (v)cvttpd2dq / (v)cvtpd2dq / sqrtpd

用法: python fix_simd.py [gen 目录]
"""
import os
import re
import sys
import time

HELP = {
    'pmuludq': 'op_pmuludq',
    'pmulld': 'op_pmulld',
    'cvttpd2dq': 'op_cvttpd2dq',
    'vcvttpd2dq': 'op_cvttpd2dq',
    'cvtpd2dq': 'op_cvtpd2dq',
    'vcvtpd2dq': 'op_cvtpd2dq',
    'sqrtpd': 'op_sqrtpd',
}

PAT = re.compile(rb'RECOMP_TODO\((0x[0-9A-Fa-f]+), "(?:sse )?([a-z0-9]+) (xmm\d+), (xmm\d+)"\);')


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
        if b'RECOMP_TODO' not in data:
            continue
        n = [0]

        def sub(m):
            mn = m.group(2).decode()
            if mn not in HELP:
                return m.group(0)
            n[0] += 1
            per[mn] = per.get(mn, 0) + 1
            return ('%s(&c->%s, &c->%s);' % (HELP[mn], m.group(3).decode(), m.group(4).decode())).encode()

        new = PAT.sub(sub, data)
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
            print('%-28s %3d' % (name, n[0]))
    print('--- patched %d sites / %d files' % (total, files))
    for k, v in sorted(per.items()):
        print('    %-12s %d' % (k, v))
    left = 0
    for name in sorted(os.listdir(gen)):
        if name.endswith('.c'):
            with open(os.path.join(gen, name), 'rb') as f:
                d = f.read()
            for mn in HELP:
                left += d.count(b'"%s ' % mn.encode()) + d.count(b'"v%s ' % mn.encode())
                left += d.count(b'"sse %s ' % mn.encode())
    print('remaining: %d' % left)


if __name__ == '__main__':
    main()
