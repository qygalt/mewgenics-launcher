/*
 * console_bridge.c - 0.4.44 host-driven debug console (Mewgenics.exe's own DebugConsole).
 *
 * The game ships a full developer console (glaiel::DebugConsole, RTTI
 * .?AVDebugConsole@glaiel@@, object size 0x1d0, pool slot 0x1d8 at 0x141459ab0,
 * vtable 0x141169458).  On PC it is enabled with `enable_debugconsole true` in
 * settings.txt and opened with the backquote key; it then runs commands typed on
 * a hardware keyboard.  On Android there is no keyboard, so instead of emulating
 * keystrokes and drawing the game's own tiny console text we drive the console
 * object straight from the host and render our own UI (ConsolePanel.java):
 *
 *   DebugConsole::execute  guest 0x140a35b40  void execute(this, std::string* cmd)
 *       rcx = this, rdx = pointer to an MSVC std::string (32 bytes, SSO 15).
 *       The function consumes the string (calls std::string::_Tidy_deallocate at
 *       its end), so a long command's buffer must come from the guest's own
 *       operator new (0x140053450) and is freed by the guest itself.
 *       It splits the line into tokens, looks the command up in this+0xa8
 *       (vector of registered handlers, built once in DebugConsole::init), runs
 *       it and appends result lines to the output vector at this+0xc8
 *       (std::vector<std::string>, 0x20 bytes per entry):
 *         +0x00 inline buffer (cap <= 15) or heap pointer
 *         +0x10 size
 *         +0x18 capacity
 *       Nothing in execute() reads the "enable_debugconsole" flag (+0x174) or
 *       AppBase+0x368, so the console does not need to be switched on in
 *       settings.txt for this path.
 *
 * Finding `this`: DebugConsole is built lazily (factory 0x140a53ed0 -> ctor
 * 0x140a54340 -> init 0x140a32f90) inside the app's subsystem list, with no
 * global we could follow cheaply.  It is allocated through the shared pool
 * allocator 0x140988b80, which 0.4.43 replaced with our host allocator
 * (hle_libs.c).  That allocator reports every slot-0x1d8 block here; the
 * DebugConsole instance is the one whose first qword is vtable 0x141169458 and
 * whose init marker dword at +0x170 is 0xffffffff (init sets it), and whose
 * command-handler vector at +0xa8/+0xb0 looks sane.  Host blocks are never
 * freed back to the OS, so probing a candidate cannot fault.
 *
 * Threading: Java calls w64_console_exec() on a worker thread; it queues the
 * line and waits on a condvar.  The game thread picks it up in
 * w64_console_pump() (called from the SDL_GL_SwapWindow host hook in
 * gl_bridge.c, once per frame, CPU *c in hand), runs the guest call with
 * w64_call and hands the captured output back.
 */
#include "w64.h"
#include <errno.h>
#include <pthread.h>
#include <time.h>

#define DBG_VTABLE    0x141169458ull   /* DebugConsole vtable (set by ctor 0x140a54340) */
#define DBG_EXEC      0x140a35b40ull   /* void DebugConsole::execute(this, std::string*) */
#define GUEST_NEW     0x140053450ull   /* guest operator new(size_t) */
#define DBG_F_OUTC    0xc8ull          /* vector<string> output begin (end +0xd0) */
#define DBG_F_FLAG170 0x170ull         /* dword -1 set by init */
#define DBG_F_CMDS    0xa8ull          /* command-handler table begin (end +0xb0) */

#define CON_CMD_MAX   480
#define CON_OUT_MAX   16384
#define CON_CAND_MAX  64

static pthread_mutex_t g_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t  g_cv = PTHREAD_COND_INITIALIZER;
static char g_cmd[CON_CMD_MAX];
static int  g_phase;            /* 0 idle, 1 queued for the game thread, 2 running */
static int  g_done;             /* incremented when a result is ready */
static char g_res[CON_OUT_MAX];

static uint64_t g_dbg;          /* cached DebugConsole instance */
static uint64_t g_cand[CON_CAND_MAX];
static int g_ncand;
static int g_found_logged;
static int g_exec_count;

void w64_console_note_pool_block(unsigned long long slot, unsigned long long user)
{
    /* DebugConsole: pool slot 0x1d8 (0x1d0 object + 8-byte block header). */
    if (slot < 0x1d0 || slot > 0x200 || !user) return;
    pthread_mutex_lock(&g_mu);
    int dup = 0;
    for (int i = 0; i < g_ncand; i++)
        if (g_cand[i] == user) { dup = 1; break; }
    if (!dup && g_ncand < CON_CAND_MAX) g_cand[g_ncand++] = user;
    pthread_mutex_unlock(&g_mu);
}

static int con_ptr_ok(uint64_t p)
{
    return p >= 0x100000000ull && p <= 0x7fffffffff00ull && (p & 7) == 0;
}

static int con_dbg_ok(uint64_t p)
{
    if (!con_ptr_ok(p)) return 0;
    if (*(const uint64_t *)(uintptr_t)p != DBG_VTABLE) return 0;
    if (*(const uint32_t *)(uintptr_t)(p + DBG_F_FLAG170) != 0xffffffffu) return 0;
    uint64_t b = *(const uint64_t *)(uintptr_t)(p + DBG_F_CMDS);
    uint64_t e = *(const uint64_t *)(uintptr_t)(p + DBG_F_CMDS + 8);
    if (!con_ptr_ok(b) || !con_ptr_ok(e) || e <= b || (e - b) > 0x40000) return 0;
    return 1;
}

static uint64_t con_dbg_find(void)
{
    if (g_dbg && con_dbg_ok(g_dbg)) return g_dbg;
    g_dbg = 0;
    for (int i = 0; i < g_ncand; i++) {
        if (con_dbg_ok(g_cand[i])) { g_dbg = g_cand[i]; break; }
    }
    if (g_dbg && !g_found_logged) {
        g_found_logged = 1;
        w64_log("[console] DebugConsole @ %#llx (vtable %#llx, %d pool candidate(s) tracked)",
                (unsigned long long)g_dbg, (unsigned long long)DBG_VTABLE, g_ncand);
    }
    return g_dbg;
}

/* MSVC x64 std::string (VS2015+): union{char buf[16]; char* ptr;}, size_t size, size_t cap. */
typedef struct { char bx[16]; uint64_t size; uint64_t cap; } hle_mstr;

static void con_exec_guest(CPU *c, uint64_t dbg, const char *cmd)
{
    size_t len = strlen(cmd);
    hle_mstr s;
    memset(&s, 0, sizeof s);
    if (len <= 15) {
        memcpy(s.bx, cmd, len);
        s.size = len;
        s.cap = 15;
    } else {
        uint64_t p = w64_call(c, GUEST_NEW, 1, (uint64_t)(len + 1));
        if (!p) {
            w64_log("[console] guest operator new(%llu) failed", (unsigned long long)(len + 1));
            return;
        }
        memcpy((void *)(uintptr_t)p, cmd, len + 1);
        uint64_t pv = p;
        memcpy(&s.bx[0], &pv, 8);
        s.size = len;
        s.cap = len;
    }
    w64_call(c, DBG_EXEC, 2, dbg, (uint64_t)(uintptr_t)&s);
}

static uint64_t con_out_count(uint64_t dbg, uint64_t *beg_out)
{
    uint64_t b = *(const uint64_t *)(uintptr_t)(dbg + DBG_F_OUTC);
    uint64_t e = *(const uint64_t *)(uintptr_t)(dbg + DBG_F_OUTC + 8);
    *beg_out = b;
    if (!con_ptr_ok(b) || !con_ptr_ok(e) || e < b || (e - b) > 0x800000) return 0;
    return (e - b) / 0x20;
}

/* Copy output lines [start, count) into out as '\n'-separated UTF-8 text. */
static int con_copy_out(uint64_t dbg, uint64_t start, char *out, size_t outcap, int *lines)
{
    uint64_t b;
    uint64_t count = con_out_count(dbg, &b);
    *lines = 0;
    if (!count || !b) { out[0] = 0; return 0; }
    if (start > count) start = 0;                    /* "clear" emptied the list */
    if (count - start > 300) start = count - 300;    /* keep the tail */
    size_t o = 0;
    for (uint64_t i = start; i < count; i++) {
        uint64_t sp = b + i * 0x20;
        uint64_t sz = *(const uint64_t *)(uintptr_t)(sp + 0x10);
        uint64_t cap = *(const uint64_t *)(uintptr_t)(sp + 0x18);
        const char *src = (const char *)(uintptr_t)sp;
        if (cap > 15) memcpy(&src, (const void *)(uintptr_t)sp, 8);
        if (!src || sz > 8192) continue;
        if (o + sz + 2 >= outcap) break;
        for (uint64_t k = 0; k < sz; k++) {
            unsigned char ch = (unsigned char)src[k];
            out[o++] = (ch == '\r' || ch == '\t' || ch == 0) ? ' ' : (char)ch;
        }
        out[o++] = '\n';
        (*lines)++;
    }
    out[o] = 0;
    return (int)o;
}

/* Called once per frame on the game thread, from SDL_GL_SwapWindow. */
void w64_console_pump(CPU *c)
{
    pthread_mutex_lock(&g_mu);
    if (g_phase != 1) { pthread_mutex_unlock(&g_mu); return; }
    char cmd[CON_CMD_MAX];
    memcpy(cmd, g_cmd, sizeof cmd);
    cmd[sizeof cmd - 1] = 0;
    g_phase = 2;
    pthread_mutex_unlock(&g_mu);

    static char buf[CON_OUT_MAX];   /* only the game thread touches it */
    buf[0] = 0;
    uint64_t dbg = con_dbg_find();
    if (!dbg) {
        snprintf(buf, sizeof buf,
                 "控制台未就绪：还没找到游戏的调试控制台对象（游戏可能还在加载，或这个版本的对象布局不同）。");
    } else {
        uint64_t b0;
        uint64_t n0 = con_out_count(dbg, &b0);
        g_exec_count++;
        con_exec_guest(c, dbg, cmd);
        int lines = 0;
        con_copy_out(dbg, n0, buf, sizeof buf, &lines);
        w64_log("[console] #%d exec \"%s\" -> %d line(s)", g_exec_count, cmd, lines);
        if (!buf[0]) snprintf(buf, sizeof buf, "(已执行，无输出)");
    }
    pthread_mutex_lock(&g_mu);
    snprintf(g_res, sizeof g_res, "%s", buf);
    g_phase = 0;
    g_done++;
    pthread_cond_broadcast(&g_cv);
    pthread_mutex_unlock(&g_mu);
}

/* Java worker thread: queue one command and wait (ms) for the game thread. */
int w64_console_exec(const char *cmd, char *out, size_t outcap, int timeout_ms)
{
    if (!out || outcap == 0) return 0;
    out[0] = 0;
    if (!cmd || !*cmd) return 0;
    pthread_mutex_lock(&g_mu);
    if (g_phase != 0) {
        pthread_mutex_unlock(&g_mu);
        snprintf(out, outcap, "上一条命令还在执行，请稍候再试。");
        return 1;
    }
    snprintf(g_cmd, sizeof g_cmd, "%s", cmd);
    g_phase = 1;
    int gen = g_done;
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    ts.tv_sec += timeout_ms / 1000;
    ts.tv_nsec += (long)(timeout_ms % 1000) * 1000000L;
    if (ts.tv_nsec >= 1000000000L) { ts.tv_sec++; ts.tv_nsec -= 1000000000L; }
    while (g_phase != 0 && g_done == gen) {
        if (pthread_cond_timedwait(&g_cv, &g_mu, &ts) == ETIMEDOUT) break;
    }
    if (g_done == gen) {
        /* Timed out: the request stays queued and will run on a later frame. */
        pthread_mutex_unlock(&g_mu);
        snprintf(out, outcap,
                 "等待游戏线程超时（%d ms）：游戏可能卡在加载里或卡死了。命令仍在排队，稍后会执行。", timeout_ms);
        return 1;
    }
    snprintf(out, outcap, "%s", g_res);
    pthread_mutex_unlock(&g_mu);
    return 0;
}

int w64_console_ready(void)
{
    return con_dbg_find() != 0;
}
