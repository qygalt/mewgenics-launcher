# -*- coding: utf-8 -*-
"""把 Mewgenics.exe + resources.gpak 打成一个 zip，供手机端「导入游戏数据」用。

为什么要打包：启动器的导入接口是 OPEN_DOCUMENT_TREE（选目录），并且要求
目录里同时有 Mewgenics.exe 和 resources.gpak。只给一个 gpak 文件是导不进去的，
所以交付物做成「解压出来就是一个能直接选的文件夹」。

zip 而不是 rar：Windows 资源管理器、安卓各家文件管理器都能直接解，不用装第三方。
5 GB 超过 4 GB，必须 allowZip64。

用法：
    python -X utf8 dev/modtool/pack_zip.py <exe> <gpak> <输出zip>
"""
import os
import sys
import time
import zlib
import zipfile

CHUNK = 8 << 20          # 8 MB 一块，写 zip 时按块喂，顺便算 CRC
LEVEL = 1                # 压缩级别：1 够用且快，gpak 里多是已压过的贴图/SWF

# 塞进包里的说明，带 BOM，Windows 记事本直接打开不乱码
README = """Mewgenics 手机版 —— 数据包怎么用

1. 把这个压缩包解压，得到一个 Mewgenics 文件夹，里面有两个文件：
   Mewgenics.exe      22 MB
   resources.gpak     5.13 GB

2. 把整个 Mewgenics 文件夹拷到手机上（数据线选「文件传输」，或网盘）。

3. 打开启动器，点「导入游戏数据」，进到那个 Mewgenics 文件夹里面，
   点「使用此文件夹」，等它拷完（约 5 GB，几分钟）。

注意：
- 导入时选的是「文件夹」，不是文件。启动器必须同时看到 exe 和 gpak。
- 只放 resources.gpak 进去，会一直显示「尚未导入游戏数据」。
- 如果手机上原来就有一份 gpak，先把它删掉再导入。启动器遇到「同名且大小
  相同」的文件会跳过不拷，而这份包和原版大小一模一样，会被静默跳过。
- 别卸载 App、别「清除数据」，那会把存档一起清掉。

这个包和原版的差别只有两处：噪点 shader（画面不再一会糊一会清）、
中文文本（修了 6 处标签错位，见下）。

关于中文文本，有一点要说清楚：中文原文里那些看不见的「零宽空格」是游戏的
换行点，不能删。删了整段会挤成一行、字号被压得很小。所以这次一个都没动，
只修了 6 条 BOSS 台词 / NPC 对话里闭合错位的标签。
"""


def zip_one(zf, name, path, level):
    size = os.path.getsize(path)
    mtime = time.localtime(os.path.getmtime(path))[:6]
    zi = zipfile.ZipInfo(name, date_time=mtime)
    zi.compress_type = zipfile.ZIP_DEFLATED
    zi.external_attr = 0o644 << 16
    crc = 0
    done = 0
    t0 = time.time()
    with open(path, "rb") as src, zf.open(zi, "w", force_zip64=size > 0xFFFFFFFF) as dst:
        while True:
            buf = src.read(CHUNK)
            if not buf:
                break
            crc = zlib.crc32(buf, crc)
            dst.write(buf)
            done += len(buf)
            if done % (256 << 20) < CHUNK:
                el = time.time() - t0
                print("  %s  %.0f%%  %.0f MB  %.1f MB/s"
                      % (name, done * 100.0 / size, done / 1048576.0,
                         done / 1048576.0 / max(el, .001)), flush=True)
    el = time.time() - t0
    print("  %s  完成 %d 字节  用时 %.0fs  CRC %08x"
          % (name, size, el, crc & 0xFFFFFFFF), flush=True)
    return crc & 0xFFFFFFFF


def main():
    if len(sys.argv) < 4:
        print(__doc__)
        return 2
    exe, gpak, out = sys.argv[1], sys.argv[2], sys.argv[3]
    for p in (exe, gpak):
        if not os.path.isfile(p):
            print("缺少文件:", p)
            return 2
    if os.path.exists(out):
        os.remove(out)

    want = {}
    t0 = time.time()
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED, allowZip64=True,
                         compresslevel=LEVEL) as zf:
        want["Mewgenics/Mewgenics.exe"] = zip_one(zf, "Mewgenics/Mewgenics.exe", exe, LEVEL)
        want["Mewgenics/resources.gpak"] = zip_one(zf, "Mewgenics/resources.gpak", gpak, LEVEL)
        body = ("\ufeff" + README).encode("utf-8")
        zi = zipfile.ZipInfo("Mewgenics/使用说明.txt", date_time=time.localtime()[:6])
        zi.compress_type = zipfile.ZIP_DEFLATED
        zi.external_attr = 0o644 << 16
        zf.writestr(zi, body)
        want["Mewgenics/使用说明.txt"] = zlib.crc32(body) & 0xFFFFFFFF

    # 回读校验：每条记录的 CRC 必须和写入时算出来的一致
    ok = True
    with zipfile.ZipFile(out) as zf:
        bad = zf.testzip()
        if bad:
            print("!! 损坏条目:", bad)
            ok = False
        for zi in zf.infolist():
            exp = want.get(zi.filename)
            got = zi.CRC & 0xFFFFFFFF
            same = (exp is None) or (exp == got)
            print("  %-28s %12d B  压缩后 %12d B  CRC %08x  %s"
                  % (zi.filename, zi.file_size, zi.compress_size, got,
                     "OK" if same else "不一致(期望 %08x)" % exp))
            ok = ok and same
            if exp is not None:
                want.pop(zi.filename, None)
    if want:
        print("!! 缺少条目:", list(want))
        ok = False
    print("总用时 %.0fs  文件 %d 字节  校验 %s"
          % (time.time() - t0, os.path.getsize(out), "通过" if ok else "失败"))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
