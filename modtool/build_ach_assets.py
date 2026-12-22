#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Build the achievement catalog assets (0.4.50) from the local Steam client cache.

Inputs (Steam install on this PC):
  <steam>/appcache/stats/UserGameStatsSchema_<appid>.bin   binary KeyValues schema:
      apiname, localized names/descriptions, hidden flag, groupid, icon hashes
  <steam>/appcache/achievementscache/<appid>/<sha1(<icon>.jpg)>  JPEG icon bytes

Outputs:
  <assets>/ach/catalog.json
  <assets>/ach/i/<icon_hash>.jpg          (326 colored + 326 gray)

The launcher panel and the in-game unlock popup both read these assets; the
game itself reports unlocked apinames through our fake ISteamUserStats
(steam.c), stored in <user>/achievements.txt.
"""
import hashlib
import json
import os
import shutil
import struct
import sys

APPID = 686060
STEAM = r"E:/steam"
SCHEMA = os.path.join(STEAM, "appcache", "stats", "UserGameStatsSchema_%d.bin" % APPID)
ICONS = os.path.join(STEAM, "appcache", "achievementscache", str(APPID))
OUT = r"E:/game/mewgenics/dev/up023build/src/android/app/src/main/assets/ach"


def cstr(d, i):
    j = d.index(b"\0", i)
    return d[i:j].decode("utf-8", "replace"), j + 1


def parse(d, i):
    obj = {}
    while True:
        t = d[i]
        i += 1
        if t == 8:
            return obj, i
        key, i = cstr(d, i)
        if t == 0:
            v, i = parse(d, i)
        elif t == 1:
            v, i = cstr(d, i)
        elif t == 2:
            v = struct.unpack_from("<I", d, i)[0]
            i += 4
        elif t == 3:
            v = struct.unpack_from("<f", d, i)[0]
            i += 4
        elif t == 4:
            v = struct.unpack_from("<I", d, i)[0]
            i += 4
        elif t == 6:
            v = struct.unpack_from("<I", d, i)[0]
            i += 4
        elif t == 7:
            v = struct.unpack_from("<Q", d, i)[0]
            i += 8
        elif t == 10:
            v = struct.unpack_from("<q", d, i)[0]
            i += 8
        else:
            raise ValueError("unknown KV type %d at %#x (key %r)" % (t, i - 1, key))
        obj[key] = v


def main():
    raw = open(SCHEMA, "rb").read()
    root, end = parse(raw, 0)
    assert end == len(raw), (end, len(raw))
    game = root[str(APPID)]
    groups = {}
    for gid, gv in (game.get("groups") or {}).items():
        nm = gv.get("name") or {}
        groups[int(gid)] = nm.get("schinese") or nm.get("english") or ("Group %s" % gid)

    items = []
    for statk in sorted(game["stats"], key=lambda k: int(k)):
        sv = game["stats"][statk]
        bits = sv.get("bits") or {}
        for bitk in sorted(bits, key=lambda k: int(k)):
            bv = bits[bitk]
            disp = bv["display"]
            dn = disp.get("name") or {}
            dd = disp.get("desc") or {}
            name = dn.get("schinese") or dn.get("english") or bv["name"]
            desc = dd.get("schinese") or dd.get("english") or ""
            hidden = 1 if disp.get("hidden") else 0
            icon = (disp.get("icon") or "").split("/")[-1]
            gray = (disp.get("icon_gray") or "").split("/")[-1]
            icon = icon[:-4] if icon.endswith(".jpg") else icon
            gray = gray[:-4] if gray.endswith(".jpg") else gray
            g = int(bv.get("groupid") or 0)
            items.append({
                "id": bv["name"],
                "g": g,
                "n": name,
                "d": desc,
                "h": hidden,
                "i": icon,
                "ig": gray,
            })

    os.makedirs(os.path.join(OUT, "i"), exist_ok=True)
    missing = []
    copied = 0
    for it in items:
        for h in (it["i"], it["ig"]):
            src = os.path.join(ICONS, hashlib.sha1((h + ".jpg").encode()).hexdigest())
            dst = os.path.join(OUT, "i", h + ".jpg")
            if not os.path.exists(src):
                missing.append((it["id"], h))
                continue
            if not os.path.exists(dst) or os.path.getsize(dst) != os.path.getsize(src):
                shutil.copyfile(src, dst)
                copied += 1
    if missing:
        print("!! missing icons:", len(missing), missing[:5])
        sys.exit(1)

    # prune stale icons from earlier builds
    keep = set()
    for it in items:
        keep.add(it["i"] + ".jpg")
        keep.add(it["ig"] + ".jpg")
    for fn in os.listdir(os.path.join(OUT, "i")):
        if fn not in keep:
            os.remove(os.path.join(OUT, "i", fn))

    glist = [{"id": 0, "name": "Mewgenics"}]
    for gid in sorted(groups):
        glist.append({"id": gid, "name": groups[gid]})
    cat = {
        "app": APPID,
        "total": len(items),
        "groups": glist,
        "items": items,
    }
    with open(os.path.join(OUT, "catalog.json"), "w", encoding="utf-8", newline="\n") as f:
        json.dump(cat, f, ensure_ascii=False, separators=(",", ":"))
        f.write("\n")

    ids = [it["id"] for it in items]
    assert len(set(ids)) == len(ids)
    by_g = {}
    for it in items:
        by_g[it["g"]] = by_g.get(it["g"], 0) + 1
    print("items", len(items), "groups", {k: v for k, v in by_g.items()})
    print("hidden", sum(it["h"] for it in items), "max id len", max(len(i) for i in ids))
    print("icons copied", copied, "total files", len(os.listdir(os.path.join(OUT, "i"))))
    print("catalog bytes", os.path.getsize(os.path.join(OUT, "catalog.json")))


if __name__ == "__main__":
    main()
