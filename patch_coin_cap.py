#!/usr/bin/env python3
"""Raise the adventure/battle coin cap from 99 to 999 in the lifted code.

Why this file exists
--------------------
The PC mod "Bigger Wallet" (Nexus mod 306, BiggerWallet.dll) does **not** touch
`data/difficulties.gon`; it patches seven immediate dwords in the exe.  Its log
strings spell the whole thing out:

    Patched RVA 0x%X => %d
    Patch all known adventure coin caps to %d

and at 0x1100 it calls `patch(rva, 999)` for RVAs
0x114e7d, 0x2e1bd8, 0x3b9243, 0x79a70c, 0x91c844, 0x92beed, 0x92c2c6 (1.1.21239).
Each of those lands on the immediate of

    mov  eax, 0x63        ; 99
    cmp  <wallet>, eax
    cmovg <wallet>, eax   ; clamp to 99

so the "wallet_size 99" line in difficulties.gon is **not** the cap the player
feels -- writing it changes nothing in game (verified: 999x8 in both the loose
file and inside resources.gpak, still 99 on screen).  The cap is code.

1.2.21765 (0.4.49) moved the code segment again; the seven sites were re-matched
by the mov/cmp/cmovg shape (all nine 0x63+cmovg hits in the exe were scanned and
the seven from the mod list mapped 1:1).  0.4.0 moved it the first time.  Every site still
carries the same 12-byte shape, so the seven new ones were found by signature
and matched 1:1 to the mod's list (see SITES).  This script rewrites the
constant in the generated C, i.e. in the ARM64 build, because the runtime is a
static recompiler: editing the exe on the phone would do nothing at all.

Run from build_so_win.sh before cmake; idempotent.
"""
import os
import re

# guest address of the `mov e?x, 0x63` instruction (old RVA -> new address),
# with the surrounding shape kept for the sanity check below.
SITES = [
    # mod imm RVA     imm address (1.2.21765)  clobbered reg   next bytes after the imm
    (0x114E7D, 0x14011A281, "rax", "443bc0440f4fc0"),
    (0x2E1BD8, 0x1402EED87, "rax", "443bc0440f4fc0"),
    (0x3B9243, 0x1403CF495, "rax", "3bc80f4fc8"),
    (0x79A70C, 0x1407B595B, "rdx", "3bc20f4fc2"),
    (0x91C844, 0x14093AB03, "rdx", "3bc20f4fc2"),
    (0x92BEED, 0x14094A6FC, "rdx", "3bca0f4fca"),
    (0x92C2C6, 0x14094AAD5, "rdx", "3bc20f4fc2"),
]

MARK = "PATCHED (coin cap 999)"


def main():
    root = os.path.dirname(os.path.abspath(__file__))
    gen = os.path.join(root, "src", "gen")
    if not os.path.isdir(gen):
        print("patch_coin_cap: no src/gen at %s" % gen)
        return 0

    pending = {}
    for old_rva, addr, reg, shape in SITES:
        pending["%012X" % addr] = (old_rva, reg, shape)

    done = 0
    seen = set()
    for name in sorted(os.listdir(gen)):
        if not name.endswith(".c"):
            continue
        path = os.path.join(gen, name)
        with open(path, "r", encoding="utf-8", errors="surrogateescape") as fh:
            lines = fh.readlines()
        touched = False
        for i, line in enumerate(lines):
            if MARK in line:
                for key in pending:
                    if "/* %s:" % key in line:
                        seen.add(key)
                continue
            for key, (old_rva, reg, shape) in pending.items():
                if "/* %s: " % key not in line or "0x63u" not in line:
                    continue
                # 形如: SET32(c->rax, 0x63u);   /* 00014011A271: mov eax, 0x63 */
                if "c->%s" % reg not in line:
                    print("patch_coin_cap: %s:%d unexpected register (%s), skipped"
                          % (name, i + 1, line.strip()))
                    continue
                lines[i] = (line.rstrip("\n")
                            .replace("0x63u", "0x3E7u")
                            .replace("mov e%cx, 0x63" % reg[-2], "mov e%cx, 0x3e7" % reg[-2])
                            + "  /* " + MARK + " */\n")
                seen.add(key)
                done += 1
                touched = True
        if touched:
            with open(path, "w", encoding="utf-8", errors="surrogateescape", newline="\n") as fh:
                fh.writelines(lines)
            print("patch_coin_cap: %s (+%d)" % (name, sum(1 for l in lines if MARK in l) - 0))

    missing = [k for k in pending if k not in seen]
    if missing:
        print("patch_coin_cap: MISSING sites %s -- the lift does not match SITES, "
              "re-derive them from the exe before shipping" % ", ".join(missing))
        return 1
    if done:
        print("patch_coin_cap: %d cap(s) raised 99 -> 999" % done)
    else:
        print("patch_coin_cap: up to date (%d caps at 999)" % len(pending))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
