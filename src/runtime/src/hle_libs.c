/*
 * hle_libs.c - host implementations of hot library code the game links statically.
 *
 * tinfl_decompress (miniz, 0x140BBC240): inflates every zlib-compressed SWF bitmap at start-up
 * (1815 of them); lifted it is the single hottest function. The guest's mz_inflate keeps the
 * tinfl_decompressor inside its own state block and touches only m_state (tinfl_init) and
 * m_check_adler32, which sit at the same offsets in every miniz version, so the host decoder
 * can own the rest of the structure.
 */
#define MINIZ_NO_STDIO
#define MINIZ_NO_ARCHIVE_APIS
#define MINIZ_NO_TIME
#define MINIZ_NO_ZLIB_COMPATIBLE_NAMES
#include "../../third_party/miniz/miniz.c"
#include "w64.h"
#include <pthread.h>
#include <stddef.h>
#define STB_DXT_IMPLEMENTATION
#include "../../third_party/stb/stb_dxt.h"

void w64_add_override(uint64_t va, w64_fn fn, const char *name);

_Static_assert(sizeof(tinfl_decompressor) <= 0x2af8, "host tinfl_decompressor must fit the guest's slot");
_Static_assert(offsetof(tinfl_decompressor, m_check_adler32) == 0x1c, "m_check_adler32 offset");

/* tinfl_status tinfl_decompress(tinfl_decompressor *r, const mz_uint8 *pIn_buf_next, size_t *pIn_buf_size,
 *     mz_uint8 *pOut_buf_start, mz_uint8 *pOut_buf_next, size_t *pOut_buf_size, const mz_uint32 decomp_flags) */
static void hle_tinfl_decompress(CPU *c)
{
    tinfl_status st = tinfl_decompress((tinfl_decompressor *)AP(0), (const mz_uint8 *)AP(1), (size_t *)AP(2),
                                       (mz_uint8 *)AP(3), (mz_uint8 *)AP(4), (size_t *)AP(5), AU(6));
    RET((uint32_t)(int32_t)st);
}

/* 0x140A455E0: DXT5-compress a w x h RGBA image (stb_dxt inlined by the game's atlas code).
 * rcx = dest, rdx = src (w*4 bytes per row), r8d = w, r9d = h; blocks row-major, 16 bytes each,
 * a block row in dest is w*4 bytes. The game calls the colour block with mode left in r8 from the
 * previous call; the normal mode is used here. */
static void hle_dxt5_image(CPU *c)
{
    uint8_t *dst = AP(0);
    const uint8_t *src = AP(1);
    int w = AI(2), h = AI(3);
    if (h > 0) {
        int bh = (h - 1) / 4 + 1, bw = w > 0 ? (w - 1) / 4 + 1 : 0;
        size_t stride = (size_t)w * 4;
        for (int by = 0; by < bh; by++)
            for (int bx = 0; bx < bw; bx++) {
                uint8_t blk[64];
                const uint8_t *s = src + (size_t)by * 4 * stride + (size_t)bx * 16;
                for (int r = 0; r < 4; r++) memcpy(blk + 16 * r, s + (size_t)r * stride, 16);
                stb_compress_dxt_block(dst + (size_t)by * stride + (size_t)bx * 16, blk, 1, STB_DXT_NORMAL);
            }
    }
    RETV();
}

/* ---- 0.4.41 battle roster iteration guards ---------------------------------
 * 0x1409894F0 / 0x140989570 / 0x1409895F0 / 0x14098ACA0 walk a roster object
 * (int32 count at +0x24, Character* array at +0x28) and call virtual methods on
 * every entry.  A callback can grow the roster (a dying boss spawning its next
 * phase), which reallocates the pointer array while these loops still hold the
 * old base/end pointers.  On PC the freed block usually keeps its old contents;
 * under Android's bionic malloc it is reused at once and filled with float pairs
 * (0x3f8000003f800000 = 1.0f, 1.0f), so the next iteration dereferences
 * 0x3f8000003f800000: SIGSEGV inside the loop with guest rip left at the last
 * callback's return site (0x14010c9cd, Character's epilogue), seen on both an
 * Adreno 650 and a Mali-G720 device while fighting a boss.
 *
 * Host versions keep the same observable behaviour but never trust a cached raw
 * array: walk a snapshot of the initial entries, re-read the roster each step,
 * skip entries that were removed meanwhile or no longer carry an in-image
 * vtable, and only set the per-character state byte if the entry is still
 * listed. */
static int hle_img_ptr(uint64_t p)   { return p >= 0x100000000ull && p <= 0x7fffffffff00ull && (p & 7) == 0; }
static int hle_img_vtable(uint64_t v) { return v >= 0x140e00000ull && v <= 0x141700000ull && (v & 7) == 0; }
static int hle_img_code(uint64_t f)  { return f >= 0x140001000ull && f <= 0x140e6f7f4ull; }

static int hle_obj_ok(const void *o)
{
    uint64_t p = (uint64_t)(uintptr_t)o;
    if (!hle_img_ptr(p)) return 0;
    return hle_img_vtable(*(const uint64_t *)o);
}

static int64_t hle_roster_count(const void *C)
{
    int32_t n = *(const int32_t *)((const char *)C + 0x24);
    return (n > 0 && n <= 4096) ? (int64_t)n : 0;
}
static void *const *hle_roster_arr(const void *C)
{
    return *(void *const *const *)((const char *)C + 0x28);
}
static int hle_roster_has(const void *C, const void *ch)
{
    void *const *a = hle_roster_arr(C);
    int64_t n = hle_roster_count(C);
    if (!a) return 0;
    for (int64_t i = 0; i < n; i++)
        if (a[i] == ch) return 1;
    return 0;
}

/* 0x14098ACA0: rcx = tracker A, rdx = roster C.  For each entry, call
 * vtable+0x18, then mark A->table[id*16+8] for every id in the returned list
 * (ids at ret+0.., qword count at ret+0x40). */
static void hle_roster_cbf0(CPU *c, void *A, void *C)
{
    if (!C) return;
    for (int i = 0; i < 100000; i++) {
        int64_t n = hle_roster_count(C);
        if (i >= n) break;
        void *const *a = hle_roster_arr(C);
        if (!a) break;
        void *ch = a[i];
        if (!ch || !hle_obj_ok(ch)) continue;
        uint64_t vt = *(const uint64_t *)ch;
        uint64_t fn = *(const uint64_t *)(uintptr_t)(vt + 0x18);
        if (!hle_img_code(fn)) continue;
        uint64_t ret = w64_call(c, fn, 1, (uint64_t)(uintptr_t)ch);
        if (!ret || !A) continue;
        uint8_t *tab = *(uint8_t **)((char *)A + 0x20);
        if (!tab) continue;
        uint64_t cnt = *(const uint64_t *)(uintptr_t)(ret + 0x40);
        if (cnt > 65536) cnt = 65536;
        for (uint64_t j = 0; j < cnt; j++) {
            int32_t id = *(const int32_t *)(uintptr_t)(ret + 4 * j);
            if (id >= 0 && id < 65536) tab[(size_t)id * 16 + 8] = 1;
        }
    }
}

/* 0x1409895F0: for each entry without state byte +0x11, call vtable+0x30 and
 * set +0x11 = 1. */
static void hle_roster_b540(CPU *c, void *C)
{
    if (!C) return;
    int64_t n = hle_roster_count(C);
    void *const *a = hle_roster_arr(C);
    if (n <= 0 || !a) return;
    void **snap = (void **)malloc((size_t)n * sizeof *snap);
    if (!snap) return;
    for (int64_t i = 0; i < n; i++) snap[i] = a[i];
    for (int64_t i = 0; i < n; i++) {
        void *ch = snap[i];
        if (!ch || !hle_roster_has(C, ch) || !hle_obj_ok(ch)) continue;
        if (*(const uint8_t *)((const char *)ch + 0x11)) continue;
        uint64_t vt = *(const uint64_t *)ch;
        uint64_t fn = *(const uint64_t *)(uintptr_t)(vt + 0x30);
        if (!hle_img_code(fn)) continue;
        w64_call(c, fn, 1, (uint64_t)(uintptr_t)ch);
        if (hle_roster_has(C, ch)) *(uint8_t *)((char *)ch + 0x11) = 1;
    }
    free(snap);
}

/* 0x1409894F0 (start=1) / 0x140989570 (start=0): dirty-flag driven pass over
 * the roster.  start=1 skips when +0x19 != 0; start=0 skips when +0x19 == 0.
 * Then walk: set +0xe = start, and if +0x10 != 0 call vtable+0xc8 (start=1) or
 * vtable+0xd0 (start=0). */
static void hle_roster_b4x0(CPU *c, void *C, int start)
{
    if (!C) return;
    uint8_t *flag = (uint8_t *)C + 0x19;
    if ((*flag != 0) != (start != 0)) return;
    *flag = start ? 1 : 0;
    void *A = *(void **)((char *)C + 8);
    /* nested call goes through dispatch -> our 0x14098ACA0 override */
    w64_call(c, 0x14098ACA0ull, 2, (uint64_t)(uintptr_t)A, (uint64_t)(uintptr_t)C);
    for (int i = 0; i < 100000; i++) {
        int64_t n = hle_roster_count(C);
        if (i >= n) break;
        void *const *a = hle_roster_arr(C);
        if (!a) break;
        void *ch = a[i];
        if (ch && hle_obj_ok(ch)) *(uint8_t *)((char *)ch + 0xe) = start ? 1 : 0;
        n = hle_roster_count(C);
        if (i >= n) break;
        a = hle_roster_arr(C);
        if (!a) break;
        ch = a[i];
        if (ch && hle_obj_ok(ch) && *(const uint8_t *)((const char *)ch + 0x10) != 0) {
            uint64_t vt = *(const uint64_t *)ch;
            uint64_t fn = *(const uint64_t *)(uintptr_t)(vt + (start ? 0xc8 : 0xd0));
            if (hle_img_code(fn)) w64_call(c, fn, 1, (uint64_t)(uintptr_t)ch);
        }
    }
}

int w64_ovr_1409895F0(CPU *c) { hle_roster_b540(c, (void *)(uintptr_t)c->rcx); c->rsp += 8; return 1; }
int w64_ovr_14098ACA0(CPU *c) { hle_roster_cbf0(c, (void *)(uintptr_t)c->rcx, (void *)(uintptr_t)c->rdx); c->rsp += 8; return 1; }
int w64_ovr_1409894F0(CPU *c) { hle_roster_b4x0(c, (void *)(uintptr_t)c->rcx, 1); c->rsp += 8; return 1; }
int w64_ovr_140989570(CPU *c) { hle_roster_b4x0(c, (void *)(uintptr_t)c->rcx, 0); c->rsp += 8; return 1; }

/* ---- 0x140988B80 fixed-block pool allocator: host implementation (0.4.43) ----
 * Mewgenics.exe has ~2250 static "slot pools" (one per class); each pool is a
 * 0x98-byte struct: +0x10 slot size, +0x18 committed cursor, +0x20 committed end,
 * +0x28 next unsplit block, +0x40 free-list head.  On the very first allocation
 * (and whenever a slab fills up) the guest allocator reserves 1 GiB of address
 * space with VirtualAlloc(NULL, [pool], MEM_RESERVE) where [pool] is 0x40000000.
 * That is free on Win64 (128 TB VA).  On Android the user VA is ~512 GiB and the
 * runtime's vmem counter reached 339-375 GB in long sessions (the [watch] lines
 * print it): once mmap can no longer find a 1 GiB hole the reserve returns 0.
 * The allocator never checks it: cur/end/next become 0/size(1 GiB)/0, the
 * commit VirtualAlloc(0, chunk) is ignored, and the block-split loop writes its
 * free-list link through NULL -> SIGSEGV at 0x8, host pc in
 * L_000140988B80+0x434 (= guest 0x140988CC4).  Logs: 0.4.41 on a OnePlus
 * (FurnitureMenuButton pool) and on an HONOR (TransformBasicAttack pool).
 *
 * Host version: the pool's own free list is honoured (head at pool+0x40, next
 * pointer stored at block+8, returned pointer = block+8), a fresh block is a
 * plain malloc(slot).  No VirtualAlloc reservation and no 1 GiB VA waste. */
#define W64_POOL_REG_COUNT 0x141401504ull
#define W64_POOL_REG_ARRAY 0x141401508ull

static pthread_mutex_t g_pool_mu = PTHREAD_MUTEX_INITIALIZER;
static int g_pool_logged;

void w64_console_note_pool_block(unsigned long long slot, unsigned long long user);   /* console_bridge.c */

static int hle_pool_ok(uint64_t p) { return p >= 0x100000000ull && p <= 0x7fffffffff00ull && (p & 7) == 0; }

int w64_ovr_140988B80(CPU *c)
{
    uint64_t pa = c->rcx;
    uint64_t ret = 0;
    if (hle_pool_ok(pa)) {
        uint64_t slot = *(const uint64_t *)(uintptr_t)(pa + 0x10);
        if (slot >= 8 && slot <= (1u << 20)) {
            pthread_mutex_lock(&g_pool_mu);
            if (!g_pool_logged) {
                g_pool_logged = 1;
                w64_log("[pool] host block allocator active (first pool %#llx slot %llu): the guest's 1 GiB VirtualAlloc reservation per class is skipped",
                        (unsigned long long)pa, (unsigned long long)slot);
            }
            uint64_t head = *(uint64_t *)(uintptr_t)(pa + 0x40);
            if (head) {
                uint64_t next = hle_pool_ok(head) ? *(const uint64_t *)(uintptr_t)(head + 8) : 0;
                *(uint64_t *)(uintptr_t)(pa + 0x40) = next;
                pthread_mutex_unlock(&g_pool_mu);
                ret = head + 8;
            } else {
                pthread_mutex_unlock(&g_pool_mu);
                uint8_t *m = (uint8_t *)malloc((size_t)slot);
                if (m) ret = (uint64_t)(uintptr_t)(m + 8);
            }
            /* 0.4.44：DebugConsole 的池槽位是 0x1d8（对象 0x1d0 + 8 字节块头），把这类块登记给
             * console_bridge.c，开控制台时按 vtable 认出实例（别的槽位登记函数直接忽略）。 */
            if (ret) w64_console_note_pool_block(slot, ret);
        }
    }
    c->rax = ret;
    c->rsp += 8;
    return 1;
}

/* 0x1409888C0: trims/coalesces every pool's free list in place (it assumes the
 * blocks sit in contiguous guest slabs and merges neighbours).  Host blocks are
 * separate mallocs, so merging them would alias allocations.  With the host
 * allocator there is nothing to trim: just clear the "dirty free list" byte. */
int w64_ovr_1409888C0(CPU *c)
{
    uint32_t n = *(const uint32_t *)(uintptr_t)W64_POOL_REG_COUNT;
    uint64_t *arr = *(uint64_t *const *)(uintptr_t)W64_POOL_REG_ARRAY;
    if (arr && n > 4096) n = 4096;
    if (arr) for (uint32_t i = 0; i < n; i++) {
        uint64_t p = arr[i];
        if (hle_pool_ok(p)) *(uint8_t *)(uintptr_t)(p + 0x98) = 0;
    }
    (void)c;
    c->rsp += 8;
    return 1;
}

/* dispatch() calls host functions as void(CPU*); the gen-side guard wants the int back. */
static void hle_wrap_1409894F0(CPU *c) { w64_ovr_1409894F0(c); }
static void hle_wrap_140989570(CPU *c) { w64_ovr_140989570(c); }
static void hle_wrap_1409895F0(CPU *c) { w64_ovr_1409895F0(c); }
static void hle_wrap_14098ACA0(CPU *c) { w64_ovr_14098ACA0(c); }
static void hle_wrap_140988B80(CPU *c) { w64_ovr_140988B80(c); }
static void hle_wrap_1409888C0(CPU *c) { w64_ovr_1409888C0(c); }

__attribute__((constructor)) static void hle_libs_init(void)
{
    w64_add_override(0x140A455E0ull, hle_dxt5_image, "DXT5 image compressor (stb_dxt)");
    w64_add_override(0x140BBC240ull, hle_tinfl_decompress, "tinfl_decompress (miniz)");
    w64_add_override(0x1409894F0ull, hle_wrap_1409894F0, "battle roster pass A (realloc-safe)");
    w64_add_override(0x140989570ull, hle_wrap_140989570, "battle roster pass B (realloc-safe)");
    w64_add_override(0x1409895F0ull, hle_wrap_1409895F0, "battle roster spawn-init (realloc-safe)");
    w64_add_override(0x14098ACA0ull, hle_wrap_14098ACA0, "battle roster tracker mark (realloc-safe)");
    w64_add_override(0x140988B80ull, hle_wrap_140988B80, "fixed-block pool allocator (host blocks, no 1 GiB reserves)");
    w64_add_override(0x1409888C0ull, hle_wrap_1409888C0, "pool free-list trim (host)");
}
