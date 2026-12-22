/*
 * gl_bridge.c - OpenGL boundary: opengl32 imports, wglGetProcAddress, the few
 * GL entry points that need more than argument marshaling, and frame capture.
 *
 * The game renders with desktop GL 3.2 core (GLSL 150) through GLEW. On a
 * desktop host the calls go straight to the host driver. On OpenGL ES hosts
 * (Android) gl_es.c rewrites shaders and the desktop-only calls.
 */
#define _GNU_SOURCE
#include "sdl_bridge.h"
#include <SDL3/SDL.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <sys/stat.h>
#include <unistd.h>
#include <dlfcn.h>

typedef struct { const char *name; w64_fn fn; } gl_thunk_t;
extern const gl_thunk_t gl_thunks[];
extern const unsigned gl_thunk_count;

const char *w64_current_hostfn(void);

/* ---------------------------------------------------------------- GL 入口点解析
 * 0.4.29：只问 SDL_GL_GetProcAddress 是不够的。
 * 两份玩家日志（Mali-G925-Immortalis MC12 / Adreno 740）都死在同一处：
 *   FATAL: host has no GL entry point glDeleteFramebuffers
 *   FATAL: host has no GL entry point glDeleteTextures
 * SDL 内部是「EGL>=1.5 先 eglGetProcAddress，失败再 dlsym 它的 GLES handle」；某些驱动
 * 或某个时序下两条都空（driver_loaded 掉过、handle 没建起来、或该驱动对核心函数只认
 * dlopen 出来的符号），我们拿到 NULL 就 w64_fatal —— 为了一个「删对象」的调用把整个
 * 进程干掉，代价完全不成比例。
 * 这里改成五条互相独立的路径，最后给 glDelete* 一个空实现兜底：
 *   ① SDL_GL_GetProcAddress  ② eglGetProcAddress  ③ dlsym(RTLD_DEFAULT)
 *   ④ dlopen("libGLESv2.so")  ⑤ 再加 EXT/OES 后缀（老驱动只导出扩展名） */

typedef void *(*PFN_egl_gpa_t)(const char *);
static void *g_egl_lib, *g_gles_lib;
static PFN_egl_gpa_t g_egl_gpa;

static void *dl_sym(void **slot, const char *lib, const char *sym)
{
    if (!*slot) *slot = dlopen(lib, RTLD_LAZY | RTLD_NOLOAD);   /* 已经加载的就别再加载一份 */
    if (!*slot) *slot = dlopen(lib, RTLD_LAZY);
    return *slot ? dlsym(*slot, sym) : NULL;
}

__attribute__((noinline, used)) static void gl_noop(void) { }

static void *gl_resolve_host(const char *name, const char **how)
{
    void *p = (void *)SDL_GL_GetProcAddress(name);
    if (p) { *how = "SDL"; return p; }
    if (!g_egl_gpa) g_egl_gpa = (PFN_egl_gpa_t)dl_sym(&g_egl_lib, "libEGL.so", "eglGetProcAddress");
    if (g_egl_gpa) { p = g_egl_gpa(name); if (p) { *how = "egl"; return p; } }
    p = dlsym(RTLD_DEFAULT, name);
    if (p) { *how = "dlsym"; return p; }
    p = dl_sym(&g_gles_lib, "libGLESv2.so", name);
    if (p) { *how = "libGLESv2"; return p; }
    char alt[96];
    if (snprintf(alt, sizeof alt, "%sEXT", name) < (int)sizeof alt) {
        if (g_egl_gpa) { p = g_egl_gpa(alt); if (p) { *how = "eglEXT"; return p; } }
        p = dlsym(RTLD_DEFAULT, alt);
        if (p) { *how = "dlsymEXT"; return p; }
        p = g_gles_lib ? dlsym(g_gles_lib, alt) : NULL;
        if (p) { *how = "GLESv2EXT"; return p; }
    }
    *how = NULL;
    return NULL;
}

void *gl_host_proc(const char *name)
{
    const char *how = NULL;
    void *p = gl_resolve_host(name, &how);
    if (p) {
        /* 走旁路才打一行：正常驱动（Adreno/Mali 大多数版本）一直走 SDL，日志不会变吵。 */
        if (how && strcmp(how, "SDL")) w64_log("[gl] %s resolved via %s", name, how);
        return p;
    }
    /* 删除类入口点缺失：记一次、当空操作。漏掉一次释放最多多占几 MB，
     * 比让整个游戏退出好得多（这两台机器就是这么死的）。 */
    if (!strncmp(name, "glDelete", 8)) {
        static const char *warned[8];
        static int nw;
        int i, seen = 0;
        for (i = 0; i < nw; i++) if (warned[i] == name) { seen = 1; break; }
        if (!seen && nw < 8) {
            warned[nw++] = name;
            w64_log("[gl] %s not resolved by any path -> no-op (small leak, not fatal)", name);
        }
        return (void *)gl_noop;
    }
    return NULL;
}

static w64_fn gl_thunk(const char *name)
{
    int lo = 0, hi = (int)gl_thunk_count - 1;
    while (lo <= hi) {
        int m = (lo + hi) / 2, r = strcmp(name, gl_thunks[m].name);
        if (!r) return gl_thunks[m].fn;
        if (r < 0) hi = m - 1; else lo = m + 1;
    }
    return NULL;
}

uint64_t w64_gl_proc(const char *name)
{
    uint64_t r = w64_hostfn_named("OPENGL32.dll", name);     /* hand-written first */
    if (r) return r;
    w64_fn f = gl_thunk(name);
    if (!f || !gl_host_proc(name)) {
        if (w64_trace >= 2) w64_log("[gl] no entry point %s", name);
        return 0;
    }
    return w64_hostfn(name, f);
}

int w64_glcheck;
static uint64_t g_glcheck_frames;
void gl_check(const char *n)
{
    static uint32_t (*ge)(void);
    static const char *seen[256];
    static int ns;
    if (!ge) ge = (uint32_t (*)(void))gl_host_proc("glGetError");
    uint32_t e = ge();
    if (!e) return;
    for (int i = 0; i < ns; i++) if (seen[i] == n) return;
    if (ns < 256) seen[ns++] = n;
    w64_log("[gl-err] %s -> %#x", n, e);
}

static void wglGetProcAddress_(CPU *c) { RET(w64_gl_proc(AS(0))); }
static void wglGetCurrentDC_(CPU *c) { RET(0x1234); }

/* ------------------------------------------------------------------ strings */
typedef const uint8_t *(*PFN_glGetString)(uint32_t);
typedef const uint8_t *(*PFN_glGetStringi)(uint32_t, uint32_t);
static void glGetString_(CPU *c)
{
    static PFN_glGetString p;
    if (!p) p = (PFN_glGetString)gl_host_proc("glGetString");
    uint32_t name = AU(0);
    if (w64_gles) {
        if (name == 0x1F02) RET((uintptr_t)"3.3.0 (W64 on OpenGL ES)");          /* GL_VERSION */
        if (name == 0x8B8C) RET((uintptr_t)"3.30");                              /* GL_SHADING_LANGUAGE_VERSION */
    }
    const uint8_t *s = p(name);
    if (w64_trace) w64_log("[gl] glGetString(%#x) = %s", name, s ? (const char *)s : "(null)");
    RET((uintptr_t)s);
}
/* Extensions the guest must not see: W64_HIDE_EXT (comma list) plus, on ES hosts, nothing
 * extra - an ES driver reports ES extension names the desktop game does not look for. */
static int ext_hidden(const char *e)
{
    const char *h = getenv("W64_HIDE_EXT");
    if (!h || !e) return 0;
    size_t n = strlen(e);
    for (const char *p = h; (p = strstr(p, e)); p += n)
        if ((p == h || p[-1] == ',') && (p[n] == 0 || p[n] == ',')) return 1;
    return 0;
}
static void glGetStringi_(CPU *c)
{
    static PFN_glGetStringi p;
    if (!p) p = (PFN_glGetStringi)gl_host_proc("glGetStringi");
    const uint8_t *s = p(AU(0), AU(1));
    if (AU(0) == 0x1F03 /* GL_EXTENSIONS */ && ext_hidden((const char *)s)) {
        if (w64_trace) w64_log("[gl] hiding %s", s);
        s = (const uint8_t *)"GL_W64_hidden_extension";
    }
    RET((uintptr_t)s);
}

/* ------------------------------------------------------------------ shaders */
typedef void (*PFN_glShaderSource)(uint32_t, int32_t, const char *const *, const int32_t *);
char *w64_gl_translate_shader(const char *src, uint32_t shader);   /* gl_es.c; NULL = unchanged */
static void glShaderSource_(CPU *c)
{
    static PFN_glShaderSource p;
    if (!p) p = (PFN_glShaderSource)gl_host_proc("glShaderSource");
    uint32_t sh = AU(0);
    int32_t n = AI(1);
    const char *const *strs = AP(2);
    const int32_t *lens = AP(3);
    size_t tot = 1;
    for (int i = 0; i < n; i++) tot += lens && lens[i] >= 0 ? (size_t)lens[i] : strlen(strs[i]);
    char *all = malloc(tot), *q = all;
    for (int i = 0; i < n; i++) {
        size_t l = lens && lens[i] >= 0 ? (size_t)lens[i] : strlen(strs[i]);
        memcpy(q, strs[i], l); q += l;
    }
    *q = 0;
    static int dumped;
    const char *dd = getenv("W64_SHADER_DUMP");
    if (dd && dumped < 400) {
        char fn[1024];
        snprintf(fn, sizeof fn, "%s/shader_%03d_%u.glsl", dd, dumped++, sh);
        FILE *f = fopen(fn, "w"); if (f) { fputs(all, f); fclose(f); }
    }
    char *t = w64_gles ? w64_gl_translate_shader(all, sh) : NULL;
    const char *src = t ? t : all;
    p(sh, 1, &src, NULL);
    free(t);
    free(all);
    RETV();
}

/* ------------------------------------------------------------------ debug callback */
typedef void (*GLDEBUGPROC_h)(uint32_t, uint32_t, uint32_t, uint32_t, int32_t, const char *, const void *);
typedef void (*PFN_glDebugMessageCallback)(GLDEBUGPROC_h, const void *);
static uint64_t g_dbg_fn, g_dbg_ud;
static void dbg_tramp(uint32_t src, uint32_t type, uint32_t id, uint32_t sev, int32_t len, const char *msg, const void *ud)
{
    (void)ud;
    if (w64_trace) w64_log("[gl-debug] %s", msg);
    if (g_dbg_fn) {
        uint64_t a[7] = { src, type, id, sev, (uint64_t)(uint32_t)len, (uint64_t)(uintptr_t)msg, g_dbg_ud };
        w64_callv(w64_cpu(), g_dbg_fn, 7, a, 0);
    }
}
static void glDebugMessageCallback_(CPU *c)
{
    const char *nm = w64_current_hostfn();
    PFN_glDebugMessageCallback p = (PFN_glDebugMessageCallback)gl_host_proc(nm);
    g_dbg_fn = A(0); g_dbg_ud = A(1);
    if (p) p(g_dbg_fn ? dbg_tramp : NULL, NULL);
    RETV();
}

/* ------------------------------------------------------------------ frame capture + swap */
typedef void (*PFN_glReadPixels)(int32_t, int32_t, int32_t, int32_t, uint32_t, uint32_t, void *);
typedef void (*PFN_glGetIntegerv)(uint32_t, int32_t *);
typedef void (*PFN_glBindFramebuffer)(uint32_t, uint32_t);
static uint64_t g_frames, g_last_shot_ns, g_t0;
uint64_t w64_frame_count(void) { return g_frames; }

static void capture(SDL_Window *w, const char *path)
{
    static PFN_glReadPixels rp;
    static PFN_glGetIntegerv gi;
    static PFN_glBindFramebuffer bf;
    if (!rp) { rp = (PFN_glReadPixels)gl_host_proc("glReadPixels"); gi = (PFN_glGetIntegerv)gl_host_proc("glGetIntegerv"); bf = (PFN_glBindFramebuffer)gl_host_proc("glBindFramebuffer"); }
    int pw = 0, ph = 0;
    SDL_GetWindowSizeInPixels(w, &pw, &ph);
    if (pw <= 0 || ph <= 0) return;
    int32_t fbo = 0, pack = 0;
    gi(0x8CAA /* GL_READ_FRAMEBUFFER_BINDING */, &fbo);
    gi(0x88ED /* GL_PIXEL_PACK_BUFFER_BINDING */, &pack);
    bf(0x8CA8 /* GL_READ_FRAMEBUFFER */, 0);
    uint8_t *px = malloc((size_t)pw * ph * 4);
    rp(0, 0, pw, ph, 0x1908 /* GL_RGBA */, 0x1401, px);
    bf(0x8CA8, (uint32_t)fbo);
    FILE *f = fopen(path, "wb");
    if (f) {
        fprintf(f, "P6\n%d %d\n255\n", pw, ph);
        uint8_t *row = malloc((size_t)pw * 3);
        for (int y = ph - 1; y >= 0; y--) {
            for (int x = 0; x < pw; x++) memcpy(row + 3 * x, px + 4 * ((size_t)y * pw + x), 3);
            fwrite(row, 3, (size_t)pw, f);
        }
        free(row);
        fclose(f);
    }
    free(px);
}

/* ------------------------------------------------------------------ brightness trace */
/* The player reports the picture slowly getting brighter and darker, in game. Nothing the
 * guest asks for touches exposure, so the first question is whether the pulse lives in the
 * frame the game produced or below us (compositor / panel). Cheap answer: read three 24x14
 * patches off the back buffer a few times a second and keep the luma in a ring; the manual
 * dump prints it as a series, so the period and the amplitude are readable without another
 * round of guessing. Fixed rects, a few thousand pixels per second. */
#define LUM_N 256
static uint8_t  g_lum[LUM_N];
static uint32_t g_lum_ms[LUM_N];
static uint32_t g_lum_i, g_lum_cnt;
/* 三个取样点各自的最新值：中间那条取样带落在游戏画面上，上下两条落在 UI 上。
 * 「场景黑屏但 UI 正常」和「整屏都黑」是两种完全不同的病，分开放才能一眼分开。 */
static uint8_t g_lum_patch[3];
/* 「水又变紫了」到底紫成什么样：同一块取样带顺手记下平均 RGB 和「洋红家族」像素占比。
 * 判据和 shader 里 v2 的比率判据一致（min(r,b)>.35*255 且 g<min(r,b)/2），所以：
 *   占比高 → 屏幕上的紫就是洋红占位色，只是 shader 没认出来（判据问题）；
 *   占比 0  → 紫不是洋红家族，来自别处（反射贴图 / 水面贴图 / 色彩变换）。
 * 有这一行就不用再靠"看起来像"来猜。开销：每 16 帧 1008 个像素。 */
static uint8_t g_rgb[3][3];
static uint8_t g_mag[3];
/* 收尾那次 readback 往往是黑的（Surface 已经在拆），只看「最新值」会把
 * 整局都读成 0%。所以另外记「这一局最紫的那一帧」：峰值占比和当时的平均色。 */
static uint8_t g_mag_peak[3], g_rgb_peak[3][3];
static uint32_t g_mag_hits, g_lum_frames;   /* 中间取样带洋红占比 >= 4% 的帧数 / 总帧数 */

typedef void (*PFN_rp_h)(int32_t, int32_t, int32_t, int32_t, uint32_t, uint32_t, void *);
typedef void (*PFN_gi_h)(uint32_t, int32_t *);
typedef void (*PFN_bf_h)(uint32_t, uint32_t);

static void lum_sample(SDL_Window *w, uint64_t now)
{
    static PFN_rp_h rp; static PFN_gi_h gi; static PFN_bf_h bf; static int dead;
    if (dead) return;
    /* 0.4.57：亮度/洋红探针默认关闭（只有 W64_LUM=1 才采）。它是 glReadPixels 回读，
     * Android 上会强制等 GPU 把当前帧画完（每 16 帧一次的管线同步），复杂场景本来
     * 帧时间就紧，这一下就是周期性卡顿。要查「画面忽明忽暗/发紫」时再打开。 */
    {
        static int on = -1;
        if (on < 0) { const char *e = getenv("W64_LUM"); on = (e && e[0] == '1') ? 1 : 0; }
        if (!on) return;
    }
    if (!rp) {
        rp = (PFN_rp_h)gl_host_proc("glReadPixels");
        gi = (PFN_gi_h)gl_host_proc("glGetIntegerv");
        bf = (PFN_bf_h)gl_host_proc("glBindFramebuffer");
        if (!rp) { dead = 1; return; }
    }
    int pw = 0, ph = 0;
    SDL_GetWindowSizeInPixels(w, &pw, &ph);
    if (pw < 96 || ph < 96) return;
    /* read off the default framebuffer even if the game left one bound */
    int32_t rf = 0;
    if (bf) { if (gi) gi(0x8CAA /* READ_FRAMEBUFFER_BINDING */, &rf); bf(0x8CA8 /* READ_FRAMEBUFFER */, 0); }
    const int RW = 24, RH = 14;
    static uint8_t px[24 * 14 * 4];
    static const float fy[3] = { 0.50f, 0.22f, 0.78f };
    int sum = 0;
    for (int k = 0; k < 3; k++) {
        int x = pw / 2 - RW / 2;
        int y = (int)((float)ph * fy[k]) - RH / 2;
        if (x < 0) x = 0;
        if (y < 0) y = 0;
        if (y > ph - RH) y = ph - RH;
        rp(x, y, RW, RH, 0x1908 /* RGBA */, 0x1401 /* UNSIGNED_BYTE */, px);
        int acc = 0, rs = 0, gs = 0, bs = 0, mg = 0;
        for (int i = 0; i < RW * RH; i++) {
            int cr = px[4 * i], cg = px[4 * i + 1], cb = px[4 * i + 2];
            acc += (cr * 54 + cg * 183 + cb * 19) >> 8;
            rs += cr; gs += cg; bs += cb;
            int m = cr < cb ? cr : cb;
            if (m > 89 && cg < m / 2) mg++;
        }
        int here = acc / (RW * RH);
        g_lum_patch[k] = (uint8_t)here;
        sum += here;
        g_rgb[k][0] = (uint8_t)(rs / (RW * RH));
        g_rgb[k][1] = (uint8_t)(gs / (RW * RH));
        g_rgb[k][2] = (uint8_t)(bs / (RW * RH));
        g_mag[k] = (uint8_t)(mg * 100 / (RW * RH));
        if (g_mag[k] > g_mag_peak[k]) {
            g_mag_peak[k] = g_mag[k];
            g_rgb_peak[k][0] = g_rgb[k][0];
            g_rgb_peak[k][1] = g_rgb[k][1];
            g_rgb_peak[k][2] = g_rgb[k][2];
        }
    }
    g_lum_frames++;
    if (g_mag[0] >= 4) g_mag_hits++;
    if (bf) bf(0x8CA8, (uint32_t)rf);
    g_lum[g_lum_i] = (uint8_t)(sum / 3);
    g_lum_ms[g_lum_i] = (uint32_t)(now / 1000000ull);
    g_lum_i = (g_lum_i + 1) % LUM_N;
    if (g_lum_cnt < LUM_N) g_lum_cnt++;
}

/* ------------------------------------------------------------------ fill the screen */
/* 画面铺满（拉伸全屏）。游戏在宽屏上自己按 16:9 出图，两侧留黑：它交给显卡的是一块
 * 「居中、比表面小」的视口，而 NDC → 像素的映射完全由这块视口决定 —— 所以把视口改成
 * 整块表面，画面就被横向拉满，黑边直接消失（代价是横向拉伸约 25%，2D 卡通画风能接受，
 * 而且随时能在启动器里关掉）。
 *
 * 只在同时满足下面三条时才改：
 *   ① 视口真的比表面小（本来就有黑边）；满幅视口原样放过；
 *   ② 至少一侧有真实边距（x 或 y > 0）—— FBO 里 x=y=0 的满幅视口绝不能被放大，
 *      否则渲染到纹理的那几趟会被写错；
 *   ③ 开关打开（W64_FILL_SCREEN=1，启动器「画面铺满」）。
 * 每种几何只在日志里留一行 [vp]，装上去一眼就能看到游戏给的到底是哪块矩形。 */
static SDL_Window *g_swap_win;
/* 上一次被拉满的视口（游戏坐标系），用来把紧接着设置的 scissor 一起换算到表面上。
 * 2D 引擎裁剪区都在同一套像素坐标里，视口放大多少倍，裁剪区就该放大多少倍。 */
static int32_t g_vp_game[4];     /* 游戏给的 x,y,w,h */
static int    g_vp_on;
/* 「这一局到底拉满了几帧」——铺满没效果时，光看首帧日志不够：万一游戏只在开场
 * 调一次居中视口、后面全是满幅，就会一条 stretched 都没有。这个计数是硬证据。 */
static uint32_t g_vp_frames;
static int32_t g_vp_last_from[4], g_vp_last_to[2];

void w64_gl_note_window(void *win) { g_swap_win = (SDL_Window *)win; }
void w64_gl_forget_window(void *win) { if (g_swap_win == (SDL_Window *)win) g_swap_win = NULL; }

/* 当前绘制目标是默认帧缓冲（0）吗？只有画到屏幕上时才该改视口：渲染到纹理那几趟
 * （FBO != 0）的视口是给那张纹理定的，改了就会写错。用 FBO 绑定判断，取代原来
 * 「x 或 y 必须 > 0」的猜测 —— 那条既不够（满幅 FBO 视口会被误伤）也不必要
 * （左右黑边时 y 本来就是 0）。 */
static int draw_fb_is_default(void)
{
    static PFN_gi_h gi;
    if (!gi) { gi = (PFN_gi_h)gl_host_proc("glGetIntegerv"); if (!gi) return 1; }
    int32_t fb = 0;
    gi(0x8CA6 /* GL_DRAW_FRAMEBUFFER_BINDING */, &fb);
    return fb == 0;
}

/* 画面最左/最右是不是黑的 —— 判断黑边到底在 buffer 里面（游戏自己画的）还是
 * 外面（合成器按比例留的）。只读中线那一行两端各 32 像素，一局跑两次。 */
static void edge_probe(SDL_Window *w, const char *tag)
{
    static PFN_rp_h rp; static PFN_gi_h gi; static PFN_bf_h bf;
    if (!rp) {
        rp = (PFN_rp_h)gl_host_proc("glReadPixels");
        gi = (PFN_gi_h)gl_host_proc("glGetIntegerv");
        bf = (PFN_bf_h)gl_host_proc("glBindFramebuffer");
        if (!rp) return;
    }
    int pw = 0, ph = 0;
    SDL_GetWindowSizeInPixels(w, &pw, &ph);
    if (pw < 128 || ph < 128) return;
    if (bf && gi) { bf(0x8CA8 /* READ_FRAMEBUFFER */, 0); }
    static uint8_t px[32 * 4];
    const int N = 32, y = ph / 2;
    int lblack = 0, rblack = 0, lv = -1, rv = -1;
    rp(0, y, N, 1, 0x1908, 0x1401, px);
    for (int i = 0; i < N; i++) {
        int m = px[i * 4] > px[i * 4 + 1] ? px[i * 4] : px[i * 4 + 1];
        if (px[i * 4 + 2] > m) m = px[i * 4 + 2];
        if (i == 0) lv = m;
        if (m <= 8) lblack++; else break;
    }
    rp(pw - N, y, N, 1, 0x1908, 0x1401, px);
    for (int i = N - 1; i >= 0; i--) {
        int m = px[i * 4] > px[i * 4 + 1] ? px[i * 4] : px[i * 4 + 1];
        if (px[i * 4 + 2] > m) m = px[i * 4 + 2];
        if (i == N - 1) rv = m;
        if (m <= 8) rblack++; else break;
    }
    const char *disp = getenv("W64_DISPLAY");
    w64_log("[edge] %s | buffer %dx%d | display %s | mid row: %d black px from left (first px val %d), "
            "%d black px from right (val %d)%s",
            tag, pw, ph, disp ? disp : "?", lblack, lv, rblack, rv,
            (lblack >= N && rblack >= N) ? " -> whole edge dark, letterbox lives INSIDE the buffer" : "");
}

int w64_gl_stretch_viewport(int32_t *x, int32_t *y, int32_t *w, int32_t *h)
{
    /* 每次现读环境变量，绝不缓存「关」：这个开关是 Java 层 setenv 的，而游戏线程
     * 可能已经在 super.onCreate 里跑起来了。0.4.8 就是把它缓存成 static，
     * 首帧读到 NULL 之后永远按关处理 —— 玩家那边「开了没效果」就是这个。 */
    const char *e = getenv("W64_FILL_SCREEN");
    /* 0.4.20：默认**关**。0.4.13~0.4.19 这里写的是「变量缺失按开处理」，本意是防
     * 「开了没效果」，代价却是另一头更糟：只要 Java 那边 setenv 没走到（或玩家 pref
     * 里残留着上一版打开的 true），native 就会单方面把画面放大裁上下，日志里还写着
     * "fill on (env missing)"，装上新包照样被裁。铺满实验已整体作废，现在只有显式
     * 写 "1" 才动画面，缺变量一律按关。 */
    const int on = (e && e[0] == '1');
    g_vp_on = 0;
    int W = 0, H = 0;
    if (!g_swap_win || !SDL_GetWindowSizeInPixels(g_swap_win, &W, &H) || W < 64 || H < 64) return 0;
    const int gx = *x, gy = *y, gw = *w, gh = *h;
    const int fb0 = draw_fb_is_default();
    /* 首帧无条件留一行：黑边在视口层还是在 buffer 里，看这一行就分得开。 */
    static int first = 1;
    if (first) {
        first = 0;
        w64_log("[vp] first glViewport | surface %dx%d | game viewport %dx%d at %d,%d | fill %s%s | draw fb %d%s",
                W, H, gw, gh, gx, gy, on ? "on" : "off", (!e && on) ? " (env missing)" : "", fb0,
                (gw >= W && gh >= H) ? " (viewport already full)" : "");
    }
    if (gw < W || gh < H) {                       /* 有黑边：每种几何记一行，不刷屏 */
        static char seen[8][72];
        static int n;
        char key[72];
        snprintf(key, sizeof key, "%dx%d@%d,%d/%dx%d%s%s", gw, gh, gx, gy, W, H,
                 on ? "" : " off", fb0 ? "" : " fbo");
        int dup = 0;
        for (int i = 0; i < n; i++) if (!strcmp(seen[i], key)) { dup = 1; break; }
        if (!dup) {
            if (n < 8) snprintf(seen[n++], sizeof seen[0], "%s", key);
            w64_log("[vp] surface %dx%d | game viewport %dx%d at %d,%d -> %s", W, H, gw, gh, gx, gy,
                    !on ? "kept (fill off)" : (!fb0 ? "kept (rendering to FBO)" : "stretched to full"));
        }
    }
    if (!on || !fb0) return 0;
    if (gw >= W && gh >= H) return 0;
    if (gw <= 0 || gh <= 0) return 0;
    g_vp_game[0] = gx; g_vp_game[1] = gy; g_vp_game[2] = gw; g_vp_game[3] = gh;
    g_vp_on = 1;
    g_vp_frames++;
    g_vp_last_from[0] = gw; g_vp_last_from[1] = gh; g_vp_last_from[2] = gx; g_vp_last_from[3] = gy;
    g_vp_last_to[0] = W;    g_vp_last_to[1] = H;
    *x = 0; *y = 0; *w = W; *h = H;
    return 1;
}

/* 视口拉满之后，同一坐标系里的 scissor 也要按同一比例放大，否则画面会被裁回原来的小框。
 * 只在本帧刚拉满过视口时生效，别的用途（渲染到纹理）不受影响。 */
int w64_gl_stretch_scissor(int32_t *x, int32_t *y, int32_t *w, int32_t *h)
{
    /* 首帧留一行：「视口满幅、黑边还在」这种情形多半是裁剪区在管，有这行才能判断。 */
    static int first = 1;
    if (first) {
        first = 0;
        int sw = 0, sh = 0;
        if (g_swap_win) SDL_GetWindowSizeInPixels(g_swap_win, &sw, &sh);
        w64_log("[vp] first glScissor | surface %dx%d | game scissor %dx%d at %d,%d | viewport pulled %s",
                sw, sh, *w, *h, *x, *y, g_vp_on ? "yes" : "no");
    }
    if (!g_vp_on) return 0;
    int W = 0, H = 0;
    if (!g_swap_win || !SDL_GetWindowSizeInPixels(g_swap_win, &W, &H) || W < 64 || H < 64) return 0;
    const int gx = g_vp_game[0], gy = g_vp_game[1], gw = g_vp_game[2], gh = g_vp_game[3];
    if (gw <= 0 || gh <= 0) return 0;
    /* 已经在整块表面上：不换算，免得多走一遍取整 */
    if (*x <= 0 && *y <= 0 && *w >= W && *h >= H) return 0;
    int64_t nx = (int64_t)(*x - gx) * W / gw;
    int64_t ny = (int64_t)(*y - gy) * H / gh;
    int64_t nw = (int64_t)(*w) * W / gw;
    int64_t nh = (int64_t)(*h) * H / gh;
    if (nx < 0) { nw += nx; nx = 0; }
    if (ny < 0) { nh += ny; ny = 0; }
    if (nx + nw > W) nw = W - nx;
    if (ny + nh > H) nh = H - ny;
    if (nw < 0 || nh < 0) return 0;
    *x = (int32_t)nx; *y = (int32_t)ny; *w = (int32_t)nw; *h = (int32_t)nh;
    return 1;
}

void w64_lum_report(void);
void w64_lum_report(void)
{
    if (g_lum_cnt < 16) { w64_log("[lum] %u samples so far (need 16)", g_lum_cnt); return; }
    int v[LUM_N], tm[LUM_N], n = (int)g_lum_cnt;
    for (int i = 0; i < n; i++) {
        uint32_t k = (g_lum_i + LUM_N - (uint32_t)n + (uint32_t)i) % LUM_N;
        v[i] = g_lum[k];
        tm[i] = (int32_t)g_lum_ms[k];
    }
    int lo = 255, hi = 0, sum = 0, flips = 0, jump = 0;
    for (int i = 0; i < n; i++) {
        if (v[i] < lo) lo = v[i];
        if (v[i] > hi) hi = v[i];
        sum += v[i];
        if (i) {
            int d = v[i] - v[i - 1];
            jump += d < 0 ? -d : d;
            if (d >= 5 || d <= -5) flips++;
        }
    }
    int span = tm[n - 1] - tm[0];
    w64_log("[lum] %d patches every 16 frames: span %.1fs mean %d min %d max %d swing %d, "
            "steps >= 5: %d (avg every %.0f ms), mean |step| %.1f",
            n, span / 1000.0, sum / n, lo, hi, hi - lo, flips,
            flips ? (double)span / flips : 0.0, (double)jump / (n - 1));
    w64_log("[lum] last sample: scene(centre y50%%) %d | upper(y22%%) %d | lower(y78%%) %d",
            g_lum_patch[0], g_lum_patch[1], g_lum_patch[2]);
    w64_log("[mag] magenta-ish share | mean rgb -- scene %d%% (%d,%d,%d) | upper %d%% (%d,%d,%d) | lower %d%% (%d,%d,%d)",
            g_mag[0], g_rgb[0][0], g_rgb[0][1], g_rgb[0][2],
            g_mag[1], g_rgb[1][0], g_rgb[1][1], g_rgb[1][2],
            g_mag[2], g_rgb[2][0], g_rgb[2][1], g_rgb[2][2]);
    w64_log("[mag] peak of this run      -- scene %d%% (%d,%d,%d) | upper %d%% (%d,%d,%d) | lower %d%% (%d,%d,%d); "
            "scene >= 4%% in %u of %u samples",
            g_mag_peak[0], g_rgb_peak[0][0], g_rgb_peak[0][1], g_rgb_peak[0][2],
            g_mag_peak[1], g_rgb_peak[1][0], g_rgb_peak[1][1], g_rgb_peak[1][2],
            g_mag_peak[2], g_rgb_peak[2][0], g_rgb_peak[2][1], g_rgb_peak[2][2],
            g_mag_hits, g_lum_frames);
    /* 铺满到底有没有执行：有计数才叫证据。fill on 却计数为 0，说明游戏一直在给满幅视口
     * （黑边不是视口造成的），或者 FBO 判据把它挡了。 */
    {
        const char *fe = getenv("W64_FILL_SCREEN");
        if (g_vp_frames)
            w64_log("[vp] this run: viewport stretched on %u frames | last: game %dx%d at %d,%d -> surface %dx%d",
                    g_vp_frames, g_vp_last_from[0], g_vp_last_from[1], g_vp_last_from[2], g_vp_last_from[3],
                    g_vp_last_to[0], g_vp_last_to[1]);
        else
            w64_log("[vp] this run: viewport stretched on 0 frames (fill %s) -> letterbox is NOT from glViewport",
                    (fe && fe[0] == '1') ? "on" : "off");
    }
    w64_log("[lum] oldest -> newest, 2-digit hex (00 = black, ff = white):");
    char line[LUM_N * 2 + 16];
    for (int i = 0; i < n; i += 64) {
        int o = 0;
        for (int j = i; j < i + 64 && j < n; j++) o += snprintf(line + o, sizeof line - (size_t)o, "%02x", v[j]);
        w64_log("[lum]  %s", line);
    }
}

/* ------------------------------------------------------------------ frame pacing */
/* Nothing in the lifted game ever blocks: with no vsync it presents as fast as the
 * interpreter can finish a frame, which on a phone means 100-120 fps of interpreted x86 -
 * both big cores pinned and a hot back for a picture the game only needs 60 of (sdl_bridge
 * reports the display as 60 Hz, so the game's own update rate is 60). Sleeping out the rest
 * of a 60 Hz slot halves the work and the heat without touching how the game plays.
 * W64_FPS overrides: 0 = unlimited (old behaviour), otherwise any rate >= 20. */
static void frame_pace(uint64_t now)
{
    static uint64_t next, period;
    static int init;
    if (!init) {
        init = 1;
        const char *e = getenv("W64_FPS");
        int f = e ? atoi(e) : 60;
        if (f < 20) f = 0;                       /* 0 = W64_FPS=0, unset means 60 */
        period = f ? 1000000000ull / (uint64_t)f : 0;
        w64_log("[pace] present rate %d Hz%s", f, f ? "" : " (unlimited)");
    }
    if (!period) return;
    if (!next) { next = now + period; return; }
    if (now + period / 2 < next) {               /* more than half a slot to spare */
        SDL_DelayNS(next - now);
    }
    next += period;
    if (now > next + 2 * period) next = now + period;   /* fell behind: resync, do not burst */
}

void w64_input_tick(SDL_Window *w, uint64_t frame, double secs);   /* host input script */
void w64_texbuf_tick(void);   /* gl_es.c: per-frame retry for buffer textures Mali refused */
void w64_fill_tick(SDL_Window *w);   /* adaptive fill, defined at the end of this file */
void w64_console_pump(CPU *c);       /* console_bridge.c: run a queued debug-console command (0.4.44) */
void w64_ach_tick(CPU *c);           /* steam.c: prune stale entries from the game's unlock table (0.4.54) */
static void SDL_GL_SwapWindow_(CPU *c)
{
    SDL_Window *w = AP(0);
    w64_console_pump(c);                         /* 调试控制台：游戏线程每帧跑一条排队命令（0.4.44） */
    w64_ach_tick(c);                             /* 成就表对账：初始化后老成就再达成也能弹窗（0.4.54） */
    w64_wide_stage_tick();                       /* 宽屏舞台：清掉 16:9 锁定（0.4.32） */
    uint64_t now = w64_now_ns();
    w64_gl_note_window(w);                       /* 画面铺满要用它量表面尺寸 */
    if (!g_t0) g_t0 = now;
    g_frames++;
    w64_texbuf_tick();
    if (w64_glcheck && g_glcheck_frames && g_frames >= g_glcheck_frames) {
        w64_glcheck = 0;
        w64_log("[gl-err] per-call checking off at frame %llu", (unsigned long long)g_frames);
    }
    const char *dir = getenv("W64_SHOT_DIR");
    if (dir) {
        double every = getenv("W64_SHOT_EVERY") ? atof(getenv("W64_SHOT_EVERY")) : 5.0;
        if (!g_last_shot_ns || (double)(now - g_last_shot_ns) / 1e9 >= every) {
            char p[1024];
            snprintf(p, sizeof p, "%s/f%06llu_%05.1fs.ppm", dir, (unsigned long long)g_frames, (double)(now - g_t0) / 1e9);
            mkdir(dir, 0777);
            capture(w, p);
            g_last_shot_ns = now;
            w64_log("[shot] %s", p);
        }
    }
    /* on-demand capture: create $W64_SHOT_DIR/req, get $W64_SHOT_DIR/req.ppm */
    if (dir && (g_frames % 10) == 0) {
        char rq[1024], out[1024];
        snprintf(rq, sizeof rq, "%s/req", dir);
        if (access(rq, F_OK) == 0) {
            snprintf(out, sizeof out, "%s/req.ppm.tmp", dir);
            capture(w, out);
            char fin[1024];
            snprintf(fin, sizeof fin, "%s/req.ppm", dir);
            rename(out, fin);
            unlink(rq);
        }
    }
    static uint64_t fps_t, fps_n;
    /* 0.4.57 帧时间拆分：work = 上一帧 swap+休眠结束到这一帧进 swap（游戏逻辑+渲染命令，
     * 单线程 x86 重编译代码），swap = SDL_GL_SwapWindow 阻塞时间（GPU/驱动/缓冲队列）。
     * 两数一比就知道复杂场景是 CPU 慢还是 GPU 慢，不用再猜。 */
    static uint64_t last_work_end, work_acc, swap_acc, swap_n;
    if (last_work_end) { work_acc += now - last_work_end; swap_n++; }
    fps_n++;
    if (!fps_t) fps_t = now;
    if (now - fps_t >= 5000000000ull) {
        double f = fps_n * 1e9 / (double)(now - fps_t);
        w64_log("[fps] %.1f (frame %llu) work %.1f ms swap %.1f ms", f,
                (unsigned long long)g_frames,
                swap_n ? (double)work_acc / (double)swap_n / 1e6 : 0.0,
                swap_n ? (double)swap_acc / (double)swap_n / 1e6 : 0.0);
        w64_prof_hint(f);                 /* 掉到 25 fps 以下时自动采一次样本 */
        fps_t = now; fps_n = 0; work_acc = 0; swap_acc = 0; swap_n = 0;
    }
    { void w64_slotstat_report(uint64_t); static uint64_t f0; if (g_frames - f0 >= 300) { w64_slotstat_report(g_frames - f0); f0 = g_frames; } }
    { void w64_apply_render_size(SDL_Window *); if ((g_frames % 60) == 1) w64_apply_render_size(w); }
    if ((g_frames % 16) == 4) lum_sample(w, now);   /* brightness trace, see w64_lum_report */
    /* 两次边缘采样：黑边在 buffer 外面还是里面，看这两行就够了 */
    if (g_frames == 30 || g_frames == 300) edge_probe(w, g_frames == 30 ? "frame 30" : "frame 300");
    w64_fill_tick(w);                               /* 自适应铺满：见文件末尾 */
    w64_input_tick(w, g_frames, (double)(now - g_t0) / 1e9);
    { uint64_t sw0 = w64_now_ns(); bool ok = SDL_GL_SwapWindow(w); swap_acc += w64_now_ns() - sw0;
      frame_pace(w64_now_ns()); last_work_end = w64_now_ns(); RET(ok); }
}

/* ------------------------------------------------------------------ opengl32 imports */
static const char *g_gl11[] = {
    "glDisable", "glCopyTexSubImage2D", "glGetIntegerv", "glStencilMask", "glClearColor", "glClear", "glLineWidth",
    "glPointSize", "glTexParameteri", "glBindTexture", "glDeleteTextures", "glEnable", "glPixelStorei", "glTexImage2D",
    "glViewport", "glBlendFunc", "glDrawArrays", "glPolygonMode", "glColorMask", "glDepthMask", "glStencilFunc",
    "glStencilOp", "glScissor", "glGenTextures", NULL
};
static w64_export_t g_gl_exports[64];

static const w64_export_t gl_manual[] = {
    { "OPENGL32.dll", "wglGetProcAddress", wglGetProcAddress_ },
    { "OPENGL32.dll", "wglGetCurrentDC", wglGetCurrentDC_ },
    { "OPENGL32.dll", "glGetString", glGetString_ },
    { "OPENGL32.dll", "glGetStringi", glGetStringi_ },
    { "OPENGL32.dll", "glShaderSource", glShaderSource_ },
    { "OPENGL32.dll", "glDebugMessageCallback", glDebugMessageCallback_ },
    { "OPENGL32.dll", "glDebugMessageCallbackARB", glDebugMessageCallback_ },
    { "OPENGL32.dll", "glDebugMessageCallbackKHR", glDebugMessageCallback_ },
    { "w64sdl.dll", "SDL_GL_SwapWindow", SDL_GL_SwapWindow_ },
    { 0 }
};



__attribute__((constructor)) static void gl_bridge_init(void)
{
    w64_register(gl_manual);
    int k = 0;
    for (int i = 0; g_gl11[i]; i++) {
        w64_fn f = gl_thunk(g_gl11[i]);
        if (f) { g_gl_exports[k].dll = "OPENGL32.dll"; g_gl_exports[k].name = g_gl11[i]; g_gl_exports[k].fn = f; k++; }
    }
    g_gl_exports[k].name = NULL;
    w64_register(g_gl_exports);
}

void w64_gl_on_context(void)
{
    static int once;
    if (once++) return;
    PFN_glGetString p = (PFN_glGetString)gl_host_proc("glGetString");
    if (p) {
        const char *ren = (const char *)p(0x1F01);
        w64_log("[gl] context: %s | %s | %s | GLSL %s", p(0x1F00), ren, p(0x1F02), p(0x8B8C));
        /* Mali reports success for calls it then fails to honour, so on Mali (and only there)
         * every imported GL call is error-checked for the first few frames: the log then names
         * the call that breaks instead of another round of "still blank". */
        if (ren && strstr(ren, "Mali")) {
            const char *n = getenv("W64_GLCHECK");
            g_glcheck_frames = n ? (uint64_t)atoi(n) : 1200;
            if (g_glcheck_frames) {
                w64_glcheck = 1;
                w64_log("[gl-err] per-call checking on for the first %llu frames", (unsigned long long)g_glcheck_frames);
            }
        }
    }
}

/* =============================================== adaptive fill (swap-time draw) ==== */
/* 把「居中 16:9 的内容矩形」拉伸到整块 buffer，再由合成器 1:1 上屏。
 * 内容矩形从实测得来（`[fill] bars` 在这台机器上量到 l192 r192 t0 b0 in 1920x864，
 * 跟解析式算的 192,0 1536x864 完全一致），所以直接算，不数像素。
 *
 * 0.4.16 的两条教训（都写进代码了）：
 *   ① 抓帧可能全线失败 —— copyTexImage 报 0x502、FBO blit 报 0x501；
 *   ② 抓不到内容时**绝不能画** —— 0.4.16 用空纹理画满屏，玩家进了游戏有声音却黑屏。
 * 所以抓帧分三级（A 逐格式 copy / B FBO blit / C glReadPixels），
 * 每一级都必须**验证纹理里真有内容**才允许开画；验证不过就一直留黑边：
 * 宁可没效果，也不能再黑屏。 */

typedef uint32_t (*PFN_fd_u_v)(void);
typedef uint32_t (*PFN_fd_u_u)(uint32_t);
typedef void     (*PFN_fd_v_u)(uint32_t);
typedef void     (*PFN_fd_v_uu)(uint32_t, uint32_t);
typedef void     (*PFN_fd_v_uus)(uint32_t, uint32_t, const char *);
typedef void     (*PFN_fd_src)(uint32_t, int32_t, const char *const *, const int32_t *);
typedef void     (*PFN_fd_v_uip)(uint32_t, int32_t, int32_t *);
typedef void     (*PFN_fd_v_uil)(uint32_t, int32_t, int32_t *, char *);
typedef int32_t  (*PFN_fd_i_us)(uint32_t, const char *);
typedef void     (*PFN_fd_v_ii)(int32_t, int32_t);
typedef void     (*PFN_fd_gen)(int32_t, uint32_t *);
typedef void     (*PFN_fd_v_buf)(uint32_t, int32_t, const void *, uint32_t);
typedef void     (*PFN_fd_v_ptr)(uint32_t, int32_t, uint32_t, uint8_t, int32_t, const void *);
typedef void     (*PFN_fd_v_draw)(uint32_t, int32_t, int32_t);
typedef void     (*PFN_fd_v_copy)(uint32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t);
typedef void     (*PFN_fd_copyimg)(uint32_t, int32_t, uint32_t, int32_t, int32_t, int32_t, int32_t, int32_t);
typedef void     (*PFN_fd_texpar)(uint32_t, uint32_t, int32_t);
typedef void     (*PFN_fd_blit)(int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t,
                                uint32_t, uint32_t);
typedef void     (*PFN_fd_fbtex)(uint32_t, uint32_t, uint32_t, uint32_t, int32_t);
typedef uint32_t (*PFN_fd_check)(uint32_t);
typedef void     (*PFN_fd_readpx)(int32_t, int32_t, int32_t, int32_t, uint32_t, uint32_t, void *);
typedef void     (*PFN_fd_4i)(int32_t, int32_t, int32_t, int32_t);
typedef void     (*PFN_fd_bindfb)(uint32_t, uint32_t);
typedef void     (*PFN_fd_bindtex)(uint32_t, uint32_t);
typedef void     (*PFN_fd_tex2d)(uint32_t, int32_t, int32_t, int32_t, int32_t, int32_t, uint32_t, uint32_t, const void *);
typedef uint8_t  (*PFN_fd_isen)(uint32_t);
typedef void     (*PFN_fd_switch)(uint32_t);
typedef void     (*PFN_fd_gi)(uint32_t, int32_t *);
typedef void     (*PFN_fd_mask)(uint8_t, uint8_t, uint8_t, uint8_t);

static const char *const FILL_VS =
    "attribute vec2 aP;attribute vec2 aT;varying vec2 vT;"
    "void main(){vT=aT;gl_Position=vec4(aP,0.0,1.0);}";
static const char *const FILL_FS =
    "precision mediump float;varying vec2 vT;uniform sampler2D uT;"
    "void main(){gl_FragColor=texture2D(uT,vT);}";

/* 抓帧候选格式：表面可能是 RGB8 / RGB565 / RGBA4 / RGB10_A2 …… 逐个试，
 * 哪个 copyTexImage2D 不报错就用哪个（ES3 要求纹理内部格式与帧缓冲同类）。 */
static const uint32_t k_fill_fmts[] = {
    0x8058 /* RGBA8 */, 0x8051 /* RGB8 */, 0x8D62 /* RGB565 */,
    0x8056 /* RGBA4 */, 0x8057 /* RGB5_A1 */, 0x8059 /* RGB10_A2 */
};

static struct {
    int ready, dead;
    PFN_fd_u_v    create_prog;
    PFN_fd_u_u    create_shader;
    PFN_fd_v_u    compile, link, use, bind_vao, enable_attr, del_shader, active_tex;
    PFN_fd_v_uu   attach, bind_buf;
    PFN_fd_v_uus  bind_attr;
    PFN_fd_src    source;
    PFN_fd_v_uip  get_siv, get_piv;
    PFN_fd_v_uil  get_slog, get_plog;
    PFN_fd_i_us   get_loc;
    PFN_fd_v_ii   uniform1i;
    PFN_fd_gen    gen_buf, gen_vao, gen_tex, gen_fb, del_fb, del_buf;
    PFN_fd_v_buf  buffer_data;
    PFN_fd_v_ptr  vtx_ptr;
    PFN_fd_v_draw draw;
    PFN_fd_v_copy copy;
    PFN_fd_copyimg copy_img;
    PFN_fd_texpar tex_param;
    PFN_fd_blit   blit;
    PFN_fd_fbtex  fb_tex;
    PFN_fd_check  check_fb;
    PFN_fd_readpx readpx;
    PFN_fd_4i     viewport;
    PFN_fd_bindfb bind_fb;
    PFN_fd_bindtex bind_tex;
    PFN_fd_tex2d  tex_image, tex_sub;
    PFN_fd_isen   is_enabled;
    PFN_fd_switch enable, disable;
    PFN_fd_gi     get_iv;
    PFN_fd_mask   color_mask;
    uint32_t    (*get_error)(void);
} FD;

static uint32_t g_fill_prog, g_fill_vbo, g_fill_vao, g_fill_tex, g_fill_fbo;
static int32_t  g_fill_loc;
static int      g_fill_tw, g_fill_th;
static int      g_fill_mode;             /* 1 copy | 2 blit | 3 readPixels */
static int      g_fill_fmt;              /* 命中 k_fill_fmts 的下标 + 1，0 未定，-1 全不行 */
static uint32_t g_fill_fmt_id;
static int      g_fill_ready;            /* 验证通过，才允许画 */
static int      g_fill_on;               /* 内容矩形有效 */
static int      g_fill_rect[4];          /* x, y, w, h（GL 左下原点） */
static int      g_fill_note;
static uint32_t g_fill_blits;
static float    g_fill_zoom;             /* 等比放大倍率（1.0 起），由 fill_zoom_scale 算 */

/* 内容矩形：buffer 里「居中的最大 16:9 矩形」。cy 在 20:9 的屏上就是 0，
 * 4:3 平板则是上下留边 —— 两种方向都对，不需要事先知道机型。 */
static void fill_set_rect(int W, int H)
{
    int cw, ch;
    if ((long long)W * 9 >= (long long)H * 16) {          /* 不比 16:9 窄：以高为准 */
        ch = H;
        cw = (int)(((long long)H * 16 + 4) / 9);
    } else {                                              /* 更窄（4:3 平板）：以宽为准 */
        cw = W;
        ch = (int)(((long long)W * 9 + 8) / 16);
    }
    if (cw > W) cw = W;
    if (ch > H) ch = H;
    const int cx = (W - cw) / 2, cy = (H - ch) / 2;
    if (cw >= W && ch >= H) { g_fill_on = 0; return; }     /* 本来就满幅：不用动 */
    if (g_fill_on && g_fill_rect[0] == cx && g_fill_rect[1] == cy &&
        g_fill_rect[2] == cw && g_fill_rect[3] == ch) return;
    g_fill_rect[0] = cx; g_fill_rect[1] = cy; g_fill_rect[2] = cw; g_fill_rect[3] = ch;
    g_fill_on = 1;
    w64_log("[fill] content %dx%d at %d,%d (16:9) in %dx%d -> stretched to full", cw, ch, cx, cy, W, H);
}

/* 等比倍率：不拉伸、只放大，让内容尽量填满 buffer。
 * 20:9 手机 → 横向先满（1.25 倍），上下各裁掉一点；4:3 平板 → 纵向先满。
 * W64_FILL_ZOOM 千分数微调（1000=填满；800=只放大到 8 成，两侧留一点边，裁得少）。 */
static float fill_zoom_scale(int W, int H)
{
    const int cw = g_fill_rect[2], ch = g_fill_rect[3];
    if (cw <= 0 || ch <= 0) return 1.f;
    double s = (double)W / (double)cw;
    const double sv = (double)H / (double)ch;
    if (sv > s) s = sv;
    static int pm = -1;
    if (pm < 0) {
        const char *e = getenv("W64_FILL_ZOOM");
        const int v = e ? atoi(e) : 0;
        pm = (v > 0 && v <= 1000) ? v : 1000;
    }
    s = s * (double)pm / 1000.0;
    if (s < 1.0) s = 1.0;
    return (float)s;
}

static uint32_t fill_shader(uint32_t type, const char *const *src, const char *tag)
{
    uint32_t s = FD.create_shader(type);
    FD.source(s, 1, src, NULL);
    FD.compile(s);
    int32_t ok = 0;
    FD.get_siv(s, 0x8B81 /* COMPILE_STATUS */, &ok);
    if (!ok) {
        char lg[400] = {0};
        FD.get_slog(s, (int32_t)sizeof lg - 1, NULL, lg);
        w64_log("[fill] %s shader failed: %s", tag, lg);
        FD.del_shader(s);
        return 0;
    }
    return s;
}

/* MIN/MAG 都不许带 mipmap：默认的 MIN_FILTER 要 mipmap，纹理不完整 → 采样恒黑。 */
static void fill_texparams(void)
{
    if (!FD.tex_param) return;
    FD.tex_param(0x0DE1, 0x2801 /* MIN_FILTER */, 0x2601 /* LINEAR */);
    FD.tex_param(0x0DE1, 0x2800 /* MAG_FILTER */, 0x2601);
    FD.tex_param(0x0DE1, 0x2802 /* WRAP_S */, 0x812F /* CLAMP_TO_EDGE */);
    FD.tex_param(0x0DE1, 0x2803 /* WRAP_T */, 0x812F);
}

static void fill_drain_err(void)
{
    if (!FD.get_error) return;
    for (int i = 0; i < 8; i++) { if (FD.get_error() == 0) break; }
}

static uint32_t fill_take_err(void)
{
    return FD.get_error ? FD.get_error() : 0;
}

static void fill_load(void)
{
    if (FD.ready) return;
    FD.ready = 1;
    FD.create_prog   = (PFN_fd_u_v)gl_host_proc("glCreateProgram");
    FD.create_shader = (PFN_fd_u_u)gl_host_proc("glCreateShader");
    FD.compile       = (PFN_fd_v_u)gl_host_proc("glCompileShader");
    FD.link          = (PFN_fd_v_u)gl_host_proc("glLinkProgram");
    FD.use           = (PFN_fd_v_u)gl_host_proc("glUseProgram");
    FD.bind_vao      = (PFN_fd_v_u)gl_host_proc("glBindVertexArray");
    FD.enable_attr   = (PFN_fd_v_u)gl_host_proc("glEnableVertexAttribArray");
    FD.del_shader    = (PFN_fd_v_u)gl_host_proc("glDeleteShader");
    FD.active_tex    = (PFN_fd_v_u)gl_host_proc("glActiveTexture");
    FD.attach        = (PFN_fd_v_uu)gl_host_proc("glAttachShader");
    FD.bind_buf      = (PFN_fd_v_uu)gl_host_proc("glBindBuffer");
    FD.bind_attr     = (PFN_fd_v_uus)gl_host_proc("glBindAttribLocation");
    FD.source        = (PFN_fd_src)gl_host_proc("glShaderSource");
    FD.get_siv       = (PFN_fd_v_uip)gl_host_proc("glGetShaderiv");
    FD.get_piv       = (PFN_fd_v_uip)gl_host_proc("glGetProgramiv");
    FD.get_slog      = (PFN_fd_v_uil)gl_host_proc("glGetShaderInfoLog");
    FD.get_plog      = (PFN_fd_v_uil)gl_host_proc("glGetProgramInfoLog");
    FD.get_loc       = (PFN_fd_i_us)gl_host_proc("glGetUniformLocation");
    FD.uniform1i     = (PFN_fd_v_ii)gl_host_proc("glUniform1i");
    FD.gen_buf       = (PFN_fd_gen)gl_host_proc("glGenBuffers");
    FD.gen_vao       = (PFN_fd_gen)gl_host_proc("glGenVertexArrays");
    FD.gen_tex       = (PFN_fd_gen)gl_host_proc("glGenTextures");
    FD.gen_fb        = (PFN_fd_gen)gl_host_proc("glGenFramebuffers");
    FD.del_fb        = (PFN_fd_gen)gl_host_proc("glDeleteFramebuffers");
    FD.del_buf       = (PFN_fd_gen)gl_host_proc("glDeleteBuffers");
    FD.buffer_data   = (PFN_fd_v_buf)gl_host_proc("glBufferData");
    FD.vtx_ptr       = (PFN_fd_v_ptr)gl_host_proc("glVertexAttribPointer");
    FD.draw          = (PFN_fd_v_draw)gl_host_proc("glDrawArrays");
    FD.copy          = (PFN_fd_v_copy)gl_host_proc("glCopyTexSubImage2D");
    FD.copy_img      = (PFN_fd_copyimg)gl_host_proc("glCopyTexImage2D");
    FD.tex_param     = (PFN_fd_texpar)gl_host_proc("glTexParameteri");
    FD.blit          = (PFN_fd_blit)gl_host_proc("glBlitFramebuffer");
    FD.fb_tex        = (PFN_fd_fbtex)gl_host_proc("glFramebufferTexture2D");
    FD.check_fb      = (PFN_fd_check)gl_host_proc("glCheckFramebufferStatus");
    FD.readpx        = (PFN_fd_readpx)gl_host_proc("glReadPixels");
    FD.viewport      = (PFN_fd_4i)gl_host_proc("glViewport");
    FD.bind_fb       = (PFN_fd_bindfb)gl_host_proc("glBindFramebuffer");
    FD.bind_tex      = (PFN_fd_bindtex)gl_host_proc("glBindTexture");
    FD.tex_image     = (PFN_fd_tex2d)gl_host_proc("glTexImage2D");
    FD.tex_sub       = (PFN_fd_tex2d)gl_host_proc("glTexSubImage2D");
    FD.is_enabled    = (PFN_fd_isen)gl_host_proc("glIsEnabled");
    FD.enable        = (PFN_fd_switch)gl_host_proc("glEnable");
    FD.disable       = (PFN_fd_switch)gl_host_proc("glDisable");
    FD.get_iv        = (PFN_fd_gi)gl_host_proc("glGetIntegerv");
    FD.color_mask    = (PFN_fd_mask)gl_host_proc("glColorMask");
    FD.get_error     = (uint32_t (*)(void))gl_host_proc("glGetError");

    if (!FD.create_prog || !FD.create_shader || !FD.compile || !FD.link || !FD.use ||
        !FD.attach || !FD.bind_attr || !FD.source || !FD.get_siv || !FD.get_piv ||
        !FD.get_slog || !FD.get_plog || !FD.get_loc || !FD.uniform1i || !FD.gen_buf ||
        !FD.buffer_data || !FD.vtx_ptr || !FD.enable_attr || !FD.draw || !FD.viewport ||
        !FD.gen_tex || !FD.bind_tex || !FD.tex_image || !FD.bind_fb || !FD.readpx) {
        FD.dead = 1;
        w64_log("[fill] draw path unavailable (missing GL entry point) -> adaptive fill off");
        return;
    }

    uint32_t vs = fill_shader(0x8B31 /* VERTEX_SHADER */, &FILL_VS, "vertex");
    uint32_t fs = vs ? fill_shader(0x8B30 /* FRAGMENT_SHADER */, &FILL_FS, "fragment") : 0;
    if (!vs || !fs) { FD.dead = 1; return; }
    g_fill_prog = FD.create_prog();
    FD.attach(g_fill_prog, vs);
    FD.attach(g_fill_prog, fs);
    FD.bind_attr(g_fill_prog, 0, "aP");
    FD.bind_attr(g_fill_prog, 1, "aT");
    FD.link(g_fill_prog);
    int32_t ok = 0;
    FD.get_piv(g_fill_prog, 0x8B82 /* LINK_STATUS */, &ok);
    if (!ok) {
        char lg[400] = {0};
        FD.get_plog(g_fill_prog, (int32_t)sizeof lg - 1, NULL, lg);
        w64_log("[fill] program link failed: %s", lg);
        FD.dead = 1;
        return;
    }
    FD.del_shader(vs);
    FD.del_shader(fs);
    FD.use(g_fill_prog);
    g_fill_loc = FD.get_loc(g_fill_prog, "uT");
    FD.uniform1i(g_fill_loc, 0);
    FD.use(0);
    FD.gen_buf(1, &g_fill_vbo);
    if (FD.gen_vao && FD.bind_vao) {
        FD.gen_vao(1, &g_fill_vao);
        FD.bind_vao(g_fill_vao);
        FD.bind_vao(0);
    }
    if (!g_fill_prog || !g_fill_vbo) { FD.dead = 1; w64_log("[fill] program/buffer alloc failed"); return; }
    w64_log("[fill] draw path ready (%s)", FD.bind_vao ? "VAO" : "no VAO");
}

/* ---- 抓帧三级 ---- */

/* A：glCopyTexImage2D（内部格式由我们指定，逐个试）→ 之后每帧 glCopyTexSubImage2D */
static int grab_copy(int W, int H)
{
    if (!FD.copy_img) return 0;
    if (!g_fill_tex) FD.gen_tex(1, &g_fill_tex);
    if (!g_fill_tex) return 0;
    FD.active_tex(0x84C0 /* TEXTURE0 */);
    FD.bind_tex(0x0DE1, g_fill_tex);
    FD.bind_fb(0x8CA8 /* READ_FRAMEBUFFER */, 0);
    if (g_fill_tw != W || g_fill_th != H) {
        fill_texparams();
        FD.copy_img(0x0DE1, 0, g_fill_fmt_id, 0, 0, W, H, 0);
        if (fill_take_err()) return 0;
        g_fill_tw = W; g_fill_th = H;
        return 1;
    }
    if (!FD.copy) return 0;
    FD.copy(0x0DE1, 0, 0, 0, 0, 0, W, H);
    if (fill_take_err()) { g_fill_tw = g_fill_th = 0; return 0; }
    return 1;
}

/* B：FBO + glBlitFramebuffer（blit 自带格式转换，比 copy 宽容） */
static int grab_blit(int W, int H)
{
    if (!FD.blit || !FD.fb_tex || !FD.gen_fb) return 0;
    if (!g_fill_tex) FD.gen_tex(1, &g_fill_tex);
    if (!g_fill_fbo) FD.gen_fb(1, &g_fill_fbo);
    if (!g_fill_tex || !g_fill_fbo) return 0;
    if (g_fill_tw != W || g_fill_th != H) {
        FD.bind_tex(0x0DE1, g_fill_tex);
        fill_texparams();
        FD.tex_image(0x0DE1, 0, 0x8058 /* RGBA8 */, W, H, 0, 0x1908, 0x1401, NULL);
        FD.bind_fb(0x8D40, g_fill_fbo);
        FD.fb_tex(0x8D40, 0x8CE0 /* COLOR_ATTACHMENT0 */, 0x0DE1, g_fill_tex, 0);
        uint32_t st = FD.check_fb ? FD.check_fb(0x8D40) : 0x8CD5;
        FD.bind_fb(0x8D40, 0);
        if (st != 0x8CD5 /* COMPLETE */) {
            w64_log("[fill] blit FBO incomplete %#x", st);
            return 0;
        }
        g_fill_tw = W; g_fill_th = H;
    }
    FD.bind_fb(0x8CA9 /* DRAW_FRAMEBUFFER */, g_fill_fbo);
    FD.bind_fb(0x8CA8 /* READ_FRAMEBUFFER */, 0);
    FD.blit(0, 0, W, H, 0, 0, W, H, 0x2600 /* NEAREST */, 0x4000 /* COLOR */);
    FD.bind_fb(0x8D40, 0);
    if (fill_take_err()) return 0;
    return 1;
}

/* C：glReadPixels → glTexSubImage2D。慢（约 5 MB/帧），但这台机器上 readPixels 确定能读
 * （`[edge]` / `[fill] bars` 一直读得到真实像素），是最后一定能出画面的那条路。
 *
 * 0.4.18：改成 **PBO 双缓冲 + 一帧延迟**。0.4.17 是「读进 malloc 的堆内存 → 立刻上传」，
 * glReadPixels 要等 GPU 画完才能把像素交给 CPU，等于每帧一次全同步 —— 进游戏加载被拖成
 * 几十秒、帧率掉到个位数（玩家体感就是「触控层完全坏了 + 加载特别久」）。
 * 现在这一帧只把 buffer 读进 PBO A（GPU 侧 DMA，CPU 不等），同时把上一帧读进 PBO B 的
 * 数据传成纹理 —— 延迟一帧（60fps 下 16ms，看不出来），管线不再停。 */
static uint32_t g_pbo[2];
static int      g_pbo_i, g_pbo_have, g_pbo_bytes, g_pbo_dead;
static uint8_t *g_sync_px;
static int      g_sync_w, g_sync_h;

static void fill_pbo_free(void)
{
    if (g_pbo[0] && FD.del_buf) FD.del_buf(2, g_pbo);
    g_pbo[0] = g_pbo[1] = 0;
    g_pbo_have = 0; g_pbo_i = 0; g_pbo_bytes = 0;
}

static int grab_cpu_pbo(int cw, int ch)
{
    if (g_pbo_dead || !FD.bind_buf || !FD.buffer_data || !FD.gen_buf) return 0;
    const int bytes = cw * ch * 4;
    if (g_pbo_bytes != bytes || !g_pbo[0]) {
        fill_pbo_free();
        FD.gen_buf(2, g_pbo);
        if (!g_pbo[0] || !g_pbo[1]) { g_pbo_dead = 1; w64_log("[fill] glGenBuffers failed -> sync readback"); return 0; }
        for (int i = 0; i < 2; i++) {
            FD.bind_buf(0x88EB /* PIXEL_PACK_BUFFER */, g_pbo[i]);
            FD.buffer_data(0x88EB, bytes, NULL, 0x88E8 /* DYNAMIC_DRAW */);
        }
        FD.bind_buf(0x88EB, 0);
        if (fill_take_err()) { g_pbo_dead = 1; fill_pbo_free(); w64_log("[fill] PBO alloc failed -> sync readback"); return 0; }
        g_pbo_bytes = bytes; g_pbo_have = 0; g_pbo_i = 0; g_fill_tw = g_fill_th = 0;
        w64_log("[fill] async readback: 2 x %d KB PBO (1 frame latency)", bytes / 1024);
    }
    const int rd = g_pbo_i;
    FD.bind_fb(0x8CA8 /* READ_FRAMEBUFFER */, 0);
    FD.bind_buf(0x88EB, g_pbo[rd]);
    FD.readpx(g_fill_rect[0], g_fill_rect[1], cw, ch, 0x1908, 0x1401, NULL);
    FD.bind_buf(0x88EB, 0);
    if (fill_take_err()) { g_pbo_dead = 1; fill_pbo_free(); w64_log("[fill] readback into PBO rejected -> sync readback"); return 0; }
    g_pbo_i ^= 1;
    if (g_pbo_have < 2) { g_pbo_have++; return 0; }        /* 第一帧还没有可用的数据 */
    FD.bind_tex(0x0DE1, g_fill_tex);
    fill_texparams();
    if (g_fill_tw != cw || g_fill_th != ch) {
        FD.tex_image(0x0DE1, 0, 0x8058 /* RGBA8 */, cw, ch, 0, 0x1908, 0x1401, NULL);
        g_fill_tw = cw; g_fill_th = ch;
    }
    int32_t prev_unpack = 0;
    if (FD.get_iv) FD.get_iv(0x88EF /* PIXEL_UNPACK_BUFFER_BINDING */, &prev_unpack);
    FD.bind_buf(0x88EC /* PIXEL_UNPACK_BUFFER */, g_pbo[g_pbo_i]);
    FD.tex_sub(0x0DE1, 0, 0, 0, cw, ch, 0x1908, 0x1401, NULL);
    FD.bind_buf(0x88EC, (uint32_t)prev_unpack);
    if (fill_take_err()) return 0;
    return 1;
}

/* 老路：同步读进堆内存再上传。只在 PBO 不可用时用（会卡，但一定出画面）。 */
static int grab_cpu_sync(int cw, int ch)
{
    if (!FD.readpx || !FD.tex_sub) return 0;
    if (g_sync_w != cw || g_sync_h != ch || !g_sync_px) {
        free(g_sync_px);
        g_sync_px = (uint8_t *)malloc((size_t)cw * (size_t)ch * 4);
        g_sync_w = g_sync_px ? cw : 0;
        g_sync_h = g_sync_px ? ch : 0;
        g_fill_tw = g_fill_th = 0;                         /* 纹理按新尺寸重建 */
        if (!g_sync_px) { w64_log("[fill] cpu buffer alloc failed"); return 0; }
    }
    FD.bind_fb(0x8CA8 /* READ_FRAMEBUFFER */, 0);
    FD.readpx(g_fill_rect[0], g_fill_rect[1], cw, ch, 0x1908 /* RGBA */, 0x1401 /* UNSIGNED_BYTE */, g_sync_px);
    if (fill_take_err()) return 0;
    FD.bind_tex(0x0DE1, g_fill_tex);
    fill_texparams();
    if (g_fill_tw != cw || g_fill_th != ch) {
        FD.tex_image(0x0DE1, 0, 0x8058 /* RGBA8 */, cw, ch, 0, 0x1908, 0x1401, NULL);
        g_fill_tw = cw; g_fill_th = ch;
    }
    FD.tex_sub(0x0DE1, 0, 0, 0, cw, ch, 0x1908, 0x1401, g_sync_px);
    if (fill_take_err()) return 0;
    return 1;
}

static int grab_cpu(void)
{
    const int cw = g_fill_rect[2], ch = g_fill_rect[3];
    if (cw < 64 || ch < 64) return 0;
    if (!g_fill_tex) FD.gen_tex(1, &g_fill_tex);
    if (!g_fill_tex) return 0;
    if (!g_pbo_dead) return grab_cpu_pbo(cw, ch);
    return grab_cpu_sync(cw, ch);
}

/* 验证纹理里真有内容：取 3 个点亮的地方，跟默认帧缓冲同点比。
 * 全暗（没信息）算「没验过」，不允许开画 —— 宁可留黑边，也不黑屏。 */
static int fill_verify_tex(int W, int H)
{
    if (!FD.readpx || !FD.fb_tex || !FD.gen_fb) return 0;
    if (!g_fill_fbo) FD.gen_fb(1, &g_fill_fbo);
    if (!g_fill_fbo) return 0;
    FD.bind_fb(0x8D40, g_fill_fbo);
    FD.fb_tex(0x8D40, 0x8CE0 /* COLOR_ATTACHMENT0 */, 0x0DE1, g_fill_tex, 0);
    FD.bind_fb(0x8D40, 0);
    int bright = 0, bad = 0;
    /* 模式 3 的纹理里只有内容（cw x ch），采样点要换算成「纹理坐标 vs 帧缓冲坐标」。 */
    const int texw = (g_fill_mode == 3) ? g_fill_rect[2] : W;
    const int texh = (g_fill_mode == 3) ? g_fill_rect[3] : H;
    const int offx = (g_fill_mode == 3) ? g_fill_rect[0] : 0;
    const int offy = (g_fill_mode == 3) ? g_fill_rect[1] : 0;
    const int xs[3] = { texw / 4, texw / 2, texw * 3 / 4 };
    for (int i = 0; i < 3; i++) {
        uint8_t a[4] = {0, 0, 0, 0}, b[4] = {0, 0, 0, 0};
        FD.bind_fb(0x8D40, g_fill_fbo);
        FD.readpx(xs[i], texh / 2, 1, 1, 0x1908, 0x1401, a);
        FD.bind_fb(0x8D40, 0);
        if (fill_take_err()) return 0;
        FD.readpx(offx + xs[i], offy + texh / 2, 1, 1, 0x1908, 0x1401, b);
        if ((int)b[0] + b[1] + b[2] < 60) continue;        /* 暗点：没有信息 */
        bright++;
        if (abs((int)a[0] - b[0]) + abs((int)a[1] - b[1]) + abs((int)a[2] - b[2]) > 60) bad++;
    }
    w64_log("[fill] verify (%d bright samples): %s", bright,
            !bright ? "all dark, inconclusive" : (bad ? "MISMATCH, texture has no content" : "match"));
    return bright > 0 && bad == 0;
}

/* 选一条能用的抓帧路。成功后把 g_fill_ready 置 1；失败就永远不画（保留黑边）。 */
static int fill_probe(int W, int H)
{
    fill_drain_err();
    if (FD.get_iv) {   /* 多重采样时 copy 一定失败，先报一次 */
        int32_t samples = 0;
        FD.bind_fb(0x8D40, 0);
        FD.get_iv(0x80A9 /* GL_SAMPLES */, &samples);
        if (!g_fill_note) { g_fill_note = 1; w64_log("[fill] default fb samples %d", samples); }
    }
    if (g_fill_fmt == 0) {
        for (int i = 0; i < (int)(sizeof k_fill_fmts / sizeof k_fill_fmts[0]); i++) {
            g_fill_fmt_id = k_fill_fmts[i];
            g_fill_tw = g_fill_th = 0;
            const int ok = grab_copy(W, H);
            w64_log("[fill] probe copy fmt %#x -> %s", g_fill_fmt_id, ok ? "accepted" : "rejected");
            if (ok && fill_verify_tex(W, H)) {
                g_fill_fmt = i + 1;
                g_fill_mode = 1;
                g_fill_ready = 1;
                w64_log("[fill] capture = copy fmt %#x (verified)", g_fill_fmt_id);
                return 1;
            }
        }
        g_fill_fmt = -1;
    }
    if (g_fill_mode != 2 && g_fill_mode != 3) {
        if (grab_blit(W, H) && fill_verify_tex(W, H)) {
            g_fill_mode = 2;
            g_fill_ready = 1;
            w64_log("[fill] capture = FBO blit (verified)");
            return 1;
        }
        w64_log("[fill] capture blit not usable");
    }
    /* C：PBO 异步回读（GoGo 0.4.18）。必须先验证到内容才允许开画。
     * PBO 双缓冲的第一帧只有「读」没有「传」，所以 probe 会连着调用两帧：
     * 第一帧返回 0（悄悄返回，不打「全失败」），第二帧拿到数据 → 验 → 置 ready。 */
    g_fill_mode = 3;
    if (grab_cpu()) {
        if (fill_verify_tex(W, H)) {
            g_fill_ready = 1;
            w64_log("[fill] capture = async PBO readback (%.1f MB/frame, 1 frame latency, verified)",
                    (double)g_fill_rect[2] * (double)g_fill_rect[3] * 4.0 / (1024.0 * 1024.0));
            return 1;
        }
        w64_log("[fill] pbo texture has no content -> fall back to sync readback");
        g_pbo_dead = 1;
        fill_pbo_free();
    } else if (!g_pbo_dead && g_pbo_have) {
        return 0;                                    /* PBO 第一帧：数据下一帧才到 */
    }
    if (grab_cpu_sync(g_fill_rect[2], g_fill_rect[3]) && fill_verify_tex(W, H)) {
        g_fill_ready = 1;
        w64_log("[fill] capture = sync readback (%.1f MB/frame, verified)",
                (double)g_fill_rect[2] * (double)g_fill_rect[3] * 4.0 / (1024.0 * 1024.0));
        return 1;
    }
    w64_log("[fill] all capture paths failed -> fill off, letterbox stays (game untouched)");
    return 0;
}

/* 抓一帧到 g_fill_tex，返回 1 = 可以画 */
static int fill_grab(int W, int H)
{
    if (g_fill_mode == 1) return grab_copy(W, H);
    if (g_fill_mode == 2) return grab_blit(W, H);
    if (g_fill_mode == 3) return grab_cpu();
    return 0;
}

/* 画：把纹理里的「内容」用双线性过滤拉伸到整块 buffer。
 * 模式 1/2 的纹理是整块 buffer（UV 只取内容矩形）；模式 3 的纹理只有内容（UV 0..1）。 */
static void fill_draw(int W, int H)
{
    if (FD.dead || !g_fill_ready) return;
    int32_t prev_prog = 0, prev_vao = 0, prev_buf = 0, prev_active = 0x84C0;
    int32_t prev_vp[4] = {0, 0, 0, 0}, prev_mask[4] = {1, 1, 1, 1};
    if (FD.get_iv) {
        FD.get_iv(0x8B8D /* CURRENT_PROGRAM */, &prev_prog);
        FD.get_iv(0x85B5 /* VERTEX_ARRAY_BINDING */, &prev_vao);
        FD.get_iv(0x8894 /* ARRAY_BUFFER_BINDING */, &prev_buf);
        FD.get_iv(0x84E0 /* ACTIVE_TEXTURE */, &prev_active);
        FD.get_iv(0x0BA2 /* VIEWPORT */, prev_vp);
        FD.get_iv(0x0C23 /* COLOR_WRITEMASK */, prev_mask);
    }
    const int scissor = FD.is_enabled ? FD.is_enabled(0x0C11) : 0;
    const int depth   = FD.is_enabled ? FD.is_enabled(0x0B71) : 0;
    const int blend   = FD.is_enabled ? FD.is_enabled(0x0BE2) : 0;
    const int cull    = FD.is_enabled ? FD.is_enabled(0x0B44) : 0;
    const int sten    = FD.is_enabled ? FD.is_enabled(0x0B90) : 0;
    if (scissor && FD.disable) FD.disable(0x0C11);
    if (depth   && FD.disable) FD.disable(0x0B71);
    if (blend   && FD.disable) FD.disable(0x0BE2);
    if (cull    && FD.disable) FD.disable(0x0B44);
    if (sten    && FD.disable) FD.disable(0x0B90);
    const int mask_off = !(prev_mask[0] && prev_mask[1] && prev_mask[2] && prev_mask[3]);
    if (mask_off && FD.color_mask) FD.color_mask(1, 1, 1, 1);

    /* 等比放大（0.4.18）：只在缓冲里取「内容中心那块」放大到整屏，不再把 1536x864 直接
     * 拉成 1920x864 —— 那是横向单独拉 1.25 倍，圆变椭圆、字变宽，玩家一眼看出形变。 */
    const float s = fill_zoom_scale(W, H);
    g_fill_zoom = s;
    float u0, u1, v0, v1;
    if (g_fill_mode == 3) {          /* 纹理里只有内容本身（cw x ch） */
        const float du = (float)W / (2.f * s * (float)g_fill_rect[2]);
        const float dv = (float)H / (2.f * s * (float)g_fill_rect[3]);
        u0 = 0.5f - du; u1 = 0.5f + du;
        v0 = 0.5f - dv; v1 = 0.5f + dv;
    } else {                          /* 纹理是整块 buffer，取内容中心 ± 1/(2s) */
        const float d  = 1.f / (2.f * s);
        const float uc = ((float)g_fill_rect[0] + (float)g_fill_rect[2] * 0.5f) / (float)W;
        const float vc = ((float)g_fill_rect[1] + (float)g_fill_rect[3] * 0.5f) / (float)H;
        u0 = uc - d; u1 = uc + d;
        v0 = vc - d; v1 = vc + d;
    }
    if (u0 < 0.f) u0 = 0.f;
    if (u1 > 1.f) u1 = 1.f;
    if (v0 < 0.f) v0 = 0.f;
    if (v1 > 1.f) v1 = 1.f;
    const float quad[16] = {
        -1.f, -1.f, u0, v0,   1.f, -1.f, u1, v0,
        -1.f,  1.f, u0, v1,   1.f,  1.f, u1, v1
    };
    FD.bind_fb(0x8CA9 /* DRAW_FRAMEBUFFER */, 0);
    FD.bind_fb(0x8CA8 /* READ_FRAMEBUFFER */, 0);
    FD.use(g_fill_prog);
    FD.uniform1i(g_fill_loc, 0);
    FD.active_tex(0x84C0 /* TEXTURE0 */);
    FD.bind_tex(0x0DE1, g_fill_tex);
    if (FD.bind_vao) FD.bind_vao(g_fill_vao);
    FD.bind_buf(0x8892 /* ARRAY_BUFFER */, g_fill_vbo);
    FD.buffer_data(0x8892, (int32_t)sizeof quad, quad, 0x88E8 /* DYNAMIC_DRAW */);
    FD.vtx_ptr(0, 2, 0x1406 /* FLOAT */, 0, 16, (const void *)0);
    FD.enable_attr(0);
    FD.vtx_ptr(1, 2, 0x1406, 0, 16, (const void *)8);
    FD.enable_attr(1);
    FD.viewport(0, 0, W, H);
    FD.draw(0x0005 /* TRIANGLE_STRIP */, 0, 4);

    /* 恢复现场：下一帧游戏自己会重设大部分状态，但别把 program/viewport 留成我们的 */
    FD.viewport(prev_vp[0], prev_vp[1], prev_vp[2], prev_vp[3]);
    FD.use((uint32_t)prev_prog);
    if (FD.bind_vao) FD.bind_vao((uint32_t)prev_vao);
    FD.bind_buf(0x8892, (uint32_t)prev_buf);
    FD.active_tex((uint32_t)prev_active);
    if (scissor && FD.enable) FD.enable(0x0C11);
    if (depth   && FD.enable) FD.enable(0x0B71);
    if (blend   && FD.enable) FD.enable(0x0BE2);
    if (cull    && FD.enable) FD.enable(0x0B44);
    if (sten    && FD.enable) FD.enable(0x0B90);
    if (mask_off && FD.color_mask) FD.color_mask((uint8_t)prev_mask[0], (uint8_t)prev_mask[1],
                                                 (uint8_t)prev_mask[2], (uint8_t)prev_mask[3]);
    g_fill_blits++;
}

/* 把 buffer 中间行/列整条读回来，数左右/上下各有多少连续纯黑像素。
 * 只用来核对「解析式 16:9 矩形」对不对，不参与绘制。 */
static void fill_bars(int W, int H, int *l, int *r, int *t, int *b)
{
    static PFN_rp_h rp; static PFN_bf_h bf;
    static uint8_t *row, *col; static int capw, caph;
    if (!rp) {
        rp = (PFN_rp_h)gl_host_proc("glReadPixels");
        bf = (PFN_bf_h)gl_host_proc("glBindFramebuffer");
        if (!rp) return;
    }
    if (W > capw) { free(row); row = (uint8_t *)malloc((size_t)W * 4); capw = row ? W : 0; }
    if (H > caph) { free(col); col = (uint8_t *)malloc((size_t)H * 4); caph = col ? H : 0; }
    if (!row || !col) return;
    if (bf) bf(0x8CA8, 0);
    rp(0, H / 2, W, 1, 0x1908, 0x1401, row);
    rp(W / 2, 0, 1, H, 0x1908, 0x1401, col);
    const int half = W / 2;
    *l = 0; while (*l < half && row[*l * 4] <= 8 && row[*l * 4 + 1] <= 8 && row[*l * 4 + 2] <= 8) (*l)++;
    *r = 0; while (*r < half && row[(W - 1 - *r) * 4] <= 8 && row[(W - 1 - *r) * 4 + 1] <= 8
                         && row[(W - 1 - *r) * 4 + 2] <= 8) (*r)++;
    *t = 0; while (*t < H / 2 && col[*t * 4] <= 8 && col[*t * 4 + 1] <= 8 && col[*t * 4 + 2] <= 8) (*t)++;
    *b = 0; while (*b < H / 2 && col[(H - 1 - *b) * 4] <= 8 && col[(H - 1 - *b) * 4 + 1] <= 8
                         && col[(H - 1 - *b) * 4 + 2] <= 8) (*b)++;
}

static const char *fill_mode_name(void)
{
    return g_fill_mode == 1 ? "copy" : (g_fill_mode == 2 ? "blit" : "cpu");
}

void w64_fill_tick(SDL_Window *w)
{
    /* 0.4.20：默认关，必须显式 W64_FILL_SCREEN=1 才继续。这一行前面不放任何东西 ——
     * fill_load() 会解析 GL 入口，后面每帧还有抓帧 / 验纹理 / 5 MB 的 glReadPixels，
     * 正是「启动要白屏很久」的来源。铺满停用后这里第一行就 return，swap 前零开销。 */
    const char *e = getenv("W64_FILL_SCREEN");
    if (!e || e[0] != '1') return;
    fill_load();
    if (FD.dead) return;
    int W = 0, H = 0;
    if (!w || !SDL_GetWindowSizeInPixels(w, &W, &H) || W < 128 || H < 128) return;
    if (g_frames == 30 || g_frames == 300 || g_frames == 900) {
        int l = 0, r = 0, t = 0, b = 0;
        fill_bars(W, H, &l, &r, &t, &b);
        fill_set_rect(W, H);
        w64_log("[fill] bars @f%llu: l%d r%d t%d b%d in %dx%d (analytic %d,%d %dx%d)",
                (unsigned long long)g_frames, l, r, t, b, W, H, g_fill_rect[0], g_fill_rect[1],
                g_fill_rect[2], g_fill_rect[3]);
    }
    fill_set_rect(W, H);
    if (!g_fill_on) return;
    /* 视口那条路本帧真的动过 → 画面已经拉满，不能再拉伸一次（会二次放大变成裁边）。 */
    {
        static uint32_t vp_seen;
        if (g_vp_frames != vp_seen) { vp_seen = g_vp_frames; return; }
    }
    if (!g_fill_ready) {
        if (!fill_probe(W, H)) return;             /* 没验过就绝不画：宁可留黑边，也不黑屏 */
        return;                                    /* 探测这一帧不画：抓帧内容下一帧才到 */
    }
    if (!fill_grab(W, H)) return;                  /* 这一帧没抓到：别拿上一帧/空纹理去画 */
    fill_draw(W, H);
    if (g_fill_blits == 3 || g_fill_blits == 120 || g_fill_blits == 900) {
        if (FD.get_error) {
            uint32_t err = FD.get_error();
            if (err || g_fill_blits == 3) w64_log("[fill] draw #%u gl error %#x", g_fill_blits, err);
        }
        w64_log("[fill] draw #%u (capture %s): content %dx%d at %d,%d -> %dx%d, zoom %.3f (%s)",
                g_fill_blits, fill_mode_name(), g_fill_rect[2], g_fill_rect[3],
                g_fill_rect[0], g_fill_rect[1], W, H, g_fill_zoom,
                g_fill_zoom > 1.001f ? "uniform, cropped top/bottom" : "1:1");
        edge_probe(w, g_fill_blits == 3 ? "after draw#3" :
                      (g_fill_blits == 120 ? "after draw#120" : "after draw#900"));
    }
    if (g_fill_blits && (g_frames % 900) == 0)
        w64_log("[fill] applied on %u frames (capture %s, content %dx%d in %dx%d)",
                g_fill_blits, fill_mode_name(), g_fill_rect[2], g_fill_rect[3], W, H);
}
