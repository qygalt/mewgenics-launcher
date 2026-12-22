/*
 * android_main.c - SDL3 entry on Android. SDLActivity calls SDL_main on its SDLThread with
 * the arguments MewActivity.getArguments() returns: <game dir> <user dir>.
 *
 * Debug switches come from the system property debug.mew.env ("W64_TRACE=1;W64_GLCHECK=1").
 */
#define _GNU_SOURCE
#include "w64.h"
#include "w64_build.h"
#include <SDL3/SDL.h>
#include <android/log.h>
#include <jni.h>
#include <pthread.h>
#include <sys/stat.h>
#include <sys/system_properties.h>
#include <time.h>
#include <unistd.h>

extern int w64_gles, w64_glcheck;
void w64_set_mouse_mode(int mode);
int  w64_get_mouse_mode(void);
void w64_set_middle_hold(int on);
int  w64_get_middle_hold(void);

JNIEXPORT void JNICALL Java_ch_plum_mewgenics_MewActivity_nativeSetMouseMode(JNIEnv *e, jclass c, jint m) { (void)e; (void)c; w64_set_mouse_mode((int)m); }
JNIEXPORT jint JNICALL Java_ch_plum_mewgenics_MewActivity_nativeGetMouseMode(JNIEnv *e, jclass c)         { (void)e; (void)c; return (jint)w64_get_mouse_mode(); }
JNIEXPORT void JNICALL Java_ch_plum_mewgenics_MewActivity_nativeSetMiddleHold(JNIEnv *e, jclass c, jboolean on) { (void)e; (void)c; w64_set_middle_hold(on ? 1 : 0); }
JNIEXPORT jboolean JNICALL Java_ch_plum_mewgenics_MewActivity_nativeGetMiddleHold(JNIEnv *e, jclass c)    { (void)e; (void)c; return w64_get_middle_hold() ? JNI_TRUE : JNI_FALSE; }

/* ---- 调试控制台（0.4.44）：JNI -> console_bridge.c -> game's DebugConsole::execute ---- */
int w64_console_exec(const char *cmd, char *out, size_t outcap, int timeout_ms);
int w64_console_ready(void);

static void jstr_to_utf8(JNIEnv *e, jstring js, char *dst, size_t cap)
{
    dst[0] = 0;
    if (!js) return;
    const char *s = (*e)->GetStringUTFChars(e, js, NULL);
    if (!s) return;
    size_t n = strlen(s);
    if (n >= cap) n = cap - 1;
    memcpy(dst, s, n);
    dst[n] = 0;
    (*e)->ReleaseStringUTFChars(e, js, s);
}

/* NewStringUTF wants modified UTF-8: drop 4-byte sequences (emoji), stray continuation
 * bytes and control characters; keep ASCII, '\n' and valid 2/3-byte UTF-8. */
static void jstr_sanitize(char *s)
{
    unsigned char *p = (unsigned char *)s, *o = p;
    while (*p) {
        unsigned char c = *p;
        if (c == '\n' || (c >= 0x20 && c < 0x7f)) { *o++ = (char)c; p++; continue; }
        if (c < 0x80) { *o++ = ' '; p++; continue; }
        int n = (c >= 0xC2 && c <= 0xDF) ? 2 : (c >= 0xE0 && c <= 0xEF) ? 3 : 0;
        if (n) {
            int ok = 1;
            for (int k = 1; k < n; k++) if ((p[k] & 0xC0) != 0x80) { ok = 0; break; }
            if (ok) { for (int k = 0; k < n; k++) *o++ = (char)p[k]; p += n; continue; }
        }
        *o++ = '?';
        p++;
    }
    *o = 0;
}

JNIEXPORT jstring JNICALL Java_ch_plum_mewgenics_MewActivity_nativeConsoleExec(JNIEnv *e, jclass c, jstring jcmd)
{
    (void)c;
    char cmd[480];
    jstr_to_utf8(e, jcmd, cmd, sizeof cmd);
    char *s = cmd;
    while (*s == ' ' || *s == '\t' || *s == '\r' || *s == '\n') s++;
    size_t n = strlen(s);
    while (n && (s[n - 1] == ' ' || s[n - 1] == '\t' || s[n - 1] == '\r' || s[n - 1] == '\n')) s[--n] = 0;
    if (!n) return (*e)->NewStringUTF(e, "");
    char out[16384];
    w64_console_exec(s, out, sizeof out, 5000);
    jstr_sanitize(out);
    return (*e)->NewStringUTF(e, out);
}

JNIEXPORT jboolean JNICALL Java_ch_plum_mewgenics_MewActivity_nativeConsoleReady(JNIEnv *e, jclass c)
{
    (void)e; (void)c;
    return w64_console_ready() ? JNI_TRUE : JNI_FALSE;
}

/* ---- 成就弹窗（0.4.50）：steam.c 拦到 SetAchievement 后把新解锁的 api 名排进队列，
 * MewActivity 定时调这里取一条（没有就返回 null）。返回的都是 ASCII 的 api 名
 * （如 class_unlock_fighter_ability），NewStringUTF 直接可用。 ---- */
int w64_ach_pop(char *out, size_t cap);

JNIEXPORT jstring JNICALL Java_ch_plum_mewgenics_MewActivity_nativeAchievementPoll(JNIEnv *e, jclass c)
{
    (void)c;
    char id[128];
    if (!w64_ach_pop(id, sizeof id)) return NULL;
    return (*e)->NewStringUTF(e, id);
}

void w64_shutdown(int code)
{
    w64_log("[android] exit %d", code);
    _exit(code);
}

static void env_from_property(void)
{
    char v[PROP_VALUE_MAX] = "";
    __system_property_get("debug.mew.env", v);
    if (!v[0]) return;
    char *save = NULL;
    for (char *t = strtok_r(v, ";", &save); t; t = strtok_r(NULL, ";", &save)) {
        char *eq = strchr(t, '=');
        if (!eq) continue;
        *eq = 0;
        setenv(t, eq + 1, 1);
        __android_log_print(ANDROID_LOG_INFO, "mew", "env %s=%s", t, eq + 1);
    }
}

static char g_exe[1100];
static int g_rc;

/* 镜像加载失败时留一张便条给启动器：装的是旧包（HarmonyOS 上 MAP_FIXED_NOREPLACE 返回
 * EEXIST，0.4.5 及以前没有降级链，直接 `cannot map the image at its preferred base`），
 * 或者游戏目录里的 exe 被换过。玩家只看到「闪一下就回桌面」，日志也没人看，所以把这句
 * 原因写进 user/load_failed.txt，下次启动器起来时用对话框说清楚。 */
static void note_load_failure(const char *why)
{
    char p[1200];
    snprintf(p, sizeof p, "%s/load_failed.txt", w64_userdir);
    FILE *f = fopen(p, "w");
    if (!f) return;
    fprintf(f, "%s (code %d)\n%s\n", W64_BUILD_NAME, W64_BUILD_CODE, why ? why : "");
    fclose(f);
}

static void *game_thread(void *arg)
{
    (void)arg;
    w64_install_crash_handler();     /* ... the alt stack is per thread, so also here */
    if (w64_load(g_exe)) {
        w64_log("[android] cannot load %s", g_exe);
        note_load_failure("cannot map/parse the game image");
        g_rc = 2; return NULL;
    }
    g_rc = w64_run_entry();
    return NULL;
}

__attribute__((visibility("default"))) int SDL_main(int argc, char *argv[])
{
    env_from_property();
    snprintf(w64_gamedir, sizeof w64_gamedir, "%s", argc > 1 ? argv[1] : "/sdcard/Android/data/ch.plum.mewgenics/files/game");
    snprintf(w64_userdir, sizeof w64_userdir, "%s", argc > 2 ? argv[2] : "/sdcard/Android/data/ch.plum.mewgenics/files/user");
    mkdir(w64_userdir, 0777);
    char logp[1200];
    snprintf(logp, sizeof logp, "%s/runtime.log", w64_userdir);
    /* Keep the previous session instead of deleting it: a hang produces its
     * evidence only in that session's log, and the user has to force-stop and
     * relaunch to export it. Without this the evidence is gone before they can. */
    { char prev[1300];
      snprintf(prev, sizeof prev, "%s/runtime.prev.log", w64_userdir);
      if (access(logp, F_OK) == 0) rename(logp, prev); }
    setenv("W64_LOGFILE", logp, 0);
    w64_install_crash_handler();     /* signal dispositions are process-wide ... */
    { /* session separator in the append-only copy */
      char mark[1600];
      time_t now = time(NULL);
      struct tm tmv;
      localtime_r(&now, &tmv);
      snprintf(mark, sizeof mark, "\n======== run %04d-%02d-%02d %02d:%02d:%02d ========",
               tmv.tm_year + 1900, tmv.tm_mon + 1, tmv.tm_mday,
               tmv.tm_hour, tmv.tm_min, tmv.tm_sec);
      w64_log("%s", mark);
    }
    if (getenv("W64_TRACE")) w64_trace = atoi(getenv("W64_TRACE"));
    if (getenv("W64_GLCHECK")) w64_glcheck = 1;
    w64_gles = 1;
    /* 日志第二行就把「跑的是哪个包」钉死：旧包的 runtime.log 里没有 [app] 行，
     * 之前出过「三家三份日志、一份旧包一份更旧」这种只能靠体积猜版本的局面。 */
    w64_log("[build] Mewgenics 安卓版 %s (code %d) · 编译 %s",
            W64_BUILD_NAME, W64_BUILD_CODE, W64_BUILD_STAMP);
    if (chdir(w64_gamedir)) {}
    snprintf(g_exe, sizeof g_exe, "%s/Mewgenics.exe", w64_gamedir);
    w64_log("[android] game %s user %s", w64_gamedir, w64_userdir);
    SDL_SetHint(SDL_HINT_ORIENTATIONS, "LandscapeLeft LandscapeRight");
    /* the lifted code keeps every guest call as a host frame: big stack */
    pthread_attr_t at;
    pthread_attr_init(&at);
    pthread_attr_setstacksize(&at, 256u << 20);
    pthread_t th;
    if (pthread_create(&th, &at, game_thread, NULL)) { w64_log("[android] pthread_create failed"); return 1; }
    pthread_join(th, NULL);
    w64_log("[android] game returned %d", g_rc);
    return g_rc;
}
