"""ctypes wrapper around libmcleveldb.so. Opening a LevelDB can rewrite its files,
so callers must only ever open scratch copies or a world they have just backed up."""
import ctypes as C, os

_P = C.c_void_p
_L = None
def _lib():
    global _L
    if _L is not None:
        return _L
    # Android app build: the NDK builds libmcleveldb.so into the APK's
    # arm64-v8a library directory, so load it by soname from the app bundle.
    # Desktop/Termux build (build.sh): fall back to the .so next to this file.
    here = os.path.join(os.path.dirname(os.path.abspath(__file__)), "libmcleveldb.so")
    L, errors = None, []
    for cand in ("libmcleveldb.so", here):
        try:
            L = C.CDLL(cand); break
        except OSError as e:
            errors.append("%s: %s" % (cand, e))
    if L is None:
        raise RuntimeError("libmcleveldb.so could not be loaded from the app bundle "
                           "(desktop fallback next to ldb.py also failed: %s)" % "; ".join(errors))
    L.mc_open.restype = _P; L.mc_open.argtypes = [C.c_char_p, C.POINTER(_P)]
    L.mc_close.argtypes = [_P]
    L.mc_iter.restype = _P; L.mc_iter.argtypes = [_P]
    L.mc_iter_next.argtypes = [_P] + [C.POINTER(_P), C.POINTER(C.c_size_t)] * 2
    L.mc_iter_free.argtypes = [_P]
    L.mc_batch.restype = _P
    L.mc_batch_put.argtypes = [_P, C.c_char_p, C.c_size_t, C.c_char_p, C.c_size_t]
    L.mc_write.argtypes = [_P, _P, C.POINTER(_P)]
    L.mc_free.argtypes = [_P]
    _L = L
    return L

class DB:
    def __init__(self, path):
        self.L = _lib(); err = _P()
        self.h = self.L.mc_open(os.fsencode(path), C.byref(err))
        if not self.h:
            raise IOError("cannot open %s: %s" % (path, C.string_at(err).decode()))
    def items(self):
        it = self.L.mc_iter(self.h)
        try:
            k, v, kl, vl = _P(), _P(), C.c_size_t(), C.c_size_t()
            while True:
                r = self.L.mc_iter_next(it, C.byref(k), C.byref(kl), C.byref(v), C.byref(vl))
                if r == 0: return
                if r < 0: raise IOError("LevelDB iteration failed (corrupt database?)")
                yield C.string_at(k, kl.value), C.string_at(v, vl.value)
        finally:
            self.L.mc_iter_free(it)
    def write(self, puts):
        """Atomic, fsync'd write of {key: value}. No delete operation exists on purpose."""
        b = self.L.mc_batch()
        for k, v in puts.items():
            self.L.mc_batch_put(b, k, len(k), v, len(v))
        err = _P()
        if self.L.mc_write(self.h, b, C.byref(err)):
            raise IOError("write failed: " + C.string_at(err).decode())
    def close(self):
        if self.h: self.L.mc_close(self.h); self.h = None
    def __enter__(self): return self
    def __exit__(self, *a): self.close()
