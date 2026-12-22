import struct, sys, collections

p = sys.argv[1] if len(sys.argv) > 1 else r"E:\game\mewgenics\modtool\_extract\Mewgenics\resources.gpak"
f = open(p, "rb")
n = struct.unpack("<i", f.read(4))[0]
ents = []
for i in range(n):
    l = struct.unpack("<h", f.read(2))[0]
    path = f.read(l).decode("utf-8", "replace")
    size = struct.unpack("<i", f.read(4))[0]
    ents.append((path, size))
head = f.tell()
print("count", n, "header", head)
top = collections.Counter(x[0].split("/")[0] for x in ents)
for k, v in top.most_common(40):
    print(f"{k:24s} {v}")
print("---- water/tex matches ----")
for path, size in ents:
    lp = path.lower()
    if "water" in lp or "ocean" in lp or "sea" in lp or "liquid" in lp:
        print(f"{size:10d}  {path}")
