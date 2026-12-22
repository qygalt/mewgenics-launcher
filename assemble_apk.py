import sys, os, zipfile

src, dex, libdir, dst = sys.argv[1:5]

zin = zipfile.ZipFile(src)
zout = zipfile.ZipFile(dst, 'w', zipfile.ZIP_DEFLATED, allowZip64=True)
n = 0
for it in zin.infolist():
    if it.filename.startswith('META-INF/'):
        continue
    zi = zipfile.ZipInfo(it.filename, it.date_time)
    # resources.arsc 必须 STORED（Android 11+ 强制）：被压缩会 INSTALL_PARSE_FAILED
    zi.compress_type = (zipfile.ZIP_STORED if it.filename == 'resources.arsc'
                        else zipfile.ZIP_DEFLATED)
    zout.writestr(zi, zin.read(it.filename))
    n += 1

zi = zipfile.ZipInfo('classes.dex', (2026, 12, 4, 12, 0, 0))
zi.compress_type = zipfile.ZIP_DEFLATED
zout.writestr(zi, open(dex, 'rb').read())
n += 1

for f in sorted(os.listdir(libdir)):
    if not f.endswith('.so'):
        continue
    p = os.path.join(libdir, f)
    zi = zipfile.ZipInfo('lib/arm64-v8a/' + f, (2026, 12, 4, 12, 0, 0))
    zi.compress_type = zipfile.ZIP_DEFLATED
    zout.writestr(zi, open(p, 'rb').read())
    n += 1
    print('  + lib/arm64-v8a/%s  %.1f MB' % (f, os.path.getsize(p) / 1048576.0))

zout.close()
print('assembled %d entries -> %s (%.1f MB)' % (n, dst, os.path.getsize(dst) / 1048576.0))
