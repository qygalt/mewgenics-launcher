#!/usr/bin/env python3
"""Route the slot-pool allocator 0x140988B80 and the free-list trim 0x1409888C0
through host implementations in hle_libs.c (POOL-HOST).

Why
---
Mewgenics.exe has ~2250 static slot pools (one per class).  On the first
allocation of each, the guest allocator reserves 1 GiB of address space with
VirtualAlloc(NULL, 0x40000000, MEM_RESERVE).  Free on Win64, not on Android:
the user VA is ~512 GiB and the runtime's vmem counter reached 339-375 GB in
long sessions.  When mmap can no longer place a 1 GiB hole, the reserve fails
(VirtualAlloc returns 0), the allocator does not check it, cur/end/next become
0/size/0 and the block-split loop writes its free-list link through NULL ->
SIGSEGV at 0x8, host pc L_000140988B80+0x434 (= guest 0x140988CC4).
0.4.41 logs: OnePlus PLR110 (FurnitureMenuButton pool) and HONOR LOG-AN00
(TransformBasicAttack pool, vmem 375780 MB right before the crash).

hle_libs.c replaces the allocator with host blocks (guest free list at pool+0x40
is still used, new blocks are malloc(slot)) and turns the trim into a flag
clear.  Direct calls in the lifted code go to L_000136... so the override table
alone is not enough: this script adds the entry guard.  Idempotent; the guard
declaration is local to the function, so no header change / full re-lift.
"""
import os

FUNCS = {
    "140988B80": "w64_ovr_140988B80",
    "1409888C0": "w64_ovr_1409888C0",
}
MARK = "POOL-HOST"
OLD = "/* POOL-GUARD */"


def main():
    root = os.path.dirname(os.path.abspath(__file__))
    gen = os.path.join(root, "src", "gen")
    if not os.path.isdir(gen):
        print("patch_pool_host: no src/gen")
        return 0
    missing = set(FUNCS)
    done = 0
    for name in sorted(os.listdir(gen)):
        if not (name.startswith("recomp_funcs_") and name.endswith(".c")):
            continue
        p = os.path.join(gen, name)
        with open(p, "r", encoding="utf-8", errors="surrogateescape") as fh:
            s = fh.read()
        o = s
        for f, fn in FUNCS.items():
            head = "void L_000%s(CPU *c_)\n{\n" % f
            at = s.find(head)
            if at < 0:
                continue
            missing.discard(f)
            body = at + len(head)
            nl = s.find("\n", body)
            first = s[body:nl + 1]
            if MARK in first:
                continue
            ins = "    { extern int %s(CPU *c); if (%s(c_)) return; }  /* %s */\n" % (fn, fn, MARK)
            if OLD in first:
                s = s[:body] + ins + s[nl + 1:]
            else:
                s = s[:body] + ins + s[body:]
            done += 1
        if s != o:
            with open(p, "w", encoding="utf-8", errors="surrogateescape", newline="\n") as fh:
                fh.write(s)
            print("patch_pool_host: %s patched" % name)
    if missing:
        print("patch_pool_host: MISSING %s" % ", ".join(sorted(missing)))
        return 1
    print("patch_pool_host: %s" % ("patched %d guard(s)" % done if done else "up to date"))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
