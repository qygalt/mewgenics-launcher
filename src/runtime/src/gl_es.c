/*
 * gl_es.c - desktop GL 3.2 core on an OpenGL ES 3.1+ context.
 *
 * Every function here is registered for both modes and falls through to the
 * plain thunk on a desktop context. On ES:
 *  - shaders: GLSL 150 -> ESSL 3.10 (glsl_xlate.cpp), type from glCreateShader
 *  - calls ES lacks: glPolygonMode/glPointSize/glBindFragDataLocation (no-op),
 *    glClearDepth/glDepthRange (float variants), glDrawBuffer -> glDrawBuffers,
 *    glMapBuffer -> glMapBufferRange, caps ES rejects in glEnable/glDisable
 *  - texture formats: unsized/BGRA/desktop-only combinations -> ES ones
 */
#include "sdl_bridge.h"
#include <pthread.h>
#define BCDEC_IMPLEMENTATION
#include "../../third_party/stb/bcdec.h"

void *gl_host_proc(const char *name);
char *w64_glsl_to_essl(const char *src, int gl_type, int es_version);
typedef struct { const char *name; w64_fn fn; } gl_thunk_t;
extern const gl_thunk_t gl_thunks[];
extern const unsigned gl_thunk_count;
extern int w64_glcheck;

static w64_fn thunk(const char *name)
{
    int lo = 0, hi = (int)gl_thunk_count - 1;
    while (lo <= hi) {
        int m = (lo + hi) / 2, r = strcmp(name, gl_thunks[m].name);
        if (!r) return gl_thunks[m].fn;
        if (r < 0) hi = m - 1; else lo = m + 1;
    }
    return NULL;
}
#define DESKTOP(name) do { static w64_fn f_; if (!f_) f_ = thunk(name); f_(c); return; } while (0)
#define HOST(var, name, type) static __typeof__(type) var; if (!var) var = (__typeof__(type))gl_host_proc(name)

static void check_gl_err(const char *what, int w, int h, int d);
static void err_drain_pre(const char *what);
static int is_mali(void);
static void complete_mips(uint32_t tgt, int32_t lvl);
static void probe_tex_content(const char *what, uint32_t tex, int w, int h);
static uint32_t pbo_bound(void);

/* ---------------------------------------------------------------- shaders */
#define MAX_SH 65536
static uint16_t g_sh_type[MAX_SH];
static void es_glCreateShader(CPU *c)
{
    HOST(p, "glCreateShader", uint32_t (*)(uint32_t));
    uint32_t t = AU(0), id = p(t);
    if (id < MAX_SH) g_sh_type[id] = (uint16_t)t;
    RET(id);
}
char *w64_gl_translate_shader(const char *src, uint32_t shader)
{
    int type = shader < MAX_SH ? g_sh_type[shader] : 0;
    char *r = w64_glsl_to_essl(src, type ? type : 0x8B31, 310);
    if (!r) {
        w64_log("[gl-es] shader %u (type %#x) not translated; source follows\n%s", shader, type, src);
        return NULL;
    }
    if (getenv("W64_SHADER_DUMP")) {
        static int n;
        char fn[1024];
        snprintf(fn, sizeof fn, "%s/es_%03d_%u.glsl", getenv("W64_SHADER_DUMP"), n++, shader);
        FILE *f = fopen(fn, "w"); if (f) { fputs(r, f); fclose(f); }
    }
    return r;
}

/* ---------------------------------------------------------------- no-ops and float variants */
static void es_glPolygonMode(CPU *c) { if (!w64_gles) DESKTOP("glPolygonMode"); RETV(); }
static void es_glPointSize(CPU *c) { if (!w64_gles) DESKTOP("glPointSize"); RETV(); }
static void es_glBindFragDataLocation(CPU *c) { if (!w64_gles) DESKTOP("glBindFragDataLocation"); RETV(); }
static void es_glClearDepth(CPU *c)
{
    if (!w64_gles) DESKTOP("glClearDepth");
    HOST(p, "glClearDepthf", void (*)(float));
    p((float)AD(0));
    RETV();
}
static void es_glDepthRange(CPU *c)
{
    if (!w64_gles) DESKTOP("glDepthRange");
    HOST(p, "glDepthRangef", void (*)(float, float));
    p((float)AD(0), (float)AD(1));
    RETV();
}
static void es_glDrawBuffer(CPU *c)
{
    if (!w64_gles) DESKTOP("glDrawBuffer");
    HOST(p, "glDrawBuffers", void (*)(int32_t, const uint32_t *));
    uint32_t m = AU(0);
    if (m == 0x0404 /* GL_FRONT */ || m == 0x0408 /* FRONT_AND_BACK */) m = 0x0405;   /* GL_BACK */
    p(1, &m);
    RETV();
}
static void es_glMapBuffer(CPU *c)
{
    if (!w64_gles) DESKTOP("glMapBuffer");
    HOST(sz, "glGetBufferParameteri64v", void (*)(uint32_t, uint32_t, int64_t *));
    HOST(mr, "glMapBufferRange", void *(*)(uint32_t, intptr_t, intptr_t, uint32_t));
    uint32_t t = AU(0), acc = AU(1);
    int64_t n = 0;
    sz(t, 0x8764 /* GL_BUFFER_SIZE */, &n);
    uint32_t bits = acc == 0x88B8 ? 0x1 : acc == 0x88B9 ? 0x2 : 0x3;   /* READ_ONLY / WRITE_ONLY / READ_WRITE */
    RET((uintptr_t)mr(t, 0, (intptr_t)n, bits));
}
static int es_cap_ok(uint32_t cap)
{
    switch (cap) {
    case 0x8642: /* PROGRAM_POINT_SIZE */ case 0x8DB9: /* FRAMEBUFFER_SRGB */ case 0x0B20: /* LINE_SMOOTH */
    case 0x0B41: /* POLYGON_SMOOTH */ case 0x809D: /* MULTISAMPLE */ case 0x884F: /* TEXTURE_CUBE_MAP_SEAMLESS */
    case 0x864F: /* DEPTH_CLAMP */ case 0x8861: /* POINT_SPRITE */ case 0x0B10: /* POINT_SMOOTH */
    case 0x2A02: /* POLYGON_OFFSET_LINE */ case 0x2A01: /* POLYGON_OFFSET_POINT */ case 0x0BF2: /* COLOR_LOGIC_OP */
        return 0;
    }
    return 1;
}
static uint32_t es_cap(uint32_t cap) { return cap == 0x8F9D /* PRIMITIVE_RESTART */ ? 0x8D69 : cap; }
static void es_glEnable(CPU *c)
{
    if (!w64_gles) DESKTOP("glEnable");
    HOST(p, "glEnable", void (*)(uint32_t));
    if (es_cap_ok(AU(0))) p(es_cap(AU(0)));
    RETV();
}
static void es_glDisable(CPU *c)
{
    if (!w64_gles) DESKTOP("glDisable");
    HOST(p, "glDisable", void (*)(uint32_t));
    if (es_cap_ok(AU(0))) p(es_cap(AU(0)));
    RETV();
}

/* ---------------------------------------------------------------- layered textures */
/* The engine builds its sprite atlas with glTexImage3D and samples it through
 * `uniform sampler2DArray bitmap_atlas` (shaders/swf_lib.shader). A texture object left on
 * GL_TEXTURE_3D is bound to a sampler of a different type, which the spec calls an error at
 * draw time: desktop drivers and Adreno let it through (layered textures are the same silicon),
 * strict drivers sample junk. GL_TEXTURE_2D_ARRAY holds exactly the same data and is fetched
 * with the same vec3 (u, v, layer), and no shader in the data set declares sampler3D, so every
 * layered texture is served as a 2D array. */
static uint32_t T3(uint32_t t)
{
    if (t != 0x806F /* GL_TEXTURE_3D */) return t;
    static int once;
    if (!once++) w64_log("[gl-es] layered textures served as TEXTURE_2D_ARRAY (the shaders use sampler2DArray)");
    return 0x8C1A /* GL_TEXTURE_2D_ARRAY */;
}
/* ---------------------------------------------------------------- 低配纹理 */
/* 启动器的「低配兼容模式」按档位打开这两项（见 MewActivity.applyLowMem）：
 *   W64_TEXHALF=1  大纹理按 1/2 边长建存储，显存降到 1/4
 *   W64_TEXLOW=1   大纹理再存成 16 位色（RGBA8 -> RGBA4），在上一条基础上再减半
 *
 * 只碰大纹理（图集、超大 2D 贴图），UI 与后期缓冲不受影响 —— 判据见 tex_shrinkable。
 *
 * 为什么敢改尺寸：引擎的 shader 全程用归一化 UV + textureSize() 取图集
 * （shaders/swf_lib.shader 的 compute_color_full），sprite 矩形存在 bitmap_atlas_info
 * 里也是归一化的，所以存储尺寸变了采样照样对；唯一要跟着变的是子图上传的像素矩形。
 * 顺带的好处：压缩上传改成「按 4x4 块解完立刻缩」，不再需要 w*h*d*4 的整块临时缓冲
 * （4096x4096x3 = 192 MB，低端机就是死在这一步）。 */
static int g_texhalf = -1, g_texlow = 0;
static int tex_half_on(void)
{
    if (g_texhalf < 0) {
        g_texhalf = getenv("W64_TEXHALF") ? 1 : 0;
        g_texlow  = getenv("W64_TEXLOW") ? 1 : 0;
        w64_log("[gl-es] low-texture: half-size %s, 16-bit colour %s",
                g_texhalf ? "on" : "off", g_texlow ? "on" : "off");
    }
    return g_texhalf;
}
static int tex_low_on(void);
/* 值得缩的纹理：3D/数组按总 texel 算（图集），2D 只动 >= 2048² 的巨图，避免 UI 变糊。 */
static int tex_shrinkable(int w, int h, int d)
{
    if (w < 2 || h < 2) return 0;
    /* 只动「数组/三维图集」。二维大贴图里有一部分是游戏**渲染进去**的目标
     * （光照遮罩、地面光照这类），把它缩一半以后游戏仍按原尺寸设置视口，
     * 结果是整块渲染只落在左下角 —— 画面会黑得看不出原因。
     * 二维贴图省下来的只有十几 MB，不值得冒这个险；图集的 192 MB 才是大头。 */
    if (d > 1) return (double)w * h * d >= 1048576.0;
    return 0;
}
/* 每张贴图的缩放标记：1 = 存储被缩成一半，后续子图上传要跟着缩。
 * v0.3.66 起换成 4096 格开放寻址表：原来是 `id & 255` 分桶，纹理超过 256 张
 * 就会互相覆盖，被覆盖的那张会「忘记自己被缩过」，之后的子图上传按原尺寸
 * 写进一张半尺寸的贴图 —— 越界被驱动丢掉，那块图集就一直是黑的。 */
typedef struct { uint32_t id; uint8_t half; } tinfo_t;
#define TI_N 4096
static tinfo_t g_ti[TI_N];
static uint32_t ti_hash(uint32_t id) { return (id * 2654435761u) >> 8; }
static void ti_set(uint32_t id, int half)
{
    if (!id) return;
    uint32_t h = ti_hash(id);
    for (int i = 0; i < 8; i++) {
        uint32_t s = (h + (uint32_t)i) & (TI_N - 1);
        if (g_ti[s].id == id || g_ti[s].id == 0) {
            g_ti[s].id = id;
            g_ti[s].half = (uint8_t)(half ? 1 : 0);
            return;
        }
    }
    g_ti[h & (TI_N - 1)].id = id;                    /* 表满：覆盖最坏也只是丢一条旧记录 */
    g_ti[h & (TI_N - 1)].half = (uint8_t)(half ? 1 : 0);
}
static int ti_half(uint32_t id)
{
    if (!id) return 0;
    uint32_t h = ti_hash(id);
    for (int i = 0; i < 8; i++) {
        uint32_t s = (h + (uint32_t)i) & (TI_N - 1);
        if (g_ti[s].id == id) return g_ti[s].half;
        if (g_ti[s].id == 0) return 0;
    }
    return 0;
}
static uint32_t g_bnd[3];               /* 0 = 2D, 1 = 3D, 2 = 2D_ARRAY */
static int bnd_slot(uint32_t tgt)
{
    return tgt == 0x0DE1 ? 0 : tgt == 0x806F ? 1 : tgt == 0x8C1A ? 2 : -1;
}
static uint32_t bound_id(uint32_t tgt)
{
    int s = bnd_slot(tgt);
    return s < 0 ? 0 : g_bnd[s];
}
static int bound_half(uint32_t tgt) { return ti_half(bound_id(tgt)); }
/* 16 位色这一档先拿一张 4x4 探针验一下 RGBA4 + RGBA/UNSIGNED_BYTE：ES 3.0 里这个组合合法，
 * 但严格驱动偶尔挑食；真被拒的话图集就完全没有存储，表现是「画面全空但程序还在跑」。
 * 驱动不收就退回 RGBA8 —— 少省一半，总比全空好。 */
static int probe_rgba4(void)
{
    HOST(gt, "glGenTextures", void (*)(int32_t, uint32_t *));
    HOST(bt, "glBindTexture", void (*)(uint32_t, uint32_t));
    HOST(ti, "glTexImage2D", void (*)(uint32_t, int32_t, int32_t, int32_t, int32_t, int32_t, uint32_t, uint32_t, const void *));
    HOST(dt, "glDeleteTextures", void (*)(int32_t, const uint32_t *));
    HOST(ge, "glGetError", uint32_t (*)(void));
    if (!gt || !bt || !ti) return 0;
    /* 有 PBO 绑在 UNPACK 上时，客户端指针的 glTexImage2D 本身就是非法操作，探不出真结果 */
    if (pbo_bound()) return 1;
    uint8_t px[4 * 4 * 4] = { 0 };
    uint32_t t = 0, prev = g_bnd[0];
    err_drain_pre("probe RGBA4");
    gt(1, &t);
    if (!t) return 0;
    bt(0x0DE1, t);
    ti(0x0DE1, 0, 0x8056, 4, 4, 0, 0x1908, 0x1401, px);
    uint32_t e = ge ? ge() : 0;
    bt(0x0DE1, prev);
    g_bnd[0] = prev;
    if (dt) dt(1, &t);
    return e == 0;
}
static int tex_low_on(void)
{
    tex_half_on();
    if (!g_texlow) return 0;
    static int ok = -1;
    if (ok < 0) {
        ok = probe_rgba4();
        w64_log("[gl-es] 16-bit textures: RGBA4 %s",
                ok ? "accepted by the driver" : "REFUSED by the driver -> staying on RGBA8");
    }
    return ok;
}
/* 一次性日志：让「低配纹理到底生效没有」在日志里看得见，不用猜。 */
static void log_shrink(const char *what, int w, int h, int d, int hw, int hh, int low)
{
    typedef struct { const char *what; int w, h, d, hw, hh, low; } sig_t;
    static sig_t sigs[32];
    static int n;
    for (int i = 0; i < n; i++) {
        const sig_t *s = &sigs[i];
        if (s->what == what && s->w == w && s->h == h && s->d == d && s->hw == hw && s->hh == hh && s->low == low) return;
    }
    if (n >= 32) return;
    sigs[n].what = what; sigs[n].w = w; sigs[n].h = h; sigs[n].d = d;
    sigs[n].hw = hw; sigs[n].hh = hh; sigs[n].low = low; n++;
    double nz = (double)(d > 0 ? d : 1);
    double before = (double)w * h * nz * 4.0 / 1048576.0;
    double after = (double)hw * hh * nz * (low ? 2.0 : 4.0) / 1048576.0;
    w64_log("[gl-es] %s %dx%dx%d -> %dx%dx%d %s: %.1f MB -> %.1f MB (-%.0f%%)",
            what, w, h, d, hw, hh, d, low ? "RGBA4" : "RGBA8", before, after,
            before > 0 ? 100.0 - after / before * 100.0 : 0.0);
}
static void es_glBindTexture(CPU *c)
{
    if (!w64_gles) DESKTOP("glBindTexture");
    HOST(p, "glBindTexture", void (*)(uint32_t, uint32_t));
    uint32_t tgt = T3(AU(0)), id = AU(1);
    int s = bnd_slot(tgt);
    if (s >= 0) g_bnd[s] = id;
    p(tgt, id);
    RETV();
}

/* ---------------------------------------------------------------- S3TC fallback */
/* The game compresses its texture atlases to DXT5 itself and creates them the desktop way:
 * glTexImage3D with a compressed internal format and no data, then glCompressedTexSubImage3D.
 * OpenGL ES does not allow compressed formats in glTexImage*, so even on drivers that expose
 * S3TC (Adreno 840 in the Galaxy Z Fold8) the atlas gets no storage and the battle floor and
 * scenery are missing. On ES the textures are therefore always stored as RGBA8 and the blocks
 * decoded on upload (verified on Adreno 730 and 840). W64_S3TC=1 tries the driver's S3TC. */
static int g_s3tc = -1;
static int has_s3tc(void)
{
    if (g_s3tc >= 0) return g_s3tc;
    HOST(gi, "glGetIntegerv", void (*)(uint32_t, int32_t *));
    HOST(gs, "glGetStringi", const char *(*)(uint32_t, uint32_t));
    int32_t n = 0;
    gi(0x821D /* GL_NUM_EXTENSIONS */, &n);
    g_s3tc = 0;
    for (int32_t i = 0; i < n; i++) {
        const char *e = gs(0x1F03, (uint32_t)i);
        if (e && (!strcmp(e, "GL_EXT_texture_compression_s3tc") || !strcmp(e, "GL_NV_texture_compression_s3tc"))) g_s3tc = 1;
    }
    int drv = g_s3tc;
    if (!getenv("W64_S3TC") || getenv("W64_NO_S3TC")) g_s3tc = 0;
    w64_log("[gl-es] S3TC %s by the driver; DXT textures %s", drv ? "supported" : "not supported",
            g_s3tc ? "passed through (W64_S3TC)" : "decoded to RGBA8");
    return g_s3tc;
}
static int is_dxt(uint32_t f) { return (f >= 0x83F0 && f <= 0x83F3) || (f >= 0x8C4C && f <= 0x8C4F); }
static int dxt_bytes(uint32_t f) { return (f == 0x83F0 || f == 0x83F1 || f == 0x8C4C || f == 0x8C4D) ? 8 : 16; }
static uint32_t pbo_bound(void)
{
    HOST(gi, "glGetIntegerv", void (*)(uint32_t, int32_t *));
    int32_t b = 0;
    gi(0x88EF /* GL_PIXEL_UNPACK_BUFFER_BINDING */, &b);
    return (uint32_t)b;
}
/* Source bytes of an upload: client memory, or mapped from the bound unpack buffer. Returns a
 * pointer valid until unmap_src(). */
static const uint8_t *map_src(const void *data, size_t n, uint32_t *pbo)
{
    *pbo = pbo_bound();
    if (!*pbo) return data;
    HOST(mr, "glMapBufferRange", void *(*)(uint32_t, intptr_t, intptr_t, uint32_t));
    return mr(0x88EC /* GL_PIXEL_UNPACK_BUFFER */, (intptr_t)(uintptr_t)data, (intptr_t)n, 0x1 /* MAP_READ */);
}
static void unmap_src(uint32_t pbo)
{
    if (!pbo) return;
    HOST(um, "glUnmapBuffer", uint8_t (*)(uint32_t));
    HOST(bb, "glBindBuffer", void (*)(uint32_t, uint32_t));
    um(0x88EC);
    bb(0x88EC, 0);
}
static void rebind_pbo(uint32_t pbo)
{
    if (!pbo) return;
    HOST(bb, "glBindBuffer", void (*)(uint32_t, uint32_t));
    bb(0x88EC, pbo);
}
/* 解一片 DXT（一个 z 层）到紧凑的 RGBA8 缓冲 out（w*h*4）。逐块解到 64 B 栈缓冲再拷进 out：
 * 不再要 pw*ph*4 的整块临时缓冲（4096² 就是 64 MB）。低端机上「加载时被系统杀掉」的
 * 峰值里，这一块是纯浪费 —— 图集本身已经 192 MB，再加 64 MB 临时缓冲就翻过去了。 */
static void dxt_decode_slice(uint32_t fmt, const uint8_t *src, int w, int h, uint8_t *out)
{
    const int bw = (w + 3) / 4, bh = (h + 3) / 4, bs = dxt_bytes(fmt);
    uint8_t blk[64];
    for (int by = 0; by < bh; by++)
        for (int bx = 0; bx < bw; bx++) {
            const uint8_t *b = src + ((size_t)by * bw + bx) * bs;
            if (bs == 8) bcdec_bc1(b, blk, 16);
            else if (fmt == 0x83F2 || fmt == 0x8C4E) bcdec_bc2(b, blk, 16);
            else bcdec_bc3(b, blk, 16);
            for (int j = 0; j < 4; j++) {
                const int y = by * 4 + j;
                if (y >= h) break;
                uint8_t *o = out + ((size_t)y * w + (size_t)bx * 4) * 4;
                for (int i = 0; i < 4; i++) {
                    if (bx * 4 + i >= w) break;
                    memcpy(o + (size_t)i * 4, blk + ((size_t)j * 4 + i) * 4, 4);
                }
            }
        }
}
/* decode w x h (x d) of DXT blocks into a tightly packed RGBA8 buffer */
static uint8_t *dxt_decode(uint32_t fmt, const uint8_t *src, int w, int h, int d)
{
    const int nz = d > 0 ? d : 1;
    const size_t sb = (size_t)((w + 3) / 4) * ((h + 3) / 4) * (size_t)dxt_bytes(fmt);
    uint8_t *out = malloc((size_t)w * h * 4 * (size_t)nz);
    if (!out) {
        w64_log("[gl-es] dxt_decode %dx%dx%d: out of memory (%.1f MB needed)",
                w, h, d, (double)w * (double)h * (double)nz * 4.0 / 1048576.0);
        return NULL;
    }
    for (int z = 0; z < nz; z++)
        dxt_decode_slice(fmt, src + (size_t)z * sb, w, h, out + (size_t)z * w * h * 4);
    return out;
}
/* 解一片 DXT 并就地缩成 1/2：每 4x4 块解到栈上，立刻 2x2 平均成 2x2 写进 out。
 * 峰值只有 out 本身（4096² 是 16 MB），不像 dxt_decode 那样要整块 w*h*4。 */
static void dxt_halve(uint32_t fmt, const uint8_t *src, int w, int h, uint8_t *out)
{
    int bw = (w + 3) / 4, bh = (h + 3) / 4, bs = dxt_bytes(fmt);
    int ow = w / 2, oh = h / 2;
    uint8_t blk[64];
    for (int by = 0; by < bh; by++)
        for (int bx = 0; bx < bw; bx++) {
            const uint8_t *b = src + ((size_t)by * bw + bx) * bs;
            if (bs == 8) bcdec_bc1(b, blk, 16);
            else if (fmt == 0x83F2 || fmt == 0x8C4E) bcdec_bc2(b, blk, 16);
            else bcdec_bc3(b, blk, 16);
            for (int j = 0; j < 2; j++)
                for (int i = 0; i < 2; i++) {
                    int ox = bx * 2 + i, oy = by * 2 + j;
                    if (ox >= ow || oy >= oh) continue;
                    const uint8_t *p00 = blk + ((size_t)(j * 2) * 4 + i * 2) * 4;
                    const uint8_t *p01 = p00 + 4, *p10 = p00 + 16, *p11 = p10 + 4;
                    uint8_t *o = out + ((size_t)oy * ow + ox) * 4;
                    for (int ch = 0; ch < 4; ch++)
                        o[ch] = (uint8_t)((p00[ch] + p01[ch] + p10[ch] + p11[ch] + 2) >> 2);
                }
        }
}
/* 2x2 平均缩小一张 RGBA8 图（逐 slice）。返回 malloc 的缓冲区。 */
static uint8_t *rgba_halve(const uint8_t *src, int w, int h, int d)
{
    int ow = w / 2, oh = h / 2, nz = d > 0 ? d : 1;
    if (ow < 1 || oh < 1) return NULL;
    uint8_t *out = malloc((size_t)ow * oh * 4 * (size_t)nz);
    if (!out) return NULL;
    for (int z = 0; z < nz; z++) {
        const uint8_t *s = src + (size_t)z * w * h * 4;
        uint8_t *o = out + (size_t)z * ow * oh * 4;
        for (int y = 0; y < oh; y++)
            for (int x = 0; x < ow; x++) {
                const uint8_t *p00 = s + ((size_t)(y * 2) * w + x * 2) * 4;
                const uint8_t *p01 = p00 + 4, *p10 = p00 + (size_t)w * 4, *p11 = p10 + 4;
                uint8_t *q = o + ((size_t)y * ow + x) * 4;
                for (int ch = 0; ch < 4; ch++)
                    q[ch] = (uint8_t)((p00[ch] + p01[ch] + p10[ch] + p11[ch] + 2) >> 2);
            }
    }
    return out;
}
/* 反复要用的临时缓冲（16 MB 级）复用，别每次 malloc/free：加载期的堆碎片就是这么来的。 */
static uint8_t *g_sc;
static size_t g_sc_cap;
static uint8_t *scratch(size_t need)
{
    if (g_sc_cap >= need) return g_sc;
    uint8_t *n = realloc(g_sc, need);
    if (!n) { w64_log("[gl-es] scratch %lu B: out of memory", (unsigned long)need); return NULL; }
    g_sc = n; g_sc_cap = need;
    return g_sc;
}
static void es_glCompressedTexSubImage3D(CPU *c)
{
    if (!w64_gles || has_s3tc() || !is_dxt(AU(8))) DESKTOP("glCompressedTexSubImage3D");
    HOST(p, "glTexSubImage3D", void (*)(uint32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, uint32_t, uint32_t, const void *));
    uint32_t tgt = T3(AU(0)), fmt = AU(8);
    int32_t lvl = AI(1), x = AI(2), y = AI(3), z = AI(4), w = AI(5), h = AI(6), d = AI(7), size = AI(9);
    uint32_t pbo;
    const uint8_t *src = map_src(AP(10), (size_t)size, &pbo);
    if (!src) { w64_log("[gl-es] compressed upload: cannot read source"); rebind_pbo(pbo); RETV(); }
    if (bound_half(tgt) && w >= 2 && h >= 2) {
        /* 半尺寸存储：一片一片解再缩，逐片上传 */
        int nz = d > 0 ? d : 1, hw = w / 2, hh = h / 2;
        size_t sb = (size_t)((w + 3) / 4) * ((h + 3) / 4) * (size_t)dxt_bytes(fmt);
        uint8_t *out = scratch((size_t)hw * hh * 4);
        if (!out) { unmap_src(pbo); rebind_pbo(pbo); RETV(); }
        err_drain_pre("glCompressedTexSubImage3D");
        for (int i = 0; i < nz; i++) {
            dxt_halve(fmt, src + (size_t)i * sb, w, h, out);
            p(tgt, lvl, x / 2, y / 2, z + i, hw, hh, 1, 0x1908, 0x1401, out);
        }
        check_gl_err("glCompressedTexSubImage3D", hw, hh, nz);
        unmap_src(pbo);
        rebind_pbo(pbo);
        log_shrink("compressed sub 3d", w, h, nz, hw, hh, tex_low_on());
        RETV();
    }
    /* 逐层解、逐层上传：峰值只有「一层」（4096² 是 64 MB），不再需要整卷 w*h*4*d（192 MB）。
     * 低端机加载时被 LOW_MEMORY 杀掉，最大的单笔就是这个整卷缓冲。 */
    const int nz = d > 0 ? d : 1;
    const size_t sb = (size_t)((w + 3) / 4) * ((h + 3) / 4) * (size_t)dxt_bytes(fmt);
    uint8_t *sl = scratch((size_t)w * h * 4);
    if (!sl) {
        w64_log("[gl-es] slice buffer %dx%d: out of memory (%.1f MB needed)",
                w, h, (double)w * (double)h * 4.0 / 1048576.0);
        unmap_src(pbo); rebind_pbo(pbo); RETV();
    }
    err_drain_pre("glCompressedTexSubImage3D");
    for (int i = 0; i < nz; i++) {
        dxt_decode_slice(fmt, src + (size_t)i * sb, w, h, sl);
        p(tgt, lvl, x, y, z + i, w, h, 1, 0x1908, 0x1401, sl);
    }
    check_gl_err("glCompressedTexSubImage3D", w, h, nz);
    unmap_src(pbo);
    rebind_pbo(pbo);
    /* Once, right after the biggest upload lands: is there actually an image in the atlas? */
    static int probed;
    if (!probed && w >= 1024 && d > 1) {
        HOST(gi, "glGetIntegerv", void (*)(uint32_t, int32_t *));
        probed = 1;
        if (gi) {
            int32_t tex = 0;
            gi(tgt == 0x8C1A ? 0x8C1D /* TEXTURE_BINDING_2D_ARRAY */ : 0x806A /* _3D */, &tex);
            probe_tex_content("atlas", (uint32_t)tex, w, h);
        }
    }
    RETV();
}
static void es_glCompressedTexSubImage2D(CPU *c)
{
    if (!w64_gles || has_s3tc() || !is_dxt(AU(6))) DESKTOP("glCompressedTexSubImage2D");
    HOST(p, "glTexSubImage2D", void (*)(uint32_t, int32_t, int32_t, int32_t, int32_t, int32_t, uint32_t, uint32_t, const void *));
    uint32_t tgt = AU(0), fmt = AU(6);
    int32_t lvl = AI(1), x = AI(2), y = AI(3), w = AI(4), h = AI(5), size = AI(7);
    uint32_t pbo;
    const uint8_t *src = map_src(AP(8), (size_t)size, &pbo);
    if (!src) { rebind_pbo(pbo); RETV(); }
    if (bound_half(tgt) && w >= 2 && h >= 2) {
        int hw = w / 2, hh = h / 2;
        uint8_t *out = scratch((size_t)hw * hh * 4);
        if (!out) { unmap_src(pbo); rebind_pbo(pbo); RETV(); }
        dxt_halve(fmt, src, w, h, out);
        err_drain_pre("glCompressedTexSubImage2D");
        p(tgt, lvl, x / 2, y / 2, hw, hh, 0x1908, 0x1401, out);
        check_gl_err("glCompressedTexSubImage2D", hw, hh, 1);
        unmap_src(pbo);
        rebind_pbo(pbo);
        log_shrink("compressed sub 2d", w, h, 1, hw, hh, tex_low_on());
        RETV();
    }
    uint8_t *rgba = dxt_decode(fmt, src, w, h, 1);
    unmap_src(pbo);
    if (!rgba) { w64_log("[gl-es] compressed upload 2d %dx%d: decode failed", w, h); rebind_pbo(pbo); RETV(); }
    err_drain_pre("glCompressedTexSubImage2D");
    p(tgt, lvl, x, y, w, h, 0x1908, 0x1401, rgba);
    check_gl_err("glCompressedTexSubImage2D", w, h, 1);
    rebind_pbo(pbo);
    free(rgba);
    RETV();
}
static void es_glCompressedTexImage2D(CPU *c)
{
    if (!w64_gles || has_s3tc() || !is_dxt(AU(2))) DESKTOP("glCompressedTexImage2D");
    HOST(p, "glTexImage2D", void (*)(uint32_t, int32_t, int32_t, int32_t, int32_t, int32_t, uint32_t, uint32_t, const void *));
    uint32_t tgt = AU(0), fmt = AU(2);
    int32_t lvl = AI(1), w = AI(3), h = AI(4), size = AI(6);
    int shrink = tex_shrinkable(w, h, 1);
    int half = tex_half_on() && shrink;
    int32_t ifmt = (tex_low_on() && shrink) ? 0x8056 : 0x8058;
    int hw = w, hh = h;
    uint32_t pbo;
    const uint8_t *src = AP(7) || pbo_bound() ? map_src(AP(7), (size_t)size, &pbo) : NULL;
    uint8_t *rgba = NULL;
    if (half) {
        hw = w / 2; hh = h / 2;
        if (src) {
            uint8_t *sc = scratch((size_t)hw * hh * 4);
            if (sc) { dxt_halve(fmt, src, w, h, sc); rgba = sc; }
            else { half = 0; hw = w; hh = h; }
        }
    }
    if (!half && src) rgba = dxt_decode(fmt, src, w, h, 1);
    if (lvl == 0) ti_set(bound_id(tgt), half);
    if (src) unmap_src(pbo);
    p(tgt, lvl, ifmt, hw, hh, 0, 0x1908, 0x1401, rgba);
    if (src) rebind_pbo(pbo);
    if (!half) free(rgba);
    check_gl_err("glCompressedTexImage2D", hw, hh, 1);
    if (half) log_shrink("compressed image 2d", w, h, 1, hw, hh, ifmt == 0x8056);
    complete_mips(tgt, lvl);
    RETV();
}
static void es_glCompressedTexImage3D(CPU *c)
{
    if (!w64_gles || has_s3tc() || !is_dxt(AU(2))) DESKTOP("glCompressedTexImage3D");
    HOST(p, "glTexImage3D", void (*)(uint32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, uint32_t, uint32_t, const void *));
    uint32_t tgt = T3(AU(0)), fmt = AU(2);
    int32_t lvl = AI(1), w = AI(3), h = AI(4), d = AI(5), size = AI(7);
    int shrink = tex_shrinkable(w, h, d);
    int half = tex_half_on() && shrink;
    int32_t ifmt = (tex_low_on() && shrink) ? 0x8056 : 0x8058;
    int hw = w, hh = h, nz = d > 0 ? d : 1;
    uint32_t pbo;
    const uint8_t *src = AP(8) || pbo_bound() ? map_src(AP(8), (size_t)size, &pbo) : NULL;
    uint8_t *rgba = NULL;
    if (half) {
        hw = w / 2; hh = h / 2;
        if (src) {
            uint8_t *sc = scratch((size_t)hw * hh * 4 * (size_t)nz);
            if (sc) {
                size_t sb = (size_t)((w + 3) / 4) * ((h + 3) / 4) * (size_t)dxt_bytes(fmt);
                for (int i = 0; i < nz; i++)
                    dxt_halve(fmt, src + (size_t)i * sb, w, h, sc + (size_t)i * hw * hh * 4);
                rgba = sc;
            } else { half = 0; hw = w; hh = h; }
        }
    }
    if (!half && src) {
        /* 逐层解、逐层上传：峰值只有一层（4096² 是 64 MB），不再要整卷 w*h*4*d（192 MB）。 */
        if (lvl == 0) ti_set(bound_id(tgt), half);
        p(tgt, lvl, ifmt, hw, hh, d, 0, 0, 0, NULL);      /* 先只建存储 */
        HOST(ps, "glTexSubImage3D", void (*)(uint32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, uint32_t, uint32_t, const void *));
        const int nz = d > 0 ? d : 1;
        const size_t sb = (size_t)((w + 3) / 4) * ((h + 3) / 4) * (size_t)dxt_bytes(fmt);
        uint8_t *sl = scratch((size_t)w * h * 4);
        if (!sl) {
            w64_log("[gl-es] slice buffer %dx%d: out of memory (%.1f MB needed)",
                    w, h, (double)w * (double)h * 4.0 / 1048576.0);
        } else {
            for (int i = 0; i < nz; i++) {
                dxt_decode_slice(fmt, src + (size_t)i * sb, w, h, sl);
                ps(tgt, lvl, 0, 0, i, w, h, 1, 0x1908, 0x1401, sl);
            }
        }
        unmap_src(pbo);                                   /* 解完再解映射：src 已经用完 */
        rebind_pbo(pbo);
        check_gl_err("glCompressedTexImage3D", hw, hh, d);
        complete_mips(tgt, lvl);
        RETV();
    }
    if (lvl == 0) ti_set(bound_id(tgt), half);
    if (src) unmap_src(pbo);
    p(tgt, lvl, ifmt, hw, hh, d, 0, 0x1908, 0x1401, rgba);
    if (src) rebind_pbo(pbo);
    if (!half) free(rgba);
    check_gl_err("glCompressedTexImage3D", hw, hh, d);
    if (half) log_shrink("compressed image 3d", w, h, nz, hw, hh, ifmt == 0x8056);
    complete_mips(tgt, lvl);
    RETV();
}
static void es_glTexStorage3D(CPU *c)
{
    if (!w64_gles || has_s3tc() || !is_dxt(AU(2))) DESKTOP("glTexStorage3D");
    HOST(p, "glTexStorage3D", void (*)(uint32_t, int32_t, uint32_t, int32_t, int32_t, int32_t));
    uint32_t tgt = T3(AU(0));
    int32_t lv = AI(1), w = AI(3), h = AI(4), d = AI(5);
    int shrink = tex_shrinkable(w, h, d);
    int half = tex_half_on() && shrink;
    int32_t ifmt = (tex_low_on() && shrink) ? 0x8056 : 0x8058;
    ti_set(bound_id(tgt), half);
    w64_log("[gl-es] glTexStorage3D DXT %#x %dx%dx%d -> %dx%dx%d %s", AU(2), w, h, d,
            half ? w / 2 : w, half ? h / 2 : h, d, ifmt == 0x8056 ? "RGBA4" : "RGBA8");
    p(tgt, lv, ifmt, half ? w / 2 : w, half ? h / 2 : h, d);
    if (half) log_shrink("texStorage3D", w, h, d, w / 2, h / 2, ifmt == 0x8056);
    RETV();
}
static void es_glTexStorage2D(CPU *c)
{
    if (!w64_gles || has_s3tc() || !is_dxt(AU(2))) DESKTOP("glTexStorage2D");
    HOST(p, "glTexStorage2D", void (*)(uint32_t, int32_t, uint32_t, int32_t, int32_t));
    uint32_t tgt = AU(0);
    int32_t lv = AI(1), w = AI(3), h = AI(4);
    int shrink = tex_shrinkable(w, h, 1);
    int half = tex_half_on() && shrink;
    int32_t ifmt = (tex_low_on() && shrink) ? 0x8056 : 0x8058;
    ti_set(bound_id(tgt), half);
    p(tgt, lv, ifmt, half ? w / 2 : w, half ? h / 2 : h);
    if (half) log_shrink("texStorage2D", w, h, 1, w / 2, h / 2, ifmt == 0x8056);
    RETV();
}

/* ---------------------------------------------------------------- ES float/FBO caps */
static int g_caps_done, g_cbuf_float, g_cbuf_half, g_float_lin;
static int g_msaa_seen;
static uint32_t g_draw_fb, g_read_fb;

static void init_es_caps(void)
{
    if (g_caps_done) return;
    HOST(gi, "glGetIntegerv", void (*)(uint32_t, int32_t *));
    HOST(gs, "glGetStringi", const char *(*)(uint32_t, uint32_t));
    int32_t n = 0;
    gi(0x821D /* GL_NUM_EXTENSIONS */, &n);
    for (int32_t i = 0; i < n; i++) {
        const char *e = gs(0x1F03, (uint32_t)i);
        if (!e) continue;
        if (!strcmp(e, "GL_EXT_color_buffer_float")) g_cbuf_float = 1;
        else if (!strcmp(e, "GL_EXT_color_buffer_half_float")) g_cbuf_half = 1;
        else if (!strcmp(e, "GL_OES_texture_float_linear")) g_float_lin = 1;
    }
    g_caps_done = 1;
    int32_t mt = 0, m3 = 0, ml = 0, mrb = 0;
    gi(0x0D33 /* GL_MAX_TEXTURE_SIZE */, &mt);
    gi(0x8073 /* GL_MAX_3D_TEXTURE_SIZE */, &m3);
    gi(0x88FF /* GL_MAX_ARRAY_TEXTURE_LAYERS */, &ml);
    gi(0x84E8 /* GL_MAX_RENDERBUFFER_SIZE */, &mrb);
    w64_log("[gl-es] caps: cbuf_float=%d cbuf_half=%d float_linear=%d", g_cbuf_float, g_cbuf_half, g_float_lin);
    /* Limits and renderer family in one place: the formats ES refuses (RGB8 attachments, float
     * colour buffers) are accepted by lax drivers and rejected by strict ones, which is exactly
     * how the same build renders on Adreno and comes up blank on Mali. */
    w64_log("[gl-es] limits: tex %d, 3d %d, array-layers %d, rbo %d", mt, m3, ml, mrb);
    is_mali();
}

/* An FBO that is not complete silently swallows every draw: the game looks alive (audio,
 * time, input) and the screen stays empty. Adreno tolerates a few attachment combinations
 * that Mali rejects outright, so the status is worth printing once per framebuffer. */
static void log_fbo_status(uint32_t fb)
{
    static uint32_t fbs[16], st[16];
    static int cnt[16], n;
    if (!fb || !w64_glcheck) return;
    int slot = -1;
    for (int i = 0; i < n; i++) if (fbs[i] == fb) { slot = i; break; }
    if (slot < 0) {
        if (n >= 16) return;
        slot = n++; fbs[slot] = fb; st[slot] = 0; cnt[slot] = 0;
    }
    /* Engines typically bind a framebuffer and attach to it afterwards, so a status taken on the
     * first bind says MISSING_ATTACHMENT even for a perfectly good target. Re-check a few times
     * and only report the transitions. */
    if (cnt[slot]++ >= 6) return;
    HOST(cs, "glCheckFramebufferStatus", uint32_t (*)(uint32_t));
    if (!cs) return;
    uint32_t s = cs(0x8D40 /* GL_FRAMEBUFFER */);
    if (s == st[slot]) return;
    int first = st[slot] == 0;
    st[slot] = s;
    if (s == 0x8CD5 /* COMPLETE */) {
        if (!first) w64_log("[gl-es] fbo %u now complete", fb);
        return;
    }
    HOST(ga, "glGetFramebufferAttachmentParameteriv", void (*)(uint32_t, uint32_t, uint32_t, int32_t *));
    w64_log("[gl-es] fbo %u status %#x INCOMPLETE", fb, s);
    if (!ga) return;
    for (uint32_t at = 0x8CE0; at <= 0x8CE5; at++) {          /* COLOR_ATTACHMENT0..5 */
        int32_t type = 0, name = 0;
        ga(0x8D40, at, 0x8CD0 /* OBJECT_TYPE */, &type);
        if (type != 0x1702 /* TEXTURE */ && type != 0x8D41 /* RENDERBUFFER */) continue;
        ga(0x8D40, at, 0x8CD1 /* OBJECT_NAME */, &name);
        w64_log("[gl-es]   colour%u %s %d", at - 0x8CE0, type == 0x1702 ? "texture" : "renderbuffer", name);
    }
    int32_t type = 0, name = 0;
    ga(0x8D40, 0x8D00 /* DEPTH_ATTACHMENT */, 0x8CD0, &type);
    if (type == 0x1702 || type == 0x8D41) {
        ga(0x8D40, 0x8D00, 0x8CD1, &name);
        w64_log("[gl-es]   depth  %s %d", type == 0x1702 ? "texture" : "renderbuffer", name);
    }
}
/* A texture that allocated without a single GL error can still hold the same value in every
 * texel, and that is exactly what "blank screen, game still running" looks like from inside:
 * every sprite and every glyph collapses to one flat colour. Read a block back through a
 * throwaway framebuffer so the log can say whether the atlas actually has content. */
static void probe_tex_content(const char *what, uint32_t tex, int w, int h)
{
    HOST(gf, "glGenFramebuffers", void (*)(int32_t, uint32_t *));
    HOST(df, "glDeleteFramebuffers", void (*)(int32_t, const uint32_t *));
    HOST(bf, "glBindFramebuffer", void (*)(uint32_t, uint32_t));
    HOST(ft, "glFramebufferTextureLayer", void (*)(uint32_t, uint32_t, uint32_t, int32_t, int32_t));
    HOST(cs, "glCheckFramebufferStatus", uint32_t (*)(uint32_t));
    HOST(rp, "glReadPixels", void (*)(int32_t, int32_t, int32_t, int32_t, uint32_t, uint32_t, void *));
    if (!gf || !df || !bf || !ft || !rp || tex == 0) return;
    int pw = w < 48 ? w : 48, ph = h < 48 ? h : 48;
    if (pw <= 0 || ph <= 0) return;
    uint8_t *px = malloc((size_t)pw * ph * 4);
    uint32_t seen[256];
    if (!px) return;
    uint32_t fb = 0;
    gf(1, &fb);
    if (fb) {
        bf(0x8D40, fb);
        ft(0x8D40, 0x8CE0, tex, 0, 0);
        uint32_t st = cs ? cs(0x8D40) : 0;
        for (int k = 0; k < 2 && st == 0x8CD5; k++) {
            int ox = k ? (w - pw) / 2 : 0, oy = k ? (h - ph) / 2 : 0;
            memset(px, 0, (size_t)pw * ph * 4);
            rp(ox, oy, pw, ph, 0x1908, 0x1401, px);
            int mn[4] = {255, 255, 255, 255}, mx[4] = {0, 0, 0, 0}, uniq = 0;
            double sum[4] = {0, 0, 0, 0};
            for (int i = 0; i < pw * ph; i++) {
                uint32_t c = (uint32_t)px[i * 4] | ((uint32_t)px[i * 4 + 1] << 8) |
                             ((uint32_t)px[i * 4 + 2] << 16) | ((uint32_t)px[i * 4 + 3] << 24);
                for (int q = 0; q < 4; q++) {
                    int v = px[i * 4 + q];
                    if (v < mn[q]) mn[q] = v;
                    if (v > mx[q]) mx[q] = v;
                    sum[q] += v;
                }
                int dup = 0;
                for (int q = 0; q < uniq; q++) if (seen[q] == c) { dup = 1; break; }
                if (!dup && uniq < 256) seen[uniq++] = c;
            }
            double n = (double)pw * ph;
            w64_log("[gl-es] atlas readback %s %dx%d at (%d,%d): mean %.0f/%.0f/%.0f/%.0f "
                    "range %d-%d %d-%d %d-%d %d-%d, %d distinct",
                    what, pw, ph, ox, oy, sum[0] / n, sum[1] / n, sum[2] / n, sum[3] / n,
                    mn[0], mx[0], mn[1], mx[1], mn[2], mx[2], mn[3], mx[3], uniq);
        }
        bf(0x8D40, g_draw_fb);
        if (df) df(1, &fb);
        err_drain_pre("probe_tex_content");   /* the probe must not leak an error into the game's */
    }
    free(px);
}
static void es_glBindFramebuffer(CPU *c)
{
    if (!w64_gles) DESKTOP("glBindFramebuffer");
    HOST(p, "glBindFramebuffer", void (*)(uint32_t, uint32_t));
    uint32_t tgt = AU(0), fb = AU(1);
    if (tgt == 0x8D40 /* GL_FRAMEBUFFER */) { g_draw_fb = fb; g_read_fb = fb; }
    else if (tgt == 0x8CA9 /* GL_DRAW_FRAMEBUFFER */) g_draw_fb = fb;
    else if (tgt == 0x8CA8 /* GL_READ_FRAMEBUFFER */) g_read_fb = fb;
    p(tgt, fb);
    if (fb) log_fbo_status(fb);
    RETV();
}

/* SPIRV-Cross renames `uniform sampler2D noise` -> `_noise` in 6 shaders (including Caves godrays
 * and global noise_and_vignette) to avoid colliding with legacy GLSL/local `noise`. */
static void es_glGetUniformLocation(CPU *c)
{
    if (!w64_gles) DESKTOP("glGetUniformLocation");
    HOST(p, "glGetUniformLocation", int32_t (*)(uint32_t, const char *));
    uint32_t prog = AU(0);
    const char *name = AS(1);
    int32_t loc = p(prog, name);
    if (loc < 0 && name && !strcmp(name, "noise")) loc = p(prog, "_noise");
    RET((uint32_t)loc);
}

static uint32_t es_rb_fmt(uint32_t ifmt)
{
    init_es_caps();
    if (ifmt == 0x881A /* RGBA16F */ && !g_cbuf_float && !g_cbuf_half) return 0x8058;
    if (ifmt == 0x8051 /* RGB8 */ || ifmt == 0x1907 /* RGB */) return 0x8058;   /* not renderable in ES */
    if (ifmt == 0x8C41 /* SRGB8 */) return 0x8C43;
    if (ifmt == 0x8814 /* RGBA32F */ && !g_cbuf_float) return g_cbuf_half ? 0x881A : 0x8058;
    if (ifmt == 0x881B /* RGB16F */) return (g_cbuf_float || g_cbuf_half) ? 0x881A : 0x8058;
    if (ifmt == 0x8815 /* RGB32F */) return g_cbuf_float ? 0x8814 : (g_cbuf_half ? 0x881A : 0x8058);
    return ifmt;
}

static void es_glRenderbufferStorage(CPU *c)
{
    if (!w64_gles) DESKTOP("glRenderbufferStorage");
    HOST(p, "glRenderbufferStorage", void (*)(uint32_t, uint32_t, int32_t, int32_t));
    p(AU(0), es_rb_fmt(AU(1)), AI(2), AI(3));
    check_gl_err("glRenderbufferStorage", AI(2), AI(3), 1);
    RETV();
}

static void es_glRenderbufferStorageMultisample(CPU *c)
{
    if (!w64_gles) DESKTOP("glRenderbufferStorageMultisample");
    HOST(p, "glRenderbufferStorageMultisample", void (*)(uint32_t, int32_t, uint32_t, int32_t, int32_t));
    HOST(gi, "glGetInternalformativ", void (*)(uint32_t, uint32_t, uint32_t, int32_t, int32_t *));
    int32_t samples = AI(1);
    uint32_t ifmt = es_rb_fmt(AU(2));
    if (samples > 0) {
        g_msaa_seen = 1;
        if (gi) {
            int32_t max_s = 0;
            gi(0x8D41 /* GL_RENDERBUFFER */, ifmt, 0x80A9 /* GL_SAMPLES */, 1, &max_s);
            if (samples > max_s) samples = max_s;
        }
    }
    p(AU(0), samples, ifmt, AI(3), AI(4));
    RETV();
}

/* ---------------------------------------------------------------- blits */
/* ES rejects depth/stencil bits in a blit whose buffers differ in format (the window surface
 * usually has none) where desktop GL ignores them; log the rest once. */
static void es_glBlitFramebuffer(CPU *c)
{
    if (!w64_gles) DESKTOP("glBlitFramebuffer");
    HOST(p, "glBlitFramebuffer", void (*)(int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, uint32_t, uint32_t));
    uint32_t mask = AU(8), filter = AU(9);
    int32_t drawfb = (int32_t)g_draw_fb, readfb = (int32_t)g_read_fb;
    int32_t x0 = AI(0), y0 = AI(1), x1 = AI(2), y1 = AI(3);
    int32_t d0 = AI(4), d1 = AI(5), d2 = AI(6), d3 = AI(7);
    if (drawfb == 0 || readfb == 0) mask &= 0x4000;          /* default framebuffer: colour only */
    if (filter == 0x2601 && (mask & 0x500)) filter = 0x2600; /* LINEAR not allowed for depth/stencil */
    /* Fast path: when MSAA is off (standard on Android) or rects match, avoid glGetError() stalls */
    int need_check = g_msaa_seen && readfb != 0 && mask == 0x4000 &&
                     (x0 != d0 || y0 != d1 || x1 != d2 || y1 != d3);
    if (!need_check) {
        p(x0, y0, x1, y1, d0, d1, d2, d3, mask, filter);
        RETV();
    }
    HOST(ge, "glGetError", uint32_t (*)(void));
    ge();
    p(x0, y0, x1, y1, d0, d1, d2, d3, mask, filter);
    uint32_t e = ge();
    if (e == 0x502 && mask == 0x4000) {
        /* multisampled source: ES resolves only between identical rectangles. Resolve into a
         * single-sample colour buffer first, then copy with offset/scale from there. */
        HOST(gf, "glGenFramebuffers", void (*)(int32_t, uint32_t *));
        HOST(gr, "glGenRenderbuffers", void (*)(int32_t, uint32_t *));
        HOST(br, "glBindRenderbuffer", void (*)(uint32_t, uint32_t));
        HOST(rs, "glRenderbufferStorage", void (*)(uint32_t, uint32_t, int32_t, int32_t));
        HOST(bf, "glBindFramebuffer", void (*)(uint32_t, uint32_t));
        HOST(fr, "glFramebufferRenderbuffer", void (*)(uint32_t, uint32_t, uint32_t, uint32_t));
        static uint32_t tfb, trb;
        static int32_t tw, th;
        int32_t bx1 = x0 > x1 ? x0 : x1, by1 = y0 > y1 ? y0 : y1;
        if (!tfb) { gf(1, &tfb); gr(1, &trb); }
        if (bx1 > tw || by1 > th) {
            tw = bx1 > tw ? bx1 : tw; th = by1 > th ? by1 : th;
            br(0x8D41, trb);
            rs(0x8D41, 0x8058 /* RGBA8 */, tw, th);
            bf(0x8CA9, tfb);
            fr(0x8CA9, 0x8CE0, 0x8D41, trb);
        }
        bf(0x8CA9 /* DRAW_FRAMEBUFFER */, tfb);
        p(x0, y0, x1, y1, x0, y0, x1, y1, 0x4000, 0x2600);
        bf(0x8CA8 /* READ_FRAMEBUFFER */, tfb);
        bf(0x8CA9, (uint32_t)drawfb);
        p(x0, y0, x1, y1, d0, d1, d2, d3, 0x4000, filter);
        bf(0x8CA8, (uint32_t)readfb);
        e = ge();
    }
    static int logged;
    if (e && logged++ < 5)
        w64_log("[gl-es] glBlitFramebuffer read %d draw %d src %d,%d-%d,%d dst %d,%d-%d,%d mask %#x filter %#x -> %#x",
                readfb, drawfb, x0, y0, x1, y1, d0, d1, d2, d3, mask, filter, e);
    RETV();
}

/* ---------------------------------------------------------------- textures */
static void swap_rb(uint8_t *p, size_t npx) { for (size_t i = 0; i < npx; i++) { uint8_t t = p[4 * i]; p[4 * i] = p[4 * i + 2]; p[4 * i + 2] = t; } }
/* Build the client buffer the driver can take: BGRA swizzled to RGBA (flags & 1) or three
 * components expanded to four with alpha = 255 (flags & 2). NULL means "upload as it is". */
static uint8_t *tex_upload_fix(int flags, const void *data, size_t npx)
{
    if (!flags || !data || npx == 0) return NULL;
    if (flags & 2) {
        const uint8_t *s = data;
        uint8_t *t = malloc(npx * 4);
        if (!t) return NULL;
        for (size_t i = 0; i < npx; i++) {
            t[4 * i + 0] = s[3 * i + 0];
            t[4 * i + 1] = s[3 * i + 1];
            t[4 * i + 2] = s[3 * i + 2];
            t[4 * i + 3] = 255;
        }
        return t;
    }
    uint8_t *t = malloc(npx * 4);
    if (!t) return NULL;
    memcpy(t, data, npx * 4);
    swap_rb(t, npx);
    return t;
}

/* internalformat/format/type -> ES-valid. Returns flags: 1 = client data is BGRA and must be
 * swizzled, 2 = client data is 3-component RGB and must be expanded to RGBA. */
static int es_tex_fix(int32_t *ifmt, uint32_t *fmt, uint32_t *type, int has_data)
{
    int sw = 0, need_alpha = 0;
    init_es_caps();
    if (is_dxt((uint32_t)*ifmt) && !has_s3tc()) { *ifmt = 0x8058; *fmt = 0x1908; *type = 0x1401; }
    if (*fmt == 0x80E1 /* BGRA */) { *fmt = 0x1908; sw = 1; }
    if (*type == 0x8367 /* UNSIGNED_INT_8_8_8_8_REV */) *type = 0x1401;
    switch (*ifmt) {
    case 0x1903: /* RED */ *ifmt = *type == 0x1406 ? 0x822E /* R32F */ : 0x8229; /* R8 */ break;
    case 0x8227: /* RG */ *ifmt = *type == 0x1406 ? 0x8230 : 0x822B; break;
    case 0x1907: /* RGB */
        if (*type == 0x1406) { *ifmt = 0x8815; break; } /* RGB32F */
        /* ES 3 requires R8/RG8/RGB565/RGBA4/RGB5_A1/RGBA8/RGB10_A2 to be colour-renderable and
         * leaves RGB8 out, while desktop GL treats RGB8 as renderable. Adreno tolerates an RGB8
         * attachment; Mali rejects it so the render target gets no attachment at all
         * (glCheckFramebufferStatus -> 0x8CD7 MISSING_ATTACHMENT) and the whole scene pass writes
         * nowhere. Widen the storage to RGBA8 but keep the 3-component client format: the driver
         * expands alpha to 1, which is exactly what an RGB8 texture already samples as. */
        *ifmt = 0x8058;
        need_alpha = 1;
        break;
    case 0x1908: /* RGBA */ if (*type == 0x1406) *ifmt = 0x8814; /* RGBA32F */ else if (*type == 0x140B) *ifmt = 0x881A; break;
    case 0x881A: /* RGBA16F: Caves/HDR FBOs pass type=GL_UNSIGNED_BYTE + NULL, illegal in ES (0x502 -> 0x506 FBO crash on Mali!) */
        *fmt = 0x1908;
        if (g_cbuf_float || g_cbuf_half) {
            if (*type != 0x140B && *type != 0x1406) *type = 0x140B; /* GL_HALF_FLOAT */
        } else if (!has_data) {
            *ifmt = 0x8058; *type = 0x1401;
        } else {
            if (*type != 0x140B && *type != 0x1406) *type = 0x140B;
        }
        break;
    case 0x8814: /* RGBA32F: ground_lighting uses 12x12 RGBA32F with GL_LINEAR (incomplete without OES_texture_float_linear) */
        *fmt = 0x1908;
        if (*type != 0x1406) *type = 0x1406; /* GL_FLOAT */
        if (!g_float_lin) *ifmt = 0x881A;    /* RGBA16F accepts GL_FLOAT upload and is linearly filterable in core ES 3.0 */
        break;
    case 0x881B: /* RGB16F: not color-renderable in ES */
        if (!has_data) {
            *fmt = 0x1908;
            if (g_cbuf_float || g_cbuf_half) { *ifmt = 0x881A; if (*type != 0x140B && *type != 0x1406) *type = 0x140B; }
            else { *ifmt = 0x8058; *type = 0x1401; }
        } else if (*type != 0x140B && *type != 0x1406) *type = 0x140B;
        break;
    case 0x8815: /* RGB32F */
        if (*type != 0x1406) *type = 0x1406;
        if (!g_float_lin) *ifmt = 0x881B;
        break;
    case 0x822D: /* R16F */ case 0x822F: /* RG16F */
        if (*type != 0x140B && *type != 0x1406) *type = 0x140B;
        break;
    case 0x822E: /* R32F */ case 0x8230: /* RG32F */
        if (*type != 0x1406) *type = 0x1406;
        break;
    case 0x1902: /* DEPTH_COMPONENT */ *ifmt = *type == 0x1406 ? 0x8CAC /* DEPTH32F */ : 0x81A6; /* DEPTH24 */
                 if (*type == 0x1401) *type = 0x1405; break;
    case 0x81A5: /* DEPTH_COMPONENT16 */ if (*type == 0x1406) *ifmt = 0x8CAC; break;
    case 0x81A7: /* DEPTH_COMPONENT32 */ *ifmt = 0x8CAC; *type = 0x1406; break;
    case 0x84F9: /* DEPTH_STENCIL */ *ifmt = 0x88F0; /* DEPTH24_STENCIL8 */ *type = 0x84FA; break;
    case 0x8058: /* RGBA8 */ if (*type != 0x1401) *type = 0x1401; break;
    case 0x8051: /* RGB8: same renderability gap as unsized RGB above */
        *ifmt = 0x8058;
        need_alpha = 1;
        break;
    case 0x8C41: /* SRGB8: also not colour-renderable in ES; SRGB8_ALPHA8 is */
        *ifmt = 0x8C43;
        need_alpha = 1;
        break;
    case 0x8C43: /* SRGB8_ALPHA8 */ break;
    }
    /* A 4-component internal format with a 3-component client format is INVALID_OPERATION on
     * strict drivers (Mali answers 0x502 and allocates nothing at all), so the client side has to
     * follow the storage: upload RGBA and pad alpha with 255. */
    if (need_alpha && *fmt == 0x1907) {
        if (!has_data) { *fmt = 0x1908; *type = 0x1401; }
        else if (*type == 0x1401) { *fmt = 0x1908; sw |= 2; }
    }
    if (*ifmt == 0x88F0) { *fmt = 0x84F9; *type = 0x84FA; }
    if (*ifmt == 0x81A6 || *ifmt == 0x81A5 || *ifmt == 0x8CAC) *fmt = 0x1902;
    return sw;
}
/* One line per distinct texture-allocation signature: the run's whole texture inventory. Records
 * what the game asked for and what we actually handed the driver, which is how a format the ES
 * driver refuses gets caught without guessing. */
static void log_tex(const char *fn, uint32_t tgt, int32_t want, int32_t got, uint32_t fmt, uint32_t type,
                    int w, int h, int d, int b)
{
    typedef struct { const char *fn; uint32_t tgt; int32_t want, got, w, h, d, b; uint32_t fmt, type; } sig_t;
    static sig_t sigs[96];
    static int n;
    for (int i = 0; i < n; i++) {
        const sig_t *s = &sigs[i];
        if (s->fn == fn && s->tgt == tgt && s->want == want && s->got == got && s->fmt == fmt &&
            s->type == type && s->w == w && s->h == h && s->d == d && s->b == b) return;
    }
    if (n >= 96) return;
    sigs[n].fn = fn; sigs[n].tgt = tgt; sigs[n].want = want; sigs[n].got = got;
    sigs[n].fmt = fmt; sigs[n].type = type;
    sigs[n].w = w; sigs[n].h = h; sigs[n].d = d; sigs[n].b = b; n++;
    /* The target matters as much as the format: the engine creates its atlas with glTexImage3D
     * and the shader declares `uniform sampler2DArray bitmap_atlas`, so a texture object left on
     * GL_TEXTURE_3D is bound to a sampler of the wrong type, which strict drivers refuse. */
    if (want == got)
        w64_log("[gl-es] %s target %#x %dx%dx%d border %d internal %#x format %#x type %#x", fn, tgt, w, h, d, b, want, fmt, type);
    else
        w64_log("[gl-es] %s target %#x %dx%dx%d border %d internal %#x -> %#x format %#x type %#x", fn, tgt, w, h, d, b, want, got, fmt, type);
    if (d > 1)
        w64_log("[gl-es]   %dx%dx%d as RGBA8 = %.1f MB", w, h, d, (double)w * (double)h * (double)d * 4.0 / 1048576.0);
}
/* A texture upload that fails silently is exactly how "everything is blank but the app runs"
 * happens, so surface the GL error with the dimensions that caused it. */
/* A texture that is mipmapped but only partly created is *incomplete*, and drivers disagree
 * about what an incomplete texture samples as: Adreno quietly clamps to the levels that exist,
 * Mali/others return a constant, so every sprite, glyph and panel collapses to one flat colour
 * ("blank screen, game still running"). Cap GL_TEXTURE_MAX_LEVEL at the deepest level the game
 * actually created so the set is complete again. Only ever raised, never lowered. */
static int32_t tex_maxlvl[512];
static uint32_t tex_maxtag[512];
/* This helper runs on every 3D/array allocation, so anything it raises must never leak into the
 * caller's error check (that leak is what turned one real failure into four phantom ones). Name
 * the step that fails and swallow it here. */
static void cm_err(const char *step)
{
    HOST(ge, "glGetError", uint32_t (*)(void));
    if (!ge) return;
    static int logged;
    uint32_t e;
    int n = 0;
    while ((e = ge()) != 0) {
        if (logged++ < 8) w64_log("[gl-es] complete_mips: %s -> glError %#x", step, e);
        if (++n >= 4) break;
    }
}
static void complete_mips(uint32_t tgt, int32_t lvl)
{
    if (lvl < 0 || lvl > 24) return;
    uint32_t bind;
    switch (tgt) {
    case 0x806F: bind = 0x806A; break;   /* TEXTURE_3D       -> TEXTURE_BINDING_3D */
    case 0x8C1A: bind = 0x8C1D; break;   /* TEXTURE_2D_ARRAY -> TEXTURE_BINDING_2D_ARRAY */
    default: return;                     /* plain 2D: leave the game's own MAX_LEVEL alone */
    }
    HOST(gi, "glGetIntegerv", void (*)(uint32_t, int32_t *));
    HOST(gp, "glGetTexParameteriv", void (*)(uint32_t, uint32_t, int32_t *));
    HOST(tp, "glTexParameteri", void (*)(uint32_t, uint32_t, int32_t));
    if (!gi || !tp) return;
    int32_t tex = 0;
    gi(bind, &tex);
    cm_err("glGetIntegerv(binding)");
    if (tex <= 0) return;
    if (gp) {
        HOST(ge0, "glGetError", uint32_t (*)(void));
        int32_t imm = 0;
        if (ge0) while (ge0()) { }          /* 丢掉调用方遗留的错误 */
        gp(tgt, 0x91BF /* GL_TEXTURE_IMMUTABLE_FORMAT */, &imm);
        /* 对普通（非 immutable）纹理查这个参数，Mali 明确回 INVALID_ENUM。
         * 这是合法查询的正常结果，不是错误：以前每次建纹理都刷一行 glError 0x500。 */
        if (ge0) while (ge0()) { }
        if (imm) return;                 /* immutable textures are complete by construction */
    }
    int slot = (int)tex & 511;
    if (tex_maxtag[slot] != (uint32_t)tex) { tex_maxtag[slot] = (uint32_t)tex; tex_maxlvl[slot] = -1; }
    if (lvl <= tex_maxlvl[slot]) return;
    tex_maxlvl[slot] = lvl;
    tp(tgt, 0x813D /* GL_TEXTURE_MAX_LEVEL */, lvl);
    cm_err("glTexParameteri(MAX_LEVEL)");
}
/* glGenerateMipmap builds the whole chain, so give MAX_LEVEL back to the default first and let
 * complete_mips start over for this texture (it would otherwise clamp the chain it just made). */
static void es_glGenerateMipmap(CPU *c)
{
    if (!w64_gles) DESKTOP("glGenerateMipmap");
    HOST(p, "glGenerateMipmap", void (*)(uint32_t));
    HOST(tp, "glTexParameteri", void (*)(uint32_t, uint32_t, int32_t));
    HOST(gi, "glGetIntegerv", void (*)(uint32_t, int32_t *));
    uint32_t tgt = T3(AU(0));
    if (tp) tp(tgt, 0x813D, 1000);
    if (gi) {
        uint32_t bind = tgt == 0x806F ? 0x806A : tgt == 0x8C1A ? 0x8C1D : 0;
        int32_t tex = 0;
        if (bind) { gi(bind, &tex); if (tex > 0) tex_maxtag[(int)tex & 511] = 0; }
    }
    if (p) p(tgt);
    check_gl_err("glGenerateMipmap", 0, 0, 0);
    RETV();
}

static int is_mali(void)
{
    static int m = -1;
    if (m >= 0) return m;
    HOST(gs, "glGetString", const uint8_t *(*)(uint32_t));
    const char *r = gs ? (const char *)gs(0x1F01 /* GL_RENDERER */) : NULL;
    m = (r && strstr(r, "Mali")) ? 1 : 0;
    w64_log("[gl-es] renderer %s: %s", r ? r : "?", m ? "Mali (strict)" : "not Mali");
    return m;
}

/* The atlas is a 3D texture sized from GL_MAX_3D_TEXTURE_SIZE. Mali reports 4096 where Adreno
 * reports 2048, so the same build asks Mali for a 192 MB RGBA8 volume and Adreno for a 48 MB one;
 * the big one comes back with no error and no usable contents. Report the Adreno number so the
 * engine packs the atlas it packs on the phones that work. */
static void es_glGetIntegerv(CPU *c)
{
    if (!w64_gles) DESKTOP("glGetIntegerv");
    HOST(p, "glGetIntegerv", void (*)(uint32_t, int32_t *));
    uint32_t pn = AU(0);
    int32_t *out = (int32_t *)(uintptr_t)A(1);
    p(pn == 0x806A /* TEXTURE_BINDING_3D */ ? 0x8C1D /* TEXTURE_BINDING_2D_ARRAY */ : pn, out);
    if (!out) RETV();
    if (pn == 0x8073 /* GL_MAX_3D_TEXTURE_SIZE */ || pn == 0x0D33 /* GL_MAX_TEXTURE_SIZE */) {
        static int logged;
        if (!logged++) w64_log("[gl-es] game asked %s -> %d", pn == 0x8073 ? "MAX_3D_TEXTURE_SIZE" : "MAX_TEXTURE_SIZE", *out);
    }
    RETV();
}
/* glGetError keeps one sticky slot: an error raised by some earlier, unrelated call is reported
 * against whichever call we check next. That is how a real glGenTextures ended up logged as
 * "FAILED: glError 0x500" (INVALID_ENUM is not even possible there) and sent a whole round of
 * debugging after phantom upload failures. Clear the slot before the call under test so the line
 * printed afterwards belongs to that call. */
static void err_drain_pre(const char *what)
{
    HOST(ge, "glGetError", uint32_t (*)(void));
    if (!ge) return;
    static int logged;
    uint32_t e;
    int n = 0;
    while ((e = ge()) != 0) {
        if (logged++ < 10)
            w64_log("[gl-es] stale glError %#x cleared before %s (raised by an earlier call)", e, what);
        if (++n >= 8) break;
    }
}
static void check_gl_err(const char *what, int w, int h, int d)
{
    HOST(ge, "glGetError", uint32_t (*)(void));
    if (!ge) return;
    uint32_t e;
    int n = 0;
    while ((e = ge()) != 0) {
        w64_log("[gl-es] %s %dx%dx%d FAILED: glError %#x", what, w, h, d, e);
        if (++n >= 4) break;
    }
}
static void es_glTexImage2D(CPU *c)
{
    if (!w64_gles) DESKTOP("glTexImage2D");
    HOST(p, "glTexImage2D", void (*)(uint32_t, int32_t, int32_t, int32_t, int32_t, int32_t, uint32_t, uint32_t, const void *));
    uint32_t tgt = AU(0), fmt = AU(6), type = AU(7);
    int32_t lvl = AI(1), ifmt = AI(2), w = AI(3), h = AI(4), b = AI(5);
    const void *data = AP(8);
    int32_t want = ifmt;
    /* ES requires border == 0; desktop GL accepts 1 and the game does ask for it on a few
     * legacy-style uploads, which ES answers with INVALID_VALUE and no storage at all. */
    if (b != 0) {
        static int warned; if (!warned++) w64_log("[gl-es] glTexImage2D border %d -> 0 (ES requires 0)", b);
        b = 0;
    }
    int sw = es_tex_fix(&ifmt, &fmt, &type, data != NULL);
    /* 低配纹理：只碰大图；带数据的上传要能自己缩小才动尺寸，否则按原样建（宁可不缩也别错位）。 */
    int shrink = tex_shrinkable(w, h, 1);
    int can_halve = data == NULL || (fmt == 0x1908 && type == 0x1401 && !pbo_bound());
    int half = (lvl == 0 ? (tex_half_on() && shrink && can_halve) : bound_half(tgt)) && w >= 2 && h >= 2;
    if (ifmt == 0x8058 && tex_low_on() && shrink) ifmt = 0x8056;
    int hw = half ? w / 2 : w, hh = half ? h / 2 : h;
    if (lvl == 0) ti_set(bound_id(tgt), half);
    if (w <= 0 || h <= 0) {
        /* 0x0 的渲染目标说明游戏算尺寸时拿到了 0（窗口/surface 还没就绪），之后整帧都是坏的。
         * 记下是谁干的：调用地址能直接对回游戏里的那段代码。 */
        char st[200];
        w64_guest_stack(c, st, sizeof st);
        w64_log("[gl-es] glTexImage2D %dx%d (lvl %d, ifmt %#x) from%s - zero-sized target", w, h, lvl, (unsigned)want, st[0] ? st : " ?");
    }
    log_tex("glTexImage2D", tgt, want, ifmt, fmt, type, hw, hh, 1, b);
    err_drain_pre("glTexImage2D");
    uint8_t *fixed = NULL;
    if (data && type == 0x1401 && !pbo_bound()) {
        if (half) fixed = rgba_halve(data, w, h, 1);
        else fixed = tex_upload_fix(sw, data, (size_t)w * (size_t)h);
    }
    if (fixed) { p(tgt, lvl, ifmt, hw, hh, b, fmt, type, fixed); free(fixed); }
    else p(tgt, lvl, ifmt, hw, hh, b, fmt, type, data);
    check_gl_err("glTexImage2D", hw, hh, 1);
    if (half) log_shrink("texImage2D", w, h, 1, hw, hh, ifmt == 0x8056);
    complete_mips(tgt, lvl);
    RETV();
}
static void es_glTexSubImage2D(CPU *c)
{
    if (!w64_gles) DESKTOP("glTexSubImage2D");
    HOST(p, "glTexSubImage2D", void (*)(uint32_t, int32_t, int32_t, int32_t, int32_t, int32_t, uint32_t, uint32_t, const void *));
    uint32_t tgt = AU(0), fmt = AU(6), type = AU(7);
    int32_t lvl = AI(1), x = AI(2), y = AI(3), w = AI(4), h = AI(5), dummy = 0;
    const void *data = AP(8);
    int sw = es_tex_fix(&dummy, &fmt, &type, data != NULL);
    /* A sub-image has to match the storage the texture was given, and every RGB texture becomes
     * RGBA8 here, so a 3-component upload would be rejected: widen it. */
    if (fmt == 0x1907 && type == 0x1401) { fmt = 0x1908; sw |= 2; }
    /* 半尺寸存储：像素矩形跟着缩一半，数据 2x2 平均后再传 */
    if (bound_half(tgt) && data && w >= 2 && h >= 2 && fmt == 0x1908 && type == 0x1401 && !pbo_bound()) {
        uint8_t *small = rgba_halve(data, w, h, 1);
        if (small) {
            p(tgt, lvl, x / 2, y / 2, w / 2, h / 2, fmt, type, small);
            free(small);
            check_gl_err("glTexSubImage2D", w / 2, h / 2, 1);
            RETV();
        }
    }
    uint8_t *fixed = (data && type == 0x1401 && !pbo_bound())
                         ? tex_upload_fix(sw, data, (size_t)w * (size_t)h) : NULL;
    if (fixed) { p(tgt, lvl, x, y, w, h, fmt, type, fixed); free(fixed); }
    else p(tgt, lvl, x, y, w, h, fmt, type, data);
    check_gl_err("glTexSubImage2D", w, h, 1);
    RETV();
}
static void es_glTexImage3D(CPU *c)
{
    if (!w64_gles) DESKTOP("glTexImage3D");
    HOST(p, "glTexImage3D", void (*)(uint32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, uint32_t, uint32_t, const void *));
    uint32_t tgt = T3(AU(0)), fmt = AU(7), type = AU(8);
    int32_t lvl = AI(1), ifmt = AI(2), w = AI(3), h = AI(4), d = AI(5), b = AI(6);
    const void *data = AP(9);
    int32_t want = ifmt;
    if (b != 0) {
        static int warned; if (!warned++) w64_log("[gl-es] glTexImage3D border %d -> 0 (ES requires 0)", b);
        b = 0;
    }
    int sw = es_tex_fix(&ifmt, &fmt, &type, data != NULL);
    int shrink = tex_shrinkable(w, h, d);
    int can_halve = data == NULL || (fmt == 0x1908 && type == 0x1401 && !pbo_bound());
    int half = (lvl == 0 ? (tex_half_on() && shrink && can_halve) : bound_half(tgt)) && w >= 2 && h >= 2;
    if (ifmt == 0x8058 && tex_low_on() && shrink) ifmt = 0x8056;
    int hw = half ? w / 2 : w, hh = half ? h / 2 : h;
    if (lvl == 0) ti_set(bound_id(tgt), half);
    log_tex("glTexImage3D", tgt, want, ifmt, fmt, type, hw, hh, d, b);
    err_drain_pre("glTexImage3D");
    uint8_t *fixed = NULL;
    if (data && type == 0x1401 && !pbo_bound()) {
        if (half) fixed = rgba_halve(data, w, h, d);
        else fixed = tex_upload_fix(sw, data, (size_t)w * (size_t)h * (size_t)(d > 0 ? d : 1));
    }
    if (fixed) { p(tgt, lvl, ifmt, hw, hh, d, b, fmt, type, fixed); free(fixed); }
    else p(tgt, lvl, ifmt, hw, hh, d, b, fmt, type, data);
    check_gl_err("glTexImage3D", hw, hh, d);
    if (half) log_shrink("texImage3D", w, h, d > 0 ? d : 1, hw, hh, ifmt == 0x8056);
    complete_mips(tgt, lvl);
    RETV();
}
static void es_glTexSubImage3D(CPU *c)
{
    if (!w64_gles) DESKTOP("glTexSubImage3D");
    HOST(p, "glTexSubImage3D", void (*)(uint32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, uint32_t, uint32_t, const void *));
    uint32_t tgt = T3(AU(0)), fmt = AU(8), type = AU(9);
    int32_t lvl = AI(1), x = AI(2), y = AI(3), z = AI(4), w = AI(5), h = AI(6), d = AI(7), dummy = 0;
    const void *data = AP(10);
    int sw = es_tex_fix(&dummy, &fmt, &type, data != NULL);
    if (fmt == 0x1907 && type == 0x1401) { fmt = 0x1908; sw |= 2; }
    if (bound_half(tgt) && data && w >= 2 && h >= 2 && fmt == 0x1908 && type == 0x1401 && !pbo_bound()) {
        uint8_t *small = rgba_halve(data, w, h, d);
        if (small) {
            p(tgt, lvl, x / 2, y / 2, z, w / 2, h / 2, d, fmt, type, small);
            free(small);
            check_gl_err("glTexSubImage3D", w / 2, h / 2, d);
            RETV();
        }
    }
    uint8_t *fixed = (data && type == 0x1401 && !pbo_bound())
                         ? tex_upload_fix(sw, data, (size_t)w * (size_t)h * (size_t)(d > 0 ? d : 1)) : NULL;
    if (fixed) { p(tgt, lvl, x, y, z, w, h, d, fmt, type, fixed); free(fixed); }
    else p(tgt, lvl, x, y, z, w, h, d, fmt, type, data);
    check_gl_err("glTexSubImage3D", w, h, d);
    RETV();
}
static void es_glTexParameteri(CPU *c)
{
    if (!w64_gles) DESKTOP("glTexParameteri");
    HOST(p, "glTexParameteri", void (*)(uint32_t, uint32_t, int32_t));
    uint32_t pn = AU(1);
    int32_t v = AI(2);
    if (v == 0x2900 /* CLAMP */ || v == 0x812D /* CLAMP_TO_BORDER: desktop only, ES has no border colour */)
        v = 0x812F;
    if (pn == 0x8501 /* TEXTURE_LOD_BIAS */) RETV();
    p(T3(AU(0)), pn, v);
    RETV();
}

/* W64_GLSTAT=1: glCopyTexSubImage2D calls and copied pixels per frame (5 s averages) */
uint64_t w64_frame_count(void);
static void es_glCopyTexSubImage2D(CPU *c)
{
    HOST(p, "glCopyTexSubImage2D", void (*)(uint32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t));
    static int stat = -1;
    if (stat < 0) stat = getenv("W64_GLSTAT") != NULL;
    int32_t w = AI(6), h = AI(7);
    if (stat) {
        static uint64_t n, px, f0, maxw, maxh;
        uint64_t f = w64_frame_count();
        if (!f0) f0 = f;
        n++; px += (uint64_t)w * (uint64_t)h;
        if ((uint64_t)w * h > maxw * maxh) { maxw = (uint64_t)w; maxh = (uint64_t)h; }
        if (f - f0 >= 300) {
            w64_log("[glstat] glCopyTexSubImage2D %.1f calls/frame, %.2f Mpx/frame, largest %llux%llu",
                    (double)n / (double)(f - f0), (double)px / 1e6 / (double)(f - f0), (unsigned long long)maxw, (unsigned long long)maxh);
            n = px = maxw = maxh = 0; f0 = f;
        }
    }
    p(AU(0), AI(1), AI(2), AI(3), AI(4), AI(5), w, h);
    RETV();
}

/* glTexBuffer is a straight pass-through, and it is one of the very few calls that fails on Mali
 * and not on Adreno (INVALID_VALUE). Name the arguments so the rejected combination is visible
 * instead of just the function name. */
/* The engine derives every sprite's tint, atlas layer and texture coordinates from
 * `texelFetch(bitmap_atlas_info, ...)`, i.e. from a buffer texture made with glTexBuffer
 * (see shaders/swf_lib.shader). Mali answers that call with INVALID_VALUE, and the failure is
 * silent: an incomplete buffer texture samples as junk, so all of the game's art and text
 * collapses into flat colour blocks while the audio, the frame counter and the input keep going.
 * Retry as glTexBufferRange with an explicit size, and keep retrying per frame until the buffer
 * holds a data store, since the engine may call glTexBuffer before it ever fills the buffer. */
typedef struct { uint32_t ifmt, buf; int tries; } texbuf_t;
static texbuf_t g_tb[8];
static int g_tb_n;

static int texbuf_size(uint32_t buf)
{
    HOST(gi, "glGetIntegerv", void (*)(uint32_t, int32_t *));
    HOST(bb, "glBindBuffer", void (*)(uint32_t, uint32_t));
    HOST(gp, "glGetBufferParameteriv", void (*)(uint32_t, uint32_t, int32_t *));
    if (!gi || !bb || !gp || !buf) return -1;
    int32_t prev = 0, size = 0;
    gi(0x8C2B /* GL_TEXTURE_BUFFER_BINDING */, &prev);
    bb(0x8C2A /* GL_TEXTURE_BUFFER */, buf);
    gp(0x8C2A, 0x8764 /* GL_BUFFER_SIZE */, &size);
    bb(0x8C2A, (uint32_t)prev);
    return size;
}
static uint32_t texbuf_apply(uint32_t ifmt, uint32_t buf)
{
    HOST(p, "glTexBuffer", void (*)(uint32_t, uint32_t, uint32_t));
    HOST(pr, "glTexBufferRange", void (*)(uint32_t, uint32_t, uint32_t, int64_t, int64_t));
    HOST(ge, "glGetError", uint32_t (*)(void));
    if (!p) return 0x0500;
    p(0x8C2A, ifmt, buf);
    uint32_t e = ge ? ge() : 0;
    if (!e) return 0;
    int size = texbuf_size(buf);
    if (pr && size > 0) {
        pr(0x8C2A, ifmt, buf, 0, (int64_t)size);
        uint32_t e2 = ge ? ge() : 0;
        if (!e2) return 0;
        e = e2;
    }
    return e;
}
static void es_glTexBuffer(CPU *c)
{
    if (!w64_gles) DESKTOP("glTexBuffer");
    uint32_t tgt = AU(0), ifmt = AU(1), buf = AU(2);
    err_drain_pre("glTexBuffer");
    uint32_t e = texbuf_apply(ifmt, buf);
    static int logged;
    if (!e) {
        if (logged++ < 4)
            w64_log("[gl-es] glTexBuffer(target %#x, internal %#x, buffer %u) ok, size %d",
                    tgt, ifmt, buf, texbuf_size(buf));
        RETV();
    }
    if (logged++ < 6)
        w64_log("[gl-es] glTexBuffer(target %#x, internal %#x, buffer %u) FAILED %#x, size %d "
                "(buffer texture incomplete -> samplerBuffer reads junk)", tgt, ifmt, buf, e, texbuf_size(buf));
    for (int i = 0; i < g_tb_n; i++) if (g_tb[i].buf == buf) RETV();
    if (g_tb_n < 8) {
        g_tb[g_tb_n].ifmt = ifmt; g_tb[g_tb_n].buf = buf; g_tb[g_tb_n].tries = 0; g_tb_n++;
    }
    RETV();
}
void w64_texbuf_tick(void)
{
    for (int i = 0; i < g_tb_n; i++) {
        if (!g_tb[i].buf) continue;
        if (g_tb[i].tries >= 240) { g_tb[i].buf = 0; continue; }
        g_tb[i].tries++;
        if (!texbuf_apply(g_tb[i].ifmt, g_tb[i].buf)) {
            w64_log("[gl-es] glTexBuffer retry for buffer %u succeeded on attempt %d (size %d)",
                    g_tb[i].buf, g_tb[i].tries, texbuf_size(g_tb[i].buf));
            g_tb[i].buf = 0;
        }
    }
}

static const w64_export_t es_exports[] = {
    { "OPENGL32.dll", "glBindFramebuffer", es_glBindFramebuffer },
    { "OPENGL32.dll", "glBindTexture", es_glBindTexture },
    { "OPENGL32.dll", "glTexBuffer", es_glTexBuffer },
    { "OPENGL32.dll", "glGetIntegerv", es_glGetIntegerv },
    { "OPENGL32.dll", "glGenerateMipmap", es_glGenerateMipmap },
    { "OPENGL32.dll", "glGetUniformLocation", es_glGetUniformLocation },
    { "OPENGL32.dll", "glRenderbufferStorage", es_glRenderbufferStorage },
    { "OPENGL32.dll", "glRenderbufferStorageMultisample", es_glRenderbufferStorageMultisample },
    { "OPENGL32.dll", "glCopyTexSubImage2D", es_glCopyTexSubImage2D },
    { "OPENGL32.dll", "glCreateShader", es_glCreateShader },
    { "OPENGL32.dll", "glPolygonMode", es_glPolygonMode },
    { "OPENGL32.dll", "glPointSize", es_glPointSize },
    { "OPENGL32.dll", "glBindFragDataLocation", es_glBindFragDataLocation },
    { "OPENGL32.dll", "glClearDepth", es_glClearDepth },
    { "OPENGL32.dll", "glDepthRange", es_glDepthRange },
    { "OPENGL32.dll", "glDrawBuffer", es_glDrawBuffer },
    { "OPENGL32.dll", "glMapBuffer", es_glMapBuffer },
    { "OPENGL32.dll", "glEnable", es_glEnable },
    { "OPENGL32.dll", "glDisable", es_glDisable },
    { "OPENGL32.dll", "glTexImage2D", es_glTexImage2D },
    { "OPENGL32.dll", "glTexSubImage2D", es_glTexSubImage2D },
    { "OPENGL32.dll", "glTexImage3D", es_glTexImage3D },
    { "OPENGL32.dll", "glTexSubImage3D", es_glTexSubImage3D },
    { "OPENGL32.dll", "glTexParameteri", es_glTexParameteri },
    { "OPENGL32.dll", "glCompressedTexSubImage3D", es_glCompressedTexSubImage3D },
    { "OPENGL32.dll", "glCompressedTexSubImage2D", es_glCompressedTexSubImage2D },
    { "OPENGL32.dll", "glCompressedTexImage2D", es_glCompressedTexImage2D },
    { "OPENGL32.dll", "glCompressedTexImage3D", es_glCompressedTexImage3D },
    { "OPENGL32.dll", "glTexStorage3D", es_glTexStorage3D },
    { "OPENGL32.dll", "glTexStorage2D", es_glTexStorage2D },
    { "OPENGL32.dll", "glBlitFramebuffer", es_glBlitFramebuffer },
    { 0 }
};

/* registered before gl_bridge's import table so these win in w64_find */
__attribute__((constructor(101))) static void gl_es_init(void) { w64_register(es_exports); }
