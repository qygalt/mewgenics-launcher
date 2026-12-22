/*
 * steam.c - steam_api64.dll. No Steam client exists on the target.
 *
 * W64_STEAM=fail : SteamAPI init reports "no Steam client" (the game decides).
 * W64_STEAM=fake (default): init succeeds and every interface is a fake object
 *   whose virtual methods log once and return 0, with a few methods answered
 *   with plausible values (logged-on user, persona name, app id, language).
 */
#include "w64.h"
#include "ach_names.h"
#include <pthread.h>
#include <time.h>
#include <sys/stat.h>

const char *w64_current_hostfn(void);

static int steam_fake(void)
{
    const char *m = getenv("W64_STEAM");
    return !m || strcmp(m, "fail");
}

static void SteamAPI_RestartAppIfNecessary_(CPU *c) { RET(0); }
static void SteamInternal_SteamAPI_Init_(CPU *c)
{
    char vers[1024] = "";
    if (A(0)) {
        size_t o = 0;
        for (const char *p = AS(0); *p && o < sizeof vers - 80; p += strlen(p) + 1)
            o += (size_t)snprintf(vers + o, sizeof vers - o, "%s ", p);
    }
    w64_log("[steam] SteamInternal_SteamAPI_Init(%s) -> %s", vers, steam_fake() ? "ok (fake)" : "no client");
    if (steam_fake()) RET(0);                       /* k_ESteamAPIInitResult_OK */
    if (A(1)) {
        static char msg[1024] = "Steam is not available on this device";
        memcpy(AP(1), msg, strlen(msg) + 1);
    }
    RET(2);                                         /* NoSteamClient */
}
static void SteamAPI_GetHSteamUser_(CPU *c) { RET(1); }
static void SteamAPI_RunCallbacks_(CPU *c) { RETV(); }
static void SteamAPI_Shutdown_(CPU *c) { RETV(); }

/* CSteamAPIContext init data: { void (*pFn)(void *ctx); uintp counter; ctx... } */
static void SteamInternal_ContextInit_(CPU *c)
{
    uint64_t d = A(0);
    if (rd64(d + 8) != 1) {
        wr64(d + 8, 1);
        w64_call(c, rd64(d), 1, d + 16);
    }
    RET(d + 16);
}

/* ---- fake interfaces ---- */
#define NMETH 160
typedef struct { char ver[64]; uint64_t vtbl[NMETH]; uint64_t self_vptr; } iface_t;
static iface_t *g_if[64];
static int g_nif;
static pthread_mutex_t g_mu = PTHREAD_MUTEX_INITIALIZER;

static uint64_t g_seen[1024];
static int g_nseen;

/* ---- achievements (0.4.50) -------------------------------------------------
 * The game unlocks achievements by calling ISteamUserStats013::SetAchievement()
 * (vtable slot 6, already visible in player logs as
 * "[steam] STEAMUSERSTATS_INTERFACE_VERSION013#6") and flushes with StoreStats()
 * (slot 9).  Slot numbers were checked against the exe: 0x140a31700 and two
 * inlined call sites fetch the interface through CSteamAPIContext (ctx
 * 0x141334f40) and call [vtable+0x30] with a single api-name string (e.g.
 * "beaniesquest_complete_PersuasionDevice"); AppBase's SteamStuff::update calls
 * [vtable+0x48] with no arguments right after the dirty flag at SteamStuff+0x361
 * is set, which is StoreStats.  All 326 api names live in the Steam schema and
 * are bundled as assets/ach/catalog.json + 652 icons.
 *
 * Unlocked names are kept in <user>/achievements.txt ("apiname<TAB>unix") so the
 * launcher (main process) can show the same state the game (:game process)
 * recorded.  Fresh unlocks are also queued for the in-game top banner:
 * MewActivity polls nativeAchievementPoll -> w64_ach_pop().
 */
#define ACH_MAX      512
#define ACH_NAME_MAX 64
#define ACH_QMAX     32

static pthread_mutex_t g_ach_mu = PTHREAD_MUTEX_INITIALIZER;
static char g_ach_id[ACH_MAX][ACH_NAME_MAX];
static long g_ach_when[ACH_MAX];
static int  g_ach_n;
static int  g_ach_loaded;
static char g_ach_q[ACH_QMAX][ACH_NAME_MAX];
static int  g_ach_qh, g_ach_qt;

static int ach_valid(const char *s)
{
    if (!s || !*s) return 0;
    for (size_t n = 0; s[n]; n++) {
        unsigned char ch = (unsigned char)s[n];
        if (n >= ACH_NAME_MAX - 1) return 0;
        if (!((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
              || (ch >= '0' && ch <= '9') || ch == '_')) return 0;
    }
    return 1;
}

static void ach_path(char *buf, size_t cap)
{
    extern char w64_userdir[1024];
    snprintf(buf, cap, "%s/achievements.txt", w64_userdir);
}

static int ach_find(const char *id)
{
    for (int i = 0; i < g_ach_n; i++)
        if (!strcmp(g_ach_id[i], id)) return i;
    return -1;
}

/* 0.4.53：启动器「初始化成就」在主进程删掉/清空 achievements.txt，:game 进程可能还活着。
 * 每次进锁后比对文件签名 (size, mtime, mtime_nsec)，变了就重新加载（删掉 = 空表），
 * 否则内存表还留着旧解锁：既不会再写记录，也不会再弹窗。 */
static long g_ach_sig = -1;
static long ach_sig(const char *path)
{
    struct stat st;
    if (stat(path, &st) != 0) return -1;
    return (long)st.st_size * 1000003L ^ (long)st.st_mtime * 7919L
           ^ (long)(st.st_mtim.tv_nsec / 1000L);
}

static void ach_load(void)
{
    char p[1200], line[160];
    ach_path(p, sizeof p);
    long sig = ach_sig(p);
    if (g_ach_loaded && sig == g_ach_sig) return;
    int first = !g_ach_loaded;
    g_ach_loaded = 1;
    g_ach_sig = sig;
    g_ach_n = 0;
    FILE *f = fopen(p, "rb");
    if (f) {
        while (fgets(line, sizeof line, f)) {
            char *tab = strchr(line, '\t');
            if (tab) *tab = 0;
            char *nl = strchr(line, '\n');
            if (nl) *nl = 0;
            if (!ach_valid(line) || ach_find(line) >= 0 || g_ach_n >= ACH_MAX) continue;
            snprintf(g_ach_id[g_ach_n], ACH_NAME_MAX, "%s", line);
            g_ach_when[g_ach_n] = tab ? atol(tab + 1) : 0;
            g_ach_n++;
        }
        fclose(f);
    }
    if (first) w64_log("[ach] %d achievement(s) already unlocked", g_ach_n);
    else w64_log("[ach] record file changed -> reloaded %d achievement(s)", g_ach_n);
}

static void w64_ach_note(const char *id)
{
    char clean[ACH_NAME_MAX];
    snprintf(clean, sizeof clean, "%s", id);
    if (!ach_valid(clean)) {
        w64_log("[ach] ignoring odd achievement id (%d chars)", (int)strlen(clean));
        return;
    }
    int added = 0, total = 0, dup = 0;
    pthread_mutex_lock(&g_ach_mu);
    ach_load();
    if (ach_find(clean) >= 0) {
        dup = 1;
    } else if (g_ach_n >= ACH_MAX) {
        w64_log("[ach] table full, dropping %s", clean);
    } else {
        long now = (long)time(NULL);
        snprintf(g_ach_id[g_ach_n], ACH_NAME_MAX, "%s", clean);
        g_ach_when[g_ach_n] = now;
        g_ach_n++;
        total = g_ach_n;
        added = 1;
        char p[1200];
        ach_path(p, sizeof p);
        FILE *f = fopen(p, "ab");
        if (f) {
            fprintf(f, "%s\t%ld\n", clean, now);
            fflush(f);
            fclose(f);
            g_ach_sig = ach_sig(p);
        } else {
            w64_log("[ach] cannot append to %s", p);
        }
        int nq = (g_ach_qt + 1) % ACH_QMAX;
        if (nq != g_ach_qh) {
            snprintf(g_ach_q[g_ach_qt], ACH_NAME_MAX, "%s", clean);
            g_ach_qt = nq;
        }
    }
    pthread_mutex_unlock(&g_ach_mu);
    if (added) w64_log("[ach] unlock %s (%d on record)", clean, total);
    (void)dup;
}

static void w64_ach_clear(const char *id)
{
    pthread_mutex_lock(&g_ach_mu);
    ach_load();
    int i = ach_valid(id) ? ach_find(id) : -1;
    if (i >= 0) {
        for (int k = i; k + 1 < g_ach_n; k++) {
            memcpy(g_ach_id[k], g_ach_id[k + 1], ACH_NAME_MAX);
            g_ach_when[k] = g_ach_when[k + 1];
        }
        g_ach_n--;
        char p[1200], t[1300];
        ach_path(p, sizeof p);
        snprintf(t, sizeof t, "%s.tmp", p);
        FILE *f = fopen(t, "wb");
        if (f) {
            for (int k = 0; k < g_ach_n; k++) fprintf(f, "%s\t%ld\n", g_ach_id[k], g_ach_when[k]);
            fclose(f);
            rename(t, p);
            g_ach_sig = ach_sig(p);
        }
    }
    pthread_mutex_unlock(&g_ach_mu);
    if (i >= 0) w64_log("[ach] cleared %s", id);
}

static void w64_ach_store(void)
{
    int n;
    pthread_mutex_lock(&g_ach_mu);
    ach_load();
    n = g_ach_n;
    pthread_mutex_unlock(&g_ach_mu);
    w64_log("[ach] StoreStats (%d on record)", n);
}

/* 0.4.54：初始化后老成就也能再弹窗 -----------------------------------------
 * 游戏把「已经触发过的进度条目名」记在 AppBase（全局指针 0x1413ffd20）+0x758：
 * std::vector<std::string>（元素 0x20 字节，MSVC 小串 15 字节内联），随存档
 * 一起读出/写回。解锁分发 0x1401d5260 一进门就拿条目名在这张表里查
 * （0x14004a7b0）；查到且条目不是 repeatable 就直接 return（0x1401d53b2 ->
 * 0x1401d72b6），连 0x140a31700 -> SetAchievement 都不调。启动器「初始化成就」
 * 只能删 user/achievements.txt，所以老存档里已拿过的成就再达成时永远不弹。
 *
 * 这里每帧（SwapWindow 钩子、游戏线程，2 Hz）对一遍：表里凡是目录内的成就名、
 * 但不在我们记录表里的，就从 vector 里剪掉（只改 end，删掉的 std::string
 * 堆缓冲不回收到 guest，一次初始化最多几百字节）。之后玩家再达成一次，游戏按
 * 新成就重新调 SetAchievement：w64_ach_note 记文件 + 入队 -> 顶部弹窗；随后
 * 游戏自己把它加回表里，不会被反复剪。记录文件正常时表里名字都在记录里，不动。 */
#define ACH_APP_GLOBAL   0x1413ffd20ull
#define ACH_APP_VEC      0x758ull
#define ACH_APP_VEC_END  (ACH_APP_VEC + 8)
#define ACH_ELEM         0x20ull

static int ach_ptr_ok(uint64_t p)
{
    return p >= 0x100000000ull && p <= 0x7fffffffff00ull && !(p & 7);
}

static int ach_in_catalog(const char *s)
{
    for (int i = 0; i < W64_ACH_TOTAL; i++)
        if (!strcmp(w64_ach_names[i], s)) return 1;
    return 0;
}

/* caller holds g_ach_mu and has called ach_load() */
static int ach_prune_game_table(void)
{
    static int logged_armed;
    uint64_t app = rd64(ACH_APP_GLOBAL);
    if (!ach_ptr_ok(app)) return 0;
    uint64_t beg = rd64(app + ACH_APP_VEC), end = rd64(app + ACH_APP_VEC_END);
    if (beg == end) return 0;
    if (!ach_ptr_ok(beg) || !ach_ptr_ok(end) || end < beg
        || ((end - beg) % ACH_ELEM) || (end - beg) > ACH_ELEM * 1024) return 0;
    uint64_t n = (end - beg) / ACH_ELEM;
    if (!logged_armed) {
        logged_armed = 1;
        w64_log("[ach] game unlock table: %d entr%s (AppBase %#llx+0x758)",
                (int)n, n == 1 ? "y" : "ies", (unsigned long long)app);
    }
    uint64_t w = 0;
    int removed = 0;
    char shown[192];
    shown[0] = 0;
    for (uint64_t i = 0; i < n; i++) {
        uint64_t e = beg + i * ACH_ELEM;
        uint64_t sz = rd64(e + 0x10), cap = rd64(e + 0x18);
        char name[64];
        name[0] = 0;
        if (sz > 0 && sz <= 63) {
            if (cap > 15) {
                uint64_t p = rd64(e);
                if (ach_ptr_ok(p)) { memcpy(name, (const void *)(uintptr_t)p, (size_t)sz); name[sz] = 0; }
            } else {
                memcpy(name, (const void *)(uintptr_t)e, (size_t)sz);
                name[sz] = 0;
            }
        }
        int keep = 1;
        if (name[0] && ach_valid(name) && ach_in_catalog(name) && ach_find(name) < 0) keep = 0;
        if (keep) {
            if (w != i)
                memmove((void *)(uintptr_t)(beg + w * ACH_ELEM), (const void *)(uintptr_t)e, ACH_ELEM);
            w++;
        } else {
            removed++;
            if (removed <= 6 && strlen(shown) + strlen(name) + 2 < sizeof shown) {
                if (shown[0]) strcat(shown, ",");
                strcat(shown, name);
            }
        }
    }
    if (!removed) return 0;
    wr64(app + ACH_APP_VEC_END, beg + w * ACH_ELEM);
    w64_log("[ach] pruned %d stale game unlock entr%s (not in record): %s%s",
            removed, removed == 1 ? "y" : "ies", shown, removed > 6 ? ",..." : "");
    return removed;
}

/* Called once per frame on the game thread from SDL_GL_SwapWindow (gl_bridge.c). */
void w64_ach_tick(CPU *c)
{
    (void)c;
    static uint64_t next;
    uint64_t now = w64_now_ns();
    if (now < next) return;
    next = now + 500000000ull;
    pthread_mutex_lock(&g_ach_mu);
    ach_load();
    ach_prune_game_table();
    pthread_mutex_unlock(&g_ach_mu);
}

/* Java: MewActivity.nativeAchievementPoll() -> next fresh unlock, or NULL. */
int w64_ach_pop(char *out, size_t cap)
{
    int got = 0;
    pthread_mutex_lock(&g_ach_mu);
    if (g_ach_qh != g_ach_qt) {
        snprintf(out, cap, "%s", g_ach_q[g_ach_qh]);
        g_ach_qh = (g_ach_qh + 1) % ACH_QMAX;
        got = 1;
    }
    pthread_mutex_unlock(&g_ach_mu);
    return got;
}

/* Is apiname recorded as unlocked?  (0.4.52: lets GetAchievement /
 * GetAchievementAndUnlockTime answer from the same table the launcher shows.) */
static int ach_has(const char *id)
{
    int hit;
    if (!ach_valid(id)) return 0;
    pthread_mutex_lock(&g_ach_mu);
    ach_load();
    hit = ach_find(id) >= 0;
    pthread_mutex_unlock(&g_ach_mu);
    return hit;
}

static long ach_when_of(const char *id)
{
    long t = 0;
    if (!ach_valid(id)) return 0;
    pthread_mutex_lock(&g_ach_mu);
    ach_load();
    int i = ach_find(id);
    if (i >= 0) t = g_ach_when[i];
    pthread_mutex_unlock(&g_ach_mu);
    return t;
}

/* 0.4.52 diagnostics -------------------------------------------------------
 * 0.4.50/51 logged each SteamUserStats slot only the first time it was hit
 * (`dup` below), so "no banner in game" could not tell us whether the game
 * ever called SetAchievement at all or which slots it queried.  Log the first
 * calls of every UserStats slot with their raw arguments (capped, so a poll
 * loop cannot flood runtime.log):
 *     [stats] #6 rdx=0x... r8=... r9=... -> 0x1
 * followed by the usual "[ach] unlock <id>" line when SetAchievement records a
 * new one.  #6 = SetAchievement, #9 = StoreStats. */
static int g_us_log[32];
static int g_us_log_total;
static void us_log(int k, uint64_t a1, uint64_t a2, uint64_t a3, uint64_t r)
{
    if (g_us_log_total >= 200) return;
    if (k >= 0 && k < 32) {
        int cap = (k == 6 || k == 7 || k == 9) ? 10 : 3;
        if (g_us_log[k] >= cap) return;
        g_us_log[k]++;
    }
    g_us_log_total++;
    w64_log("[stats] #%d rdx=%#llx r8=%#llx r9=%#llx -> %#llx", k,
            (unsigned long long)a1, (unsigned long long)a2, (unsigned long long)a3,
            (unsigned long long)r);
}

static void method(CPU *c)
{
    const char *n = w64_current_hostfn();       /* "SteamUser023#5" */
    uint64_t key = (uint64_t)(uintptr_t)n;
    int dup = 0;
    pthread_mutex_lock(&g_mu);
    for (int i = 0; i < g_nseen; i++) if (g_seen[i] == key) { dup = 1; break; }
    if (!dup && g_nseen < 1024) g_seen[g_nseen++] = key;
    pthread_mutex_unlock(&g_mu);
    const char *h = strchr(n, '#');
    int k = h ? atoi(h + 1) : -1;
    size_t pl = h ? (size_t)(h - n) : strlen(n);
    char ifn[64];
    snprintf(ifn, sizeof ifn, "%.*s", (int)pl, n);
    /* answers by interface + vtable index (Steamworks SDK 1.5x layouts) */
    const uint64_t steamid = 0x0110000100000001ull;
    uint64_t r = 0;
    int sret = 0;                         /* method returns CSteamID through the hidden pointer in rdx */
    if (!strncmp(ifn, "SteamUser", 9)) {
        if (k == 0 || k == 1) r = 1;                          /* GetHSteamUser, BLoggedOn */
        else if (k == 2) sret = 1;                            /* GetSteamID */
        else if (k == 18) r = 0;                              /* UserHasLicenseForApp: k_EUserHasLicenseResultHasLicense */
        else if (k == 24 || k == 23) r = 1;
    } else if (!strncmp(ifn, "SteamFriends", 12)) {
        /* Slot layout of the SteamFriends018 vtable this build actually calls, read off a
         * logged crash (runtime.log 2026-12-07, "entering an event" -> SIGSEGV at 0x0):
         *   #0 GetPersonaName()                -> const char*
         *   #2 GetFriendCount(EFriendFlags)    -> int, called with 4 (k_EFriendFlagImmediate)
         *   #3 GetFriendByIndex(i, flags)      -> CSteamID through the hidden pointer in rdx
         *   #6 GetFriendPersonaName(CSteamID)  -> const char*
         * #2 used to answer 1 ("GetPersonaState: online"), which the game took as a friend
         * count: it looped once, read the CSteamID that #3 never wrote (stack garbage), asked
         * for that friend's name, got NULL, then ran an inlined strlen over it and faulted at
         * address 0. There is no Steam client here, so there are no friends, and a name is
         * never NULL - an empty string keeps every line of that path safe. */
        if (k == 0) r = (uintptr_t)"Player";                  /* GetPersonaName */
        else if (k == 2) {                                    /* GetFriendCount: no friends */
            static int said;
            if (!said++) w64_log("[steam] friend list: no Steam client, 0 friends");
            r = 0;
        }
        else if (k == 6 || k == 7) r = (uintptr_t)"";          /* GetFriendPersonaName */
    } else if (!strncmp(ifn, "SteamUtils", 10)) {
        if (k == 2) r = 1;                                    /* GetConnectedUniverse: public */
        else if (k == 3) r = (uint64_t)time(NULL);            /* GetServerRealTime */
        else if (k == 4) r = (uintptr_t)"US";                 /* GetIPCountry */
        else if (k == 7) r = 255;                             /* GetCurrentBatteryPower: AC */
        else if (k == 8) r = 686060;                          /* GetAppID */
        else if (k == 21) r = (uintptr_t)"english";           /* GetSteamUILanguage */
    } else if (!strncmp(ifn, "STEAMAPPS_INTERFACE_VERSION", 27) || !strncmp(ifn, "SteamApps", 9)) {
        if (k == 0 || k == 6) r = 1;                          /* BIsSubscribed, BIsSubscribedApp */
        else if (k == 4) r = (uintptr_t)"english";            /* GetCurrentGameLanguage */
        else if (k == 5) r = (uintptr_t)"english";            /* GetAvailableGameLanguages */
        else if (k == 15) r = 0;                              /* GetCurrentBetaName: false */
        else if (k == 19) r = 1;                              /* BIsAppInstalled */
        else if (k == 20) sret = 1;                           /* GetAppOwner */
    } else if (!strncmp(ifn, "STEAMUSERSTATS_INTERFACE_VERSION", 32)) {
        /* Slot layout verified against steam_api64.dll (SteamAPI_ISteamUserStats_*
         * thunks): 0 RequestCurrentStats, 5 GetAchievement(name, bool*),
         * 6 SetAchievement(name), 7 ClearAchievement(name),
         * 8 GetAchievementAndUnlockTime(name, bool*, uint32*), 9 StoreStats(),
         * 10 GetAchievementIcon(name), 11 GetAchievementDisplayAttribute(name, key),
         * 12 IndicateAchievementProgress(name, cur, max), 13 GetNumAchievements(),
         * 14 GetAchievementName(i).  This exe itself only calls #6 (0x1401da063 /
         * 0x1401dc2a1 / 0x1401dc3cc, and helper 0x140a3173a) and #9 (0x14076005e);
         * the query slots are answered honestly from achievements.txt so a game
         * build that syncs state first does not see zeros. */
        const char *nm = (const char *)(uintptr_t)c->rdx;
        if (k == 6) {                                         /* SetAchievement(name) */
            if (nm) w64_ach_note(nm);
            r = 1;
        } else if (k == 7) {                                  /* ClearAchievement(name) */
            if (nm) w64_ach_clear(nm);
            r = 1;
        } else if (k == 5) {                                  /* GetAchievement(name, bool*) */
            if (c->r8) wr8(c->r8, (uint8_t)ach_has(nm));
            r = 1;
        } else if (k == 8) {                                  /* GetAchievementAndUnlockTime */
            int on = ach_has(nm);
            if (c->r8) wr8(c->r8, (uint8_t)on);
            if (c->r9) wr32(c->r9, on ? (uint32_t)ach_when_of(nm) : 0);
            r = 1;
        } else if (k == 9) {                                  /* StoreStats() */
            w64_ach_store();
            r = 1;
        } else if (k == 10) {                                 /* GetAchievementIcon(name) */
            r = 0;
        } else if (k == 11) {                                 /* GetAchievementDisplayAttribute */
            r = (uintptr_t)"";                                /* (name, key) -> empty string */
        } else if (k == 12) {                                 /* IndicateAchievementProgress */
            r = 1;
        } else if (k == 13) {                                 /* GetNumAchievements() */
            r = W64_ACH_TOTAL;
        } else if (k == 14) {                                 /* GetAchievementName(i) */
            uint32_t idx = (uint32_t)c->rdx;
            r = (uintptr_t)(idx < W64_ACH_TOTAL ? w64_ach_names[idx] : "");
        } else if (k == 0) {                                  /* RequestCurrentStats() */
            r = 1;
        }
        us_log(k, c->rdx, c->r8, c->r9, r);
    }
    if (sret) { wr64(c->rdx, steamid); r = c->rdx; }
    if (!dup) w64_log("[steam] %s (rdx %#llx r8 %#llx) -> %#llx%s", n, (unsigned long long)c->rdx, (unsigned long long)c->r8,
                      (unsigned long long)r, sret ? " (CSteamID via rdx)" : "");
    RET(r);
}

static void SteamInternal_FindOrCreateUserInterface_(CPU *c)
{
    const char *ver = A(1) ? AS(1) : "?";
    if (!steam_fake()) RET(0);
    pthread_mutex_lock(&g_mu);
    for (int i = 0; i < g_nif; i++) if (!strcmp(g_if[i]->ver, ver)) { pthread_mutex_unlock(&g_mu); RET((uintptr_t)&g_if[i]->self_vptr); }
    iface_t *f = calloc(1, sizeof *f);
    snprintf(f->ver, sizeof f->ver, "%s", ver);
    for (int k = 0; k < NMETH; k++) {
        char *nm = malloc(96);
        snprintf(nm, 96, "%s#%d", ver, k);
        f->vtbl[k] = w64_hostfn(nm, method);
    }
    f->self_vptr = (uint64_t)(uintptr_t)f->vtbl;
    if (g_nif < 64) g_if[g_nif++] = f;
    pthread_mutex_unlock(&g_mu);
    w64_log("[steam] interface %s -> fake", ver);
    RET((uintptr_t)&f->self_vptr);
}

static const w64_export_t steam_exports[] = {
    { "steam_api64.dll", "SteamAPI_RestartAppIfNecessary", SteamAPI_RestartAppIfNecessary_ },
    { "steam_api64.dll", "SteamInternal_SteamAPI_Init", SteamInternal_SteamAPI_Init_ },
    { "steam_api64.dll", "SteamAPI_GetHSteamUser", SteamAPI_GetHSteamUser_ },
    { "steam_api64.dll", "SteamAPI_RunCallbacks", SteamAPI_RunCallbacks_ },
    { "steam_api64.dll", "SteamAPI_Shutdown", SteamAPI_Shutdown_ },
    { "steam_api64.dll", "SteamInternal_ContextInit", SteamInternal_ContextInit_ },
    { "steam_api64.dll", "SteamInternal_FindOrCreateUserInterface", SteamInternal_FindOrCreateUserInterface_ },
    { 0 }
};
__attribute__((constructor)) static void steam_init(void) { w64_register(steam_exports); }
