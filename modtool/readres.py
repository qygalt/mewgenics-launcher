import struct, sys, os

p = r"E:\game\mewgenics\modtool\_extract\Mewgenics\resources.gpak"
want = sys.argv[1:] or ["shaders/water.shader"]
f = open(p, 'rb'); n = struct.unpack('<i', f.read(4))[0]
ents = []
off = 4
for i in range(n):
    l = struct.unpack('<h', f.read(2))[0]; path = f.read(l).decode('utf-8', 'replace'); size = struct.unpack('<i', f.read(4))[0]
    ents.append((path, size))
head = f.tell()
pos = head
offs = {}
for path, size in ents:
    offs[path] = pos
    pos += size
for path in want:
    if path not in offs:
        print("MISS", path); continue
    f.seek(offs[path]); data = f.read(dict(ents)[path])
    print("=" * 30, path, len(data))
    sys.stdout.write(data.decode('utf-8', 'replace'))
    print()
