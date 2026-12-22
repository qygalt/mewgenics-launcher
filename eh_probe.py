"""Throw-site probe: what was thrown, and does the throwing function even declare
a matching catch?

    python eh_probe.py <exe> <rip-va> <throwinfo-va>

Parses the PE by hand (no pefile here): .pdata lookup for the function that owns
the throwing return address, its C++ EH funcinfo (try/catch ip map + handler
array), and the ThrowInfo the guest handed to _CxxThrowException so we can print
the type name that was thrown.
"""
import struct
import sys


class PE:
    def __init__(self, path):
        self.d = open(path, 'rb').read()
        d = self.d
        pe = struct.unpack_from('<I', d, 0x3c)[0]
        assert d[pe:pe + 4] == b'PE\0\0', 'not a PE'
        self.nsec = struct.unpack_from('<H', d, pe + 6)[0]
        self.opt = struct.unpack_from('<H', d, pe + 20)[0]
        self.opthdr = pe + 24
        self.magic = struct.unpack_from('<H', d, self.opthdr)[0]
        self.image_base = struct.unpack_from('<Q', d, self.opthdr + 24)[0]
        self.dirs = self.opthdr + (0x70 if self.magic == 0x20b else 0x60)
        self.secs = []
        s = self.opthdr + self.opt
        for i in range(self.nsec):
            e = s + i * 40
            name = d[e:e + 8].rstrip(b'\0').decode('latin1')
            vsz, va, rsz, raw = struct.unpack_from('<IIII', d, e + 8)
            self.secs.append((name, va, vsz, raw, rsz))

    def off(self, rva):
        for name, va, vsz, raw, rsz in self.secs:
            if va <= rva < va + max(vsz, rsz):
                return raw + (rva - va)
        raise ValueError('rva %#x not mapped' % rva)

    def u8(self, va):
        return self.d[self.off(va - self.image_base)]

    def u32(self, va):
        return struct.unpack_from('<I', self.d, self.off(va - self.image_base))[0]

    def i32(self, va):
        return struct.unpack_from('<i', self.d, self.off(va - self.image_base))[0]

    def u16(self, va):
        return struct.unpack_from('<H', self.d, self.off(va - self.image_base))[0]

    def cstr(self, va):
        o = self.off(va - self.image_base)
        end = self.d.index(b'\0', o)
        return self.d[o:end].decode('latin1')

    def dir(self, i):
        rva, size = struct.unpack_from('<II', self.d, self.dirs + i * 8)
        return rva, size


def pdata_find(pe, rva_pc):
    rva, size = pe.dir(3)                      # IMAGE_DIRECTORY_ENTRY_EXCEPTION
    n = size // 12
    lo, hi = 0, n - 1
    while lo <= hi:
        m = (lo + hi) // 2
        e = rva + m * 12
        b, en = pe.u32(pe.image_base + e), pe.u32(pe.image_base + e + 4)
        if rva_pc < b:
            hi = m - 1
        elif rva_pc >= en:
            lo = m + 1
        else:
            return b, en, pe.u32(pe.image_base + e + 8)
    return None


def unwind_codes(pe, unwind_va):
    """Decode the UNWIND_INFO prologue so we can say how many bytes the frame is."""
    ver_flags = pe.u8(unwind_va)
    ncodes = pe.u8(unwind_va + 1)
    frame = pe.u8(unwind_va + 2)
    return ver_flags, ncodes, frame * 16


def eh_info(pe, unwind_va):
    ver_flags, ncodes, fsz = unwind_codes(pe, unwind_va)
    if not ver_flags & 0x08:
        return None, fsz
    # UNWIND_INFO header + codes (rounded to dword pairs) + aligned handler RVA
    hd = unwind_va + 4 + (((ncodes + 1) & ~1) * 2)
    handler_rva = pe.u32(hd)
    rva = pe.u32(hd + 4)
    if not rva:
        return None, fsz
    base = pe.image_base + rva
    fi = dict(magic=pe.u32(base), max_state=pe.i32(base + 4),
              unwind_map=pe.i32(base + 8), n_try=pe.i32(base + 12),
              try_map=pe.i32(base + 16), n_ip=pe.i32(base + 20),
              ip_map=pe.i32(base + 24))
    fi['handler_rva'] = handler_rva
    return fi, fsz


def td_name(pe, td_va):
    if not td_va:
        return None
    return pe.cstr(td_va + 16)


def throw_types(pe, ti_va):
    n = pe.u32(ti_va + 12)                     # pCatchableTypeArray is a VA? no, RVA
    attr = pe.u32(ti_va)
    out = []
    # pCatchableTypeArray is stored as RVA in a release image
    for as_rva in (True, False):
        try:
            arr = pe.image_base + n if as_rva else n
            cnt = pe.u32(arr)
            if not 0 < cnt < 32:
                continue
            for i in range(cnt):
                ct = pe.image_base + pe.u32(arr + 4 + 4 * i)
                name = td_name(pe, pe.image_base + pe.u32(ct + 4))
                size = pe.u32(ct + 0x14)
                out.append((name, size))
            if out:
                return attr, out
        except Exception:
            out = []
    return attr, out


def main():
    exe, rip, ti = sys.argv[1], int(sys.argv[2], 0), int(sys.argv[3], 0)
    pe = PE(exe)
    print('image base %#x' % pe.image_base)
    rva = rip - pe.image_base
    print('\nthrow return address %#x (rva %#x)' % (rip, rva))
    hit = pdata_find(pe, rva)
    if not hit:
        print('  !! not inside any .pdata function (leaf / no unwind info)')
    else:
        b, en, uw = hit
        print('  function %#x .. %#x  size %#x' % (pe.image_base + b, pe.image_base + en, en - b))
        print('  offset inside it  %#x' % (rva - b))
        fi, fsz = eh_info(pe, pe.image_base + uw)
        print('  frame size %d bytes; unwind %s' % (fsz, 'yes' if fi else 'no C++ EH data'))
        if fi:
            print('  funcinfo magic %#x  states %d  tries %d  ips %d  handler %#x'
                  % (fi['magic'], fi['max_state'], fi['n_try'], fi['n_ip'], fi['handler_rva']))
            for t in range(fi['n_try']):
                e = pe.image_base + fi['try_map'] + 20 * t
                lo, hi = pe.i32(e), pe.i32(e + 4)
                nc = pe.i32(e + 12)
                ha = pe.i32(e + 16)
                print('    try %d: states %d..%d  catches %d' % (t, lo, hi, nc))
                for k in range(nc):
                    ce = pe.image_base + ha + 20 * k
                    td = pe.u32(ce + 4)
                    h = pe.u32(ce + 12)
                    print('      catch %d: type %-40s handler %#x  objoff %#x'
                          % (k, td_name(pe, pe.image_base + td) if td else 'catch(...)',
                             h, pe.u32(ce + 8)))
    print('\nThrowInfo %#x' % ti)
    attr, types = throw_types(pe, ti)
    print('  attributes %#x' % attr)
    for name, size in types:
        print('  catchable type: %-46s size %d' % (name, size))


if __name__ == '__main__':
    main()
