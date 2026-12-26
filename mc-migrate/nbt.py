"""Little-endian (Bedrock disk) NBT. A compound is an ordered list of [name, type, value],
so decode -> encode is byte-exact and tags this tool does not know are preserved."""
import struct

END, BYTE, SHORT, INT, LONG, FLOAT, DOUBLE, BARR, STR, LIST, COMP, IARR, LARR = range(13)
_FIX = {BYTE: "<b", SHORT: "<h", INT: "<i", LONG: "<q", FLOAT: "<4s", DOUBLE: "<8s"}

class NBTError(ValueError): pass

class _R:
    def __init__(self, b): self.b, self.i = b, 0
    def take(self, n):
        if n < 0 or self.i + n > len(self.b): raise NBTError("truncated NBT")
        s = self.b[self.i:self.i + n]; self.i += n; return s
    def num(self, f): return struct.unpack(f, self.take(struct.calcsize(f)))[0]
    def bstr(self): return self.take(self.num("<H"))

def _read(r, t, depth=0):
    if depth > 128: raise NBTError("NBT nested too deeply")
    if t in _FIX: return r.num(_FIX[t])
    if t == STR: return r.bstr()
    if t == BARR: return r.take(r.num("<i"))
    if t in (IARR, LARR):
        n = r.num("<i"); return r.take(n * (4 if t == IARR else 8))
    if t == LIST:
        et = r.num("<B"); n = r.num("<i")
        if n < 0 or n > len(r.b): raise NBTError("bad list length")
        return (et, [_read(r, et, depth + 1) for _ in range(n)])
    if t == COMP:
        out = []
        while True:
            et = r.num("<B")
            if et == END: return out
            name = r.bstr()
            out.append([name.decode("utf-8", "surrogateescape"), et, _read(r, et, depth + 1)])
    raise NBTError("unknown tag type %d" % t)

def loads(b):
    r = _R(b)
    t = r.num("<B")
    if t != COMP: raise NBTError("root is not a compound")
    name = r.bstr(); v = _read(r, COMP)
    if r.i != len(b): raise NBTError("trailing bytes after NBT root")
    return name, v

def _s(b): return struct.pack("<H", len(b)) + b

def _write(o, t, v):
    if t in _FIX: o.append(struct.pack(_FIX[t], v))
    elif t == STR: o.append(_s(v))
    elif t == BARR: o.append(struct.pack("<i", len(v)) + v)
    elif t in (IARR, LARR): o.append(struct.pack("<i", len(v) // (4 if t == IARR else 8)) + v)
    elif t == LIST:
        o.append(struct.pack("<Bi", v[0], len(v[1])))
        for x in v[1]: _write(o, v[0], x)
    elif t == COMP:
        for n, et, x in v:
            o.append(bytes([et]) + _s(n.encode("utf-8", "surrogateescape"))); _write(o, et, x)
        o.append(b"\0")

def dumps(root):
    name, v = root
    o = [bytes([COMP]) + _s(name)]; _write(o, COMP, v); return b"".join(o)

def get(comp, name):
    for n, t, v in comp:
        if n == name: return t, v
    return None
