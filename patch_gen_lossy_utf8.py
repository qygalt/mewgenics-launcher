#!/usr/bin/env python3
"""Keep the UTF-8 patches alive across regenerations of gen/*.c.

generate64.py re-emits the lifted code straight from the PE, which would
silently undo the hand patches in recomp_funcs_0024.c.  Run before every build:
idempotent, cheap, prints what it did.

Background - all of this is inside the inlined
std::wstring_convert::from_bytes at 0x1402e5f10 (lifted as L_0001402E5F10; was 0x1402e87f0 in 1.2.21712).
The converter object is the global at 0x1413c5430; MSVC hands back
converted() from [this+0x40].

The game truncates CJK names at a byte count, so a three-byte character can
lose its tail.  Decoding then fails, and there are two throw sites:

  A) 0x1402e62cd   result (old 0x1402e8bad) == codecvt_base::error -> 0x1402e9590 (throw)
  B) 0x1402e6387   the 16-wchar (old 0x1402e8c5f) buffer filled up and a round produced nothing
                   (old 0x1402e8b2b), then [this+0x6a] decides: zero -> throw,
                   non-zero -> hand back converted()

On device [this+0x6a] is always 0 (dumped: this+0x60 = 1, this+0x68 = 0), and
**B is the site that actually fires** - a long truncated name fills the buffer
once, appends, retries, gets nothing, and throws.  Not one frame on the guest
stack owns a try block, so it reaches the runtime as an uncaught C++ exception
and _exit(3): the black screen on entering combat.

v60 routed A into 0x1402e603e (old 0x1402e891e), which is the *noconv* path and assumes an
untouched output buffer - that is what made "start game" go black instantly.
v61 parked A at 0x1402e641a (old 0x1402e8cfa) (the "empty input" exit, returns "").  v62 keeps
that but also opens B, which is the one that matters: falling through runs
0x1402e638d -> `assign(ret, this+0x40)` with an empty error string, then the
ordinary epilogue.  The affected name comes back empty; nothing else changes.
"""
import os
import sys

PATCHES = [
    {
        "mark": "PATCHED (error -> empty)",
        "orig": "    if (!c->zf) goto L_0001402E62CD;",
        "new": """    /* === PATCHED (error -> empty) =======================================
       was: if (!c->zf) goto L_0001402E62CD;   // 0001402E6038: jne 0x1402e62cd
       codecvt_base::error: the tail of a CJK character was cut in half.  That
       branch throws std::range_error and no guest frame has a try block, so the
       throw ends the process.  Never fall through into 0x1402e603e - that is
       the *noconv* path and assumes the output buffer was never touched.
       0x1402e641a is the "input was empty" exit: it copies the still pristine
       result buffer [rbp-0x51] ({ptr 0, size 0, cap 7}) into the caller's slot
       and unwinds normally.  The string comes back empty. */
    if (!c->zf) {
        extern void w64_bad_utf8(uint64_t, uint64_t);
        w64_bad_utf8(rd64(c->rbp + 0x77ull), rd64(c->rbp + 0x7full));
        goto L_0001402E641A;
    }""",
    },
    {
        "mark": "PATCHED (no error-string gate)",
        "orig": "    if (c->zf) goto L_0001402E6475;",
        "new": """    /* === PATCHED (no error-string gate) =================================
       was: if (c->zf) goto L_0001402E6475;   // 0001402E6387: je 0x1402e6475
       [this+0x6a] belongs to the converter at 0x1413c5430 and is 0 for the
       whole run, so MSVC's "hand back converted()" exit was unreachable and
       every failed decode threw instead.  This is the site that actually fires
       when the 16-wchar buffer fills and a round yields nothing.
       Falling through runs 0x1402e638d: assign(ret, this+0x40) with the
       converter's (empty) error string, then the normal epilogue - it releases
       both the temporary result string and the codecvt buffer. */
    if (c->zf) {
        extern void w64_bad_utf8(uint64_t, uint64_t);
        w64_bad_utf8(rd64(c->rbp + 0x77ull), rd64(c->rbp + 0x7full));
    }""",
    },
]


def patch_swf_log(gen):
    """Log the name of the movie/sound being unloaded.

    0x1409bbe40 builds "swfs/<name>.swf", finds it in the registry of loaded
    movies and destroys it; the destructor joins that movie's worker thread.
    When the join hangs (black screen, process alive) the name is the one thing
    that says which scene we are stuck in, so a read-only logging call is
    inserted right before that call site.
    """
    mark = "PATCHED (log swf unload)"
    # 目标函数在新版 exe 里（1.2.21765）是 0x1409DF4E0（旧版 1.2.21712 为 0x1409E1430）；
    # 调用点在新版里无法按字节定位（call rel32 的位移变了），这里改成按「调用目标」
    # 在生成的 C 里找那行注释，下次换版本只需要更新这一个地址。
    target = 0x1409DF4E0
    call = "L_%012X(c_);" % target
    anchor = ": call 0x%x */" % target
    for name in sorted(os.listdir(gen)):
        if not name.endswith(".c"):
            continue
        path = os.path.join(gen, name)
        with open(path, "r", encoding="utf-8", errors="surrogateescape") as fh:
            text = fh.read()
        if anchor not in text:
            continue
        if mark in text:
            return 0
        at = text.find(anchor)
        j = text.rfind(call, 0, at)
        if j < 0:
            print("patch_gen_utf8: %s has the unload call site but no %s" % (name, call))
            return 1
        new = ("{ extern void w64_log_swf(uint64_t); w64_log_swf(c_->rdx); } "
               "/* " + mark + " */ " + call)
        text = text[:j] + new + text[j + len(call):]
        with open(path, "w", encoding="utf-8", errors="surrogateescape", newline="\n") as fh:
            fh.write(text)
        print("patch_gen_utf8: swf-unload log added in %s" % name)
        return 0
    print("patch_gen_utf8: swf unload call site not found (skipped)")
    return 0


def main():
    root = os.path.dirname(os.path.abspath(__file__))
    gen = os.path.join(root, "src", "gen")
    if not os.path.isdir(gen):
        print("patch_gen_utf8: no src/gen at %s" % gen)
        return 0
    if patch_swf_log(gen) != 0:
        return 1
    for name in sorted(os.listdir(gen)):
        if not name.endswith(".c"):
            continue
        path = os.path.join(gen, name)
        with open(path, "r", encoding="utf-8", errors="surrogateescape") as fh:
            text = fh.read()
        if "void L_0001402E5F10(" not in text:   # recomp_dispatch.c only calls it
            continue
        todo = [p for p in PATCHES if p["mark"] not in text]
        if not todo:
            print("patch_gen_utf8: up to date (%s, %d patch(es))" % (name, len(PATCHES)))
            return 0
        for p in todo:
            if p["orig"] not in text:
                print("patch_gen_utf8: %s is missing `%s` - re-derive the patch "
                      "before shipping" % (name, p["orig"].strip()))
                return 1
            text = text.replace(p["orig"], p["new"], 1)
        with open(path, "w", encoding="utf-8", errors="surrogateescape", newline="\n") as fh:
            fh.write(text)
        print("patch_gen_utf8: patched %s (%d new)" % (name, len(todo)))
        return 0
    print("patch_gen_utf8: no file carries L_0001402E5F10")
    return 1


if __name__ == "__main__":
    sys.exit(main())
