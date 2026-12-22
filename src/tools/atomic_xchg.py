#!/usr/bin/env python3
"""Post pass: make every lifted `xchg [mem], reg` atomic again.

On x86-64 `xchg` with a memory operand is *implicitly locked* (Intel SDM: "the
instruction is always executed atomically, and the LOCK prefix is not needed").
The current lifter emits that correctly as a single `__atomic_exchange_n`
(third_party/pcrecomp/tools/lift/lift64_cpu.py, `if m == 'xchg'` -> atomic
branch, added by tools/patches/pcrecomp-mewgenics.patch), but the sources in
`gen/` were lifted *before* that patch and still contain the old sequential
form:

    { uint64_t _t = rd8(ADDR); wr8(ADDR, (uint8_t)(R8L(c->rax))); SET8L(c->rax, _t); }

Read-then-write is not an exchange. In every guest spin lock that means a
thread can read a free flag, another thread can finish and release it, and the
first thread then writes the stale "taken" value back: the flag stays taken
with no owner, and every thread spins forever. Observed on device as a black
screen with the main thread inside the lazy-init spin at 0x140a4a1c5
(`xchg byte [rbx+0x21], al` / `pause` / `jne`), frames frozen, audio still
running, and the job-system workers parked. The same race also lets two
threads "take" the same lock and initialise one resource twice.

Rather than re-lift the whole image (which would rewrite all 19 translation
units and rebase every function), this rewrites only those 101 statements into
the exact form the patched lifter would have produced. Idempotent: after a
real `tools/regen.sh` it matches nothing and does nothing.

Usage: python3 tools/atomic_xchg.py gen
"""
import re
import sys
import glob
import os

# { uint64_t _t = rdW(A); wrW(A, V); SET..(reg, _t); }
STM = re.compile(
    r'\{ uint64_t _t = rd(8|16|32|64)\((.+?)\); wr\1\((.+?), (.*?)\); '
    r'(SET[0-9A-Z]+\([^,]+?, _t\)); \}'
)


def rewrite(text):
    n = 0

    def sub(m):
        nonlocal n
        w, a1, a2, val, store = m.groups()
        if a1 != a2:
            return m.group(0)          # not an exchange (two different slots)
        n += 1
        return ('{ uint%s_t _o = __atomic_exchange_n((uint%s_t *)(uintptr_t)(%s), '
                '(uint%s_t)(%s), __ATOMIC_SEQ_CST); %s; }'
                % (w, w, a1, w, val, store.replace('_t', '_o')))

    out = STM.sub(sub, text)
    return out, n


def main():
    root = sys.argv[1] if len(sys.argv) > 1 else 'gen'
    total = 0
    for path in sorted(glob.glob(os.path.join(root, '*.c'))):
        src = open(path, encoding='utf-8', errors='surrogateescape').read()
        dst, n = rewrite(src)
        if n:
            open(path, 'w', encoding='utf-8', errors='surrogateescape', newline='').write(dst)
            print('%-40s %3d atomic xchg' % (os.path.basename(path), n))
            total += n
    print('total: %d' % total)
    if total == 0:
        print('nothing to do (already lifted with the atomics fix)')


if __name__ == '__main__':
    main()
