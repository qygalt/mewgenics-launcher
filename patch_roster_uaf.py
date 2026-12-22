#!/usr/bin/env python3
"""Route four lifted roster-walking functions through the host guards in hle_libs.c.

Why
---
0x1409894F0 / 0x140989570 / 0x1409895F0 / 0x14098ACA0 walk a `count (+0x24) /
Character* array (+0x28)` roster and call virtual methods on the entries.  The
callbacks may append characters (a dying boss spawning its next phase), which
reallocates the pointer array while the lifted loop still walks the freed one.
On Android the freed block is reused immediately and filled with float pairs
(0x3f8000003f800000), so the next entry dereferences 0x3f8000003f800000:
SIGSEGV in the loop with guest rip left at 0x14010c9cd (1.2.21712) (Character's epilogue).
Both 0.4.39 and 0.4.40 player logs from a boss fight show exactly this.

hle_libs.c installs host replacements for those four addresses through
w64_add_override(); this script makes the lifted functions take the same path
when they are called directly (the lift turns dispatch() into L_...() calls, so
the override table alone would only catch indirect calls).  Idempotent.
"""
import os

FUNCS = ("1409894F0", "140989570", "1409895F0", "14098ACA0")
MARK = "ROSTER-GUARD"


def main():
    root = os.path.dirname(os.path.abspath(__file__))
    gen = os.path.join(root, "src", "gen")
    if not os.path.isdir(gen):
        print("patch_roster_uaf: no src/gen")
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
        for f in FUNCS:
            head = "void L_000%s(CPU *c_)\n{\n" % f
            at = s.find(head)
            if at < 0:
                continue
            missing.discard(f)
            if MARK in s[at:at + 260]:
                continue
            ins = "    if (w64_ovr_%s(c_)) return;  /* %s */\n" % (f, MARK)
            s = s[:at + len(head)] + ins + s[at + len(head):]
            done += 1
        if s != o:
            with open(p, "w", encoding="utf-8", errors="surrogateescape", newline="\n") as fh:
                fh.write(s)
            print("patch_roster_uaf: %s patched" % name)
    if missing:
        print("patch_roster_uaf: MISSING %s" % ", ".join(sorted(missing)))
        return 1
    print("patch_roster_uaf: %s" % ("patched %d guard(s)" % done if done else "up to date"))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
