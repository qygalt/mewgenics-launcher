/*
 * mewpre.c - libmewpre.so, loaded by System.loadLibrary("mewpre") BEFORE "SDL3".
 *
 * Why this exists (Huawei Mate 60 Pro / ALN-AL10, Kirin 9000s, Maleoon 910):
 * libSDL3.so is linked against libGLESv2.so / libGLESv1_CM.so, so the linker loads the
 * vendor GPU driver in SDLActivity.loadLibraries().  Its constructor then maps a 4 GiB
 * rw-s window of /dev/hvgr0 at 0x100000000..0x200000000, which swallows the guest image's
 * preferred base 0x140000000.  The kernel there refuses MAP_FIXED over that window and
 * MAP_FIXED_NOREPLACE reports EEXIST, so the image cannot be loaded at all
 * ("[map] image at 0x140000000 FAILED ... noreplace=File exists hint=misplaced fixed=failed").
 *
 * Reserving the image range first makes the driver's window land somewhere else (the
 * driver asks for that address only as a hint when it is free).  w64_load finds this
 * reservation still anonymous, unmaps it and maps the image normally.  The outcome is
 * written to W64_PRELOAD_NOTE / W64_PRELOAD_RESERVED for runtime.log, so the next player
 * log says exactly what happened.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>

#ifndef MAP_FIXED_NOREPLACE
#define MAP_FIXED_NOREPLACE 0x100000
#endif
#ifndef MAP_NORESERVE
#define MAP_NORESERVE 0x4000
#endif

/* Preferred image base of Mewgenics.exe and its SizeOfImage (0x15b4000) rounded up. */
#define PRE_WANT 0x140000000ull
#define PRE_LEN  0x1600000ull

__attribute__((constructor)) static void mewpre_reserve(void)
{
    char note[1024];
    size_t o = 0;

    errno = 0;
    void *p = mmap((void *)(uintptr_t)PRE_WANT, (size_t)PRE_LEN, PROT_NONE,
                   MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE | MAP_FIXED_NOREPLACE, -1, 0);
    if (p == (void *)(uintptr_t)PRE_WANT) {
        o += (size_t)snprintf(note + o, sizeof note - o, "reserved 0x%llx+0x%llx before SDL3",
                              (unsigned long long)PRE_WANT, (unsigned long long)PRE_LEN);
        char rsv[64];
        snprintf(rsv, sizeof rsv, "%llx:%llx", (unsigned long long)PRE_WANT, (unsigned long long)PRE_LEN);
        setenv("W64_PRELOAD_RESERVED", rsv, 1);
    } else {
        int e = errno;
        if (p != MAP_FAILED) {
            munmap(p, (size_t)PRE_LEN);
            o += (size_t)snprintf(note + o, sizeof note - o, "reserve landed elsewhere (0x%llx) and was dropped",
                                  (unsigned long long)(uintptr_t)p);
        } else {
            o += (size_t)snprintf(note + o, sizeof note - o, "reserve FAILED errno=%d(%s) -> image base already taken before SDL3",
                                  e, e ? strerror(e) : "?");
        }
    }

    /* What owns the range right now (and where /dev/hvgr0 sits, if it is already there)?
     * Only a few short lines, read once. */
    {
        FILE *m = fopen("/proc/self/maps", "r");
        if (m) {
            char line[512];
            int hits = 0, hv = 0;
            while (fgets(line, sizeof line, m)) {
                unsigned long long a = 0, b = 0;
                if (sscanf(line, "%llx-%llx", &a, &b) != 2) continue;
                int in = (b > PRE_WANT && a < PRE_WANT + PRE_LEN);
                int is_h = strstr(line, "hvgr") != NULL;
                if (is_h) hv++;
                if ((in || is_h) && hits < 3) {
                    line[strcspn(line, "\r\n")] = 0;
                    const char *q = strchr(line, '/');          /* keep only from the path on */
                    o += (size_t)snprintf(note + o, sizeof note - o, " | %s%s%s",
                                          in ? "overlap " : "", is_h ? "hvgr " : "", q ? q : "anon");
                    hits++;
                }
            }
            fclose(m);
            if (!hv) o += (size_t)snprintf(note + o, sizeof note - o, " | no hvgr mapping yet");
        } else {
            o += (size_t)snprintf(note + o, sizeof note - o, " | /proc/self/maps unavailable");
        }
    }
    setenv("W64_PRELOAD_NOTE", note, 1);
}
