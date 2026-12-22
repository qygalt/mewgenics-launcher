/*
 * eh64.c - see eh64.h.
 *
 * Two halves. The first is an ordinary x64 virtual unwind, run over GUEST
 * registers and the GUEST stack using the original image's .pdata/.xdata: the
 * lifter pushes real return addresses and executes the original prologues, so
 * the frames the unwind data describes are the frames that are really there.
 * The second reads the FuncInfo behind __CxxFrameHandler3 to decide which of
 * those frames catches.
 *
 * Everything is read out of the loaded guest image, so no table has to be
 * generated alongside the lifted code and none can go stale against it.
 */

#include "cpu64.h"

#include <stdio.h>
#include <string.h>

uint64_t es3_eh_image_base;     /* set by the loader */
int      g_eh_trace;

extern void dispatch(CPU *c, uint64_t target);
extern void w64_log(const char *fmt, ...);
extern int  es3_cs_depth_get(void);
extern void es3_cs_depth_set(int d);

static __thread es3_ehframe_t *eh_top;

void es3_eh_push(es3_ehframe_t *f, uint64_t func, jmp_buf *jb)
{
    f->prev = eh_top;
    f->jb = jb;
    f->func = func;
    f->resume = 0;
    f->cs_depth = es3_cs_depth_get();
    eh_top = f;
}

void es3_eh_pop(es3_ehframe_t *f) { eh_top = f->prev; }

/* ---- image access ---------------------------------------------------------
 * RVAs, because every pointer in unwind and EH data is one. */
static uint8_t *img(uint32_t rva)
{
    return (uint8_t *)(es3_eh_image_base + rva);
}

static uint32_t ru32(uint32_t rva)
{
    uint32_t v;
    memcpy(&v, img(rva), 4);
    return v;
}

static uint16_t ru16(uint32_t rva)
{
    uint16_t v;
    memcpy(&v, img(rva), 2);
    return v;
}

static int32_t ri32(uint32_t rva)
{
    int32_t v;
    memcpy(&v, img(rva), 4);
    return v;
}

typedef struct { uint32_t begin, end, unwind; } rfunc_t;

static rfunc_t *pdata;
static uint32_t pdata_n;

static void eh_init(void)
{
    uint32_t pe, dd;
    if (pdata || !es3_eh_image_base) return;
    pe = ru32(0x3c);
    /* OptionalHeader at pe+0x18, data directories 0x70 into it, exception is
     * entry 3. */
    dd = pe + 0x18 + 0x70 + 3 * 8;
    pdata = (rfunc_t *)img(ru32(dd));
    pdata_n = ru32(dd + 4) / 12;
}

static rfunc_t *pdata_find(uint32_t rva)
{
    int lo = 0, hi = (int)pdata_n - 1;
    while (lo <= hi) {
        int m = (lo + hi) / 2;
        if (rva < pdata[m].begin) hi = m - 1;
        else if (rva >= pdata[m].end) lo = m + 1;
        else return &pdata[m];
    }
    return 0;
}

/* ---- virtual unwind -------------------------------------------------------
 * Unwinds one guest frame: restores the non-volatile registers it saved, pops
 * the return address, and leaves *pc and c->rsp describing its caller.
 *
 * The non-volatiles matter as much as rsp does. The lifted body executed the
 * `push rbx` and never reached the matching `pop`, so a frame that catches
 * without this resumes with a callee's value in its own register - which does
 * not fault, and is wrong in a way nothing reports.
 */
static uint64_t *gpr(CPU *c, int n) { return &((uint64_t *)c)[n]; }

/* Where this frame's locals are measured from: rsp once the prologue has run,
 * which is what rsp already is at a call site in the body - unless the function
 * keeps a frame register, and then it is that. Every EH offset (the catch
 * object, the unwind help slot) is relative to this. */
static uint64_t frame_establisher(CPU *c, const rfunc_t *rf)
{
    uint32_t u;
    uint8_t fr, freg, foff, ncodes;

    if (!rf) return c->rsp;
    u = rf->unwind;
    for (;;) {
        uint8_t ver_flags = *img(u);
        ncodes = *img(u + 2);
        fr = *img(u + 3);
        freg = fr & 0xf;
        foff = fr >> 4;
        if (freg) return *gpr(c, freg) - (uint64_t)foff * 16;
        if (!(ver_flags & 0x20)) break;                 /* UNW_FLAG_CHAININFO */
        u = ru32(u + 4 + (((uint32_t)ncodes + 1) & ~1u) * 2 + 8);
    }
    return c->rsp;
}

static int unwind_one(CPU *c, uint64_t *pc, uint64_t *establisher)
{
    uint32_t rva = (uint32_t)(*pc - es3_eh_image_base);
    rfunc_t *rf = pdata_find(rva);
    uint32_t u, off;
    uint64_t frame_base;

    if (!rf) {                          /* leaf: only a return address */
        if (establisher) *establisher = c->rsp;
        *pc = rd64(c->rsp);
        c->rsp += 8;
        return *pc != 0;
    }
    u = rf->unwind;
    off = rva - rf->begin;
    frame_base = c->rsp;

    for (;;) {
        uint8_t ver_flags = *img(u);
        uint8_t ncodes = *img(u + 2);
        uint8_t fr = *img(u + 3);
        uint8_t freg = fr & 0xf, foff = fr >> 4;
        uint32_t codes = u + 4;
        int i;

        /* A frame register pins the establisher frame independently of how far
         * into the prologue we are, which is what the EH offsets are relative
         * to. */
        if (freg) frame_base = *gpr(c, freg) - (uint64_t)foff * 16;

        for (i = 0; i < ncodes; ) {
            uint8_t coff = *img(codes + i * 2);
            uint8_t opinfo = *img(codes + i * 2 + 1);
            uint8_t op = opinfo & 0xf, info = opinfo >> 4;
            int slots = 1;
            int apply = coff <= off;

            switch (op) {
            case 0:                                     /* PUSH_NONVOL */
                if (apply) {
                    *gpr(c, info) = rd64(c->rsp);
                    c->rsp += 8;
                }
                break;
            case 1:                                     /* ALLOC_LARGE */
                if (info == 0) {
                    slots = 2;
                    if (apply) c->rsp += (uint64_t)ru16(codes + (i + 1) * 2) * 8;
                } else {
                    slots = 3;
                    if (apply) c->rsp += ru32(codes + (i + 1) * 2);
                }
                break;
            case 2:                                     /* ALLOC_SMALL */
                if (apply) c->rsp += (uint64_t)info * 8 + 8;
                break;
            case 3:                                     /* SET_FPREG */
                if (apply) c->rsp = *gpr(c, freg) - (uint64_t)foff * 16;
                break;
            case 4:                                     /* SAVE_NONVOL */
                slots = 2;
                if (apply)
                    *gpr(c, info) =
                        rd64(frame_base + (uint64_t)ru16(codes + (i + 1) * 2) * 8);
                break;
            case 5:                                     /* SAVE_NONVOL_FAR */
                slots = 3;
                if (apply)
                    *gpr(c, info) = rd64(frame_base + ru32(codes + (i + 1) * 2));
                break;
            case 8: slots = 2; break;                   /* SAVE_XMM128 */
            case 9: slots = 3; break;                   /* SAVE_XMM128_FAR */
            default: break;                             /* PUSH_MACHFRAME */
            }
            i += slots;
        }
        if (ver_flags & 0x20) {                         /* UNW_FLAG_CHAININFO */
            uint32_t chain = u + 4 + (((uint32_t)ncodes + 1) & ~1u) * 2;
            u = ru32(chain + 8);
            off = 0xffffffffu;                          /* parent codes all apply */
            continue;
        }
        break;
    }
    if (establisher) *establisher = c->rsp;
    *pc = rd64(c->rsp);
    c->rsp += 8;
    return *pc != 0;
}

/* ---- __CxxFrameHandler3 data ---------------------------------------------- */
typedef struct {
    uint32_t magic;
    int32_t  max_state;
    int32_t  unwind_map;
    int32_t  n_try;
    int32_t  try_map;
    int32_t  n_ip;
    int32_t  ip_map;
    int32_t  unwind_help;
} funcinfo_t;

static int funcinfo_at(uint32_t unwind, funcinfo_t *fi)
{
    uint8_t ver_flags, ncodes;
    uint32_t hd, rva;

    if (!unwind) return 0;
    ver_flags = *img(unwind);
    if (!(ver_flags & 0x08)) return 0;                  /* no UNW_FLAG_EHANDLER */
    ncodes = *img(unwind + 2);
    hd = unwind + 4 + (((uint32_t)ncodes + 1) & ~1u) * 2;
    rva = ru32(hd + 4);                                 /* language-specific data */
    if (!rva) return 0;
    memcpy(fi, img(rva), sizeof *fi);
    /* 0x1993052x are the MSVC revisions. Anything else is a different
     * personality routine - __C_specific_handler's scope table, say - and is
     * not ours to interpret. */
    if ((fi->magic & 0xfffffff0u) != 0x19930520u) return 0;
    return 1;
}

static int state_at(const funcinfo_t *fi, uint32_t rva)
{
    int i, st = -1;
    for (i = 0; i < fi->n_ip; i++) {
        if ((uint32_t)ri32(fi->ip_map + 8 * i) > rva) break;
        st = ri32(fi->ip_map + 8 * i + 4);
    }
    return st;
}

static const char *td_name(uint32_t td)
{
    return td ? (const char *)img(td + 16) : 0;
}

/* Does this catch accept the thrown type? ti is the ThrowInfo the guest handed
 * to _CxxThrowException. */
static int catch_matches(uint32_t catch_td, uint32_t ti, uint32_t *size)
{
    uint32_t cta, n, i;
    const char *want;

    if (!catch_td) { *size = 8; return 1; }             /* catch(...) */
    want = td_name(catch_td);
    cta = (uint32_t)ri32(ti + 0x0c);
    if (!cta || !want) return 0;
    n = ru32(cta);
    for (i = 0; i < n && i < 64; i++) {
        uint32_t ct = ru32(cta + 4 + 4 * i);
        const char *have = td_name((uint32_t)ri32(ct + 4));
        if (have && !strcmp(have, want)) {
            *size = ru32(ct + 0x14);
            return 1;
        }
    }
    return 0;
}

/* ---- the throw ------------------------------------------------------------ */
/* The exception is decided by data the emulator cannot see from the pc alone:
 * a validity flag inside an object that some earlier call left in the wrong
 * state. So on the way out, write down the scene - the registers, the guest
 * stack around the throw, and the first 0xA0 bytes of every image-global the
 * stack points at. The thrower's own arguments live in the shadow space above
 * its frame, which is inside that window. */
static uint64_t g_data_lo, g_data_hi;   /* non-.text sections, for tidying pointers */

static void scene_init(void)
{
    uint32_t pe, nsec, optsz, st, i;
    uint16_t n;
    if (g_data_hi) return;
    pe = ru32(0x3c);
    n = ru16(pe + 6);
    optsz = ru16(pe + 20);
    st = pe + 24 + optsz;
    for (i = 0; i < n; i++) {
        uint32_t vsz = ru32(st + 40 * i + 8), rva = ru32(st + 40 * i + 12);
        if (rva < 0x2000) continue;                        /* .text sits at 0x1000 */
        if (!g_data_lo || rva < g_data_lo) g_data_lo = rva;
        if (rva + vsz > g_data_hi) g_data_hi = rva + vsz;
    }
    g_data_lo += es3_eh_image_base;
    g_data_hi += es3_eh_image_base;
    if (!g_data_hi) {                       /* header unreadable: keep the dump alive */
        g_data_lo = es3_eh_image_base + 0xE00000;
        g_data_hi = es3_eh_image_base + 0x2000000;
        w64_log("[eh] scene: section table unreadable, using a guessed data range");
    }
}

static void dump_qwords(const char *tag, uint64_t addr, int bytes)
{
    int i;
    for (i = 0; i < bytes; i += 16) {
        uint64_t a = addr + (uint64_t)i;
        w64_log("[eh]   %s %#llx: %016llx %016llx", tag, (unsigned long long)a,
                (unsigned long long)rd64(a), (unsigned long long)rd64(a + 8));
    }
}

/* An MSVC std::wstring whose header sits at wsrc: buffer, length, capacity, and
 * the buffer is inline once the capacity drops below 8 characters. Most of what
 * these objects hold is a name - an asset, a text table, a language - so print
 * it as text; that names the subsystem without any further guessing. */
static void dump_wstring(const char *tag, uint64_t wsrc)
{
    uint64_t buf = rd64(wsrc), len = rd64(wsrc + 8), cap = rd64(wsrc + 0x10);
    uint64_t p = cap < 8 ? wsrc : buf;
    char t[72];
    int i, n;

    if (!p || len > 400) return;
    n = len > 60 ? 60 : (int)len;
    for (i = 0; i < n; i++) {
        uint16_t ch;
        memcpy(&ch, (void *)(uintptr_t)(p + 2 * i), 2);
        t[i] = (ch >= 0x20 && ch < 0x7F) ? (char)ch : '.';
    }
    t[n] = 0;
    w64_log("[eh]   %s wstr cap %llu len %llu ptr %#llx \"%s\"", tag,
            (unsigned long long)cap, (unsigned long long)len,
            (unsigned long long)p, t);
}

static void throw_scene(CPU *c, uint64_t obj)
{
    static int shots;
    uint64_t lo, hi, v, seen[10];
    int i, nseen = 0, k;

    if (shots >= 6) return;
    shots++;
    scene_init();
    w64_log("[eh] scene #%d rip %#llx rsp %#llx rax %#llx rbx %#llx rcx %#llx "
            "rdx %#llx rsi %#llx rdi %#llx rbp %#llx",
            shots, (unsigned long long)c->rip, (unsigned long long)c->rsp,
            (unsigned long long)c->rax, (unsigned long long)c->rbx,
            (unsigned long long)c->rcx, (unsigned long long)c->rdx,
            (unsigned long long)c->rsi, (unsigned long long)c->rdi,
            (unsigned long long)c->rbp);
    w64_log("[eh] scene     r8 %#llx r9 %#llx r10 %#llx r11 %#llx r12 %#llx "
            "r13 %#llx r14 %#llx r15 %#llx",
            (unsigned long long)c->r8, (unsigned long long)c->r9,
            (unsigned long long)c->r10, (unsigned long long)c->r11,
            (unsigned long long)c->r12, (unsigned long long)c->r13,
            (unsigned long long)c->r14, (unsigned long long)c->r15);

    /* Guest stack: the throwing frame's arguments are above rsp, so start a
     * little low and run far enough past the return address to reach them. */
    lo = c->rsp - 0x40;
    hi = c->rsp + 0x3C0;
    dump_qwords("stack", lo, (int)(hi - lo));

    if (obj) dump_qwords("throwobj", obj, 0x60);

    /* Image globals referenced from that window: the object whose flag failed
     * is one of them, and 0xA0 bytes is enough to see +0x40/+0x60/+0x68/+0x6a. */
    for (v = lo; v + 8 <= hi; v += 8) {
        uint64_t p = rd64(v);
        if (p < g_data_lo || p >= g_data_hi) continue;
        for (k = 0; k < nseen; k++) if (seen[k] == p) break;
        if (k < nseen) continue;
        if (nseen < 10) seen[nseen++] = p;
        w64_log("[eh]   global %#llx  (from stack %#llx)", (unsigned long long)p,
                (unsigned long long)v);
        dump_qwords("obj", p, 0xA0);
        dump_wstring("obj+40", p + 0x40);
    }
    w64_log("[eh] scene end (%d distinct image globals on the stack)", nseen);
}

/* Why a throw ends up uncaught is invisible from the outside: the log only used
 * to say "uncaught C++ exception (throw info X)". So the whole walk is written
 * down, always, on the failure path: which frame, which function, which
 * personality routine, and - the decisive bit - whether that routine's tables
 * are MSVC's classic __CxxFrameHandler3 layout (magic 0x1993052x) or something
 * we do not parse. */
static const char *ti_type_name(uint32_t ti)
{
    uint32_t cta = (uint32_t)ri32(ti + 0x0c);
    uint32_t ct, td;
    const char *s;

    if (!cta) return "?";
    if (!ru32(cta)) return "?";
    ct = ru32(cta + 4);
    if (!ct) return "?";
    td = (uint32_t)ri32(ct + 4);
    s = td_name(td);
    return s ? s : "?";
}

/* Which personality routine (if any) .xdata names for this function. */
static uint32_t pers_rva(uint32_t unwind)
{
    uint8_t vf, nc;
    uint32_t hd;

    if (!unwind) return 0;
    vf = *img(unwind);
    if (!(vf & 0x08)) return 0;
    nc = *img(unwind + 2);
    hd = unwind + 4 + (((uint32_t)nc + 1) & ~1u) * 2;
    return ru32(hd);
}

static uint32_t lang_rva(uint32_t unwind)
{
    uint8_t vf, nc;
    uint32_t hd;

    if (!unwind) return 0;
    vf = *img(unwind);
    if (!(vf & 0x08)) return 0;
    nc = *img(unwind + 2);
    hd = unwind + 4 + (((uint32_t)nc + 1) & ~1u) * 2;
    return ru32(hd + 4);
}

int es3_eh_throw(CPU *c, uint64_t ret_pc, uint64_t obj, uint64_t throw_info)
{
    uint64_t pc = ret_pc, establisher = 0;
    uint32_t ti;
    int depth;

    if (!obj || !throw_info || !ret_pc) return 0;
    eh_init();
    if (!pdata) return 0;
    ti = (uint32_t)(throw_info - es3_eh_image_base);
    w64_log("[eh] throw %s (ti rva %#x) from pc %#llx rsp %#llx obj %#llx",
            ti_type_name(ti), ti, (unsigned long long)ret_pc,
            (unsigned long long)c->rsp, (unsigned long long)obj);
    throw_scene(c, obj);

    if (g_eh_trace)
        fprintf(stderr, "[eh] throw obj %#llx ti %#llx from %#llx, rsp %#llx\n",
                (unsigned long long)obj, (unsigned long long)throw_info,
                (unsigned long long)ret_pc, (unsigned long long)c->rsp);

    for (depth = 0; depth < 512 && pc; depth++) {
        uint32_t rva = (uint32_t)(pc - es3_eh_image_base);
        rfunc_t *rf = pdata_find(rva);
        funcinfo_t fi;
        int has3 = rf ? funcinfo_at(rf->unwind, &fi) : 0;
        uint32_t pers = rf ? pers_rva(rf->unwind) : 0;

        if (depth < 24)
            w64_log("[eh]  #%02d pc %#llx fn %#llx pers %#x %s", depth,
                    (unsigned long long)pc,
                    (unsigned long long)(rf ? es3_eh_image_base + rf->begin : 0),
                    pers,
                    !rf ? "no-pdata" : has3 ? "FH3"
                         : pers ? "other-personality" : "no-eh");
        if (pers && depth < 24) {
            uint32_t lr = lang_rva(rf->unwind);
            w64_log("[eh]      lang %#x: %08x %08x %08x %08x %08x %08x",
                    lr, lr ? ru32(lr) : 0, lr ? ru32(lr + 4) : 0,
                    lr ? ru32(lr + 8) : 0, lr ? ru32(lr + 12) : 0,
                    lr ? ru32(lr + 16) : 0, lr ? ru32(lr + 20) : 0);
        }


        if (rf && funcinfo_at(rf->unwind, &fi)) {
            uint64_t fn = es3_eh_image_base + rf->begin;
            establisher = frame_establisher(c, rf);
            /* Every pc here is a RETURN address, and a return address can fall
             * into the next state's range. */
            int st = state_at(&fi, rva - 1);
            int t, best_low = -1, found = 0;
            uint32_t handler = 0, obj_off = 0, obj_size = 8;

            for (t = 0; t < fi.n_try; t++) {
                int32_t lo = ri32(fi.try_map + 20 * t);
                int32_t hi = ri32(fi.try_map + 20 * t + 4);
                int32_t nc = ri32(fi.try_map + 20 * t + 12);
                uint32_t ha = (uint32_t)ri32(fi.try_map + 20 * t + 16);
                int k;
                if (st < lo || st > hi || lo <= best_low) continue;
                for (k = 0; k < nc; k++) {
                    uint32_t td = (uint32_t)ri32(ha + 20 * k + 4);
                    uint32_t sz = 8;
                    if (!catch_matches(td, ti, &sz)) continue;
                    best_low = lo;
                    handler = (uint32_t)ri32(ha + 20 * k + 12);
                    obj_off = (uint32_t)ri32(ha + 20 * k + 8);
                    obj_size = sz;
                    found = 1;
                    break;
                }
            }
            if (found) {
                es3_ehframe_t *f;
                uint64_t cont;

                for (f = eh_top; f; f = f->prev)
                    if (f->func == fn) break;
                if (!f) {
                    w64_log("[eh] fn %#llx catches at state %d but has NO landing "
                            "pad (not lifted with EH) - cannot resume there",
                            (unsigned long long)fn, st);
                    return 0;
                }
                if (g_eh_trace)
                    fprintf(stderr, "[eh] entering funclet %#llx frame %#llx "
                            "catchobj +%#x size %u\n",
                            (unsigned long long)(es3_eh_image_base + handler),
                            (unsigned long long)establisher, obj_off, obj_size);
                /* The catch parameter is a local of the catching frame. */
                if (obj_off)
                    memcpy((void *)(establisher + obj_off), (void *)obj,
                           obj_size < 64 ? obj_size : 64);
                /* The catch funclet is guest code: it reaches the parent's
                 * locals through rdx and returns where to continue in rax. */
                c->rdx = establisher;
                c->rcx = 0;
                c->rsp = (establisher - 0x200) & ~(uint64_t)15;
                push64(c, 0);
                dispatch(c, es3_eh_image_base + handler);
                cont = c->rax;
                c->rsp = establisher;
                if (g_eh_trace)
                    fprintf(stderr, "[eh] caught in %#llx (state %d, funclet "
                            "%#llx, frame %#llx), resuming at %#llx\n",
                            (unsigned long long)fn, st,
                            (unsigned long long)(es3_eh_image_base + handler),
                            (unsigned long long)establisher,
                            (unsigned long long)cont);
                f->resume = cont;
                c->rip = cont;
                es3_cs_depth_set(f->cs_depth);
                eh_top = f;
                longjmp(*f->jb, 1);
            }
        }
        if (!unwind_one(c, &pc, &establisher)) break;
    }
    w64_log("[eh] no guest frame caught the throw after %d frames", depth);
    return 0;
}
