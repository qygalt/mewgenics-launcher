import sys, os, zipfile

# 用法: so_swap.py <src.apk> <libdir> <out.unsigned.apk>
src, libdir, dst = sys.argv[1:4]
NEW = {}
for f in ('libmain.so', 'libSDL3.so'):
    p = os.path.join(libdir, f)
    if os.path.exists(p):
        NEW['lib/arm64-v8a/' + f] = open(p, 'rb').read()
print('替换:', ', '.join('%s %.1f MB' % (k, len(v) / 1048576.0) for k, v in NEW.items()))

zin = zipfile.ZipFile(src)
zout = zipfile.ZipFile(dst, 'w', zipfile.ZIP_DEFLATED, allowZip64=True)
n = 0
done = set()
for it in zin.infolist():
    name = it.filename
    if name.startswith('META-INF/') and (name.endswith('.SF') or name.endswith('.RSA')
                                         or name.endswith('.DSA') or name.endswith('.EC')
                                         or name == 'META-INF/MANIFEST.MF'):
        continue
    data = NEW.get(name, zin.read(name))
    zi = zipfile.ZipInfo(name, it.date_time)
    zi.compress_type = zipfile.ZIP_DEFLATED
    zout.writestr(zi, data)
    if name in NEW:
        done.add(name)
    n += 1
for name, data in NEW.items():
    if name in done:
        continue
    zi = zipfile.ZipInfo(name, (2026, 12, 4, 12, 0, 0))
    zi.compress_type = zipfile.ZIP_DEFLATED
    zout.writestr(zi, data)
    n += 1
    print('  + 新增', name)
zout.close()
print('repacked %d entries -> %s (%.1f MB)' % (n, dst, os.path.getsize(dst) / 1048576.0))
