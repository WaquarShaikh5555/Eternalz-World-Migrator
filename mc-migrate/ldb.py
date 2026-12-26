"""ctypes wrapper around libmcleveldb.so. Opening a LevelDB can rewrite its files,
so callers must only ever open scratch copies or a world they have just backed up."""
import ctypes as C, os

_P = C.c_void_p
_library_path = None
_library = None

def set_library(path):
    """Set the bundled Android library path; the CLI still defaults to this directory."""
    global _library_path, _library
    if path and os.path.isdir(path):
        path = os.path.join(path, "libmcleveldb.so")
    if path != _library_path:
        _library_path, _library = path, None

def _lib():
    global _library
    if _library is not None:
        return _library
    candidates = [
        _library_path,
        os.environ.get("MCLEVELDB_LIBRARY"),
        os.path.join(os.path.dirname(os.path.abspath(__file__)), "libmcleveldb.so"),
    ]
    for so in candidates:
        if so and os.path.isfile(so):
            try:
                L = C.CDLL(so)
            except OSError as e:
                raise OSError("could not load bundled libmcleveldb.so: %s" % e) from e
            break
    else:
        # Android can also resolve an already-loaded native library by SONAME.
        try:
            L = C.CDLL("libmcleveldb.so")
        except OSError as e:
            raise OSError("libmcleveldb.so missing. Run sh build.sh for the CLI, or reinstall the Android app.") from e
    L.mc_open.restype = _P; L.mc_open.argtypes = [C.c_char_p, C.POINTER(_P)]
    L.mc_close.argtypes = [_P]
    L.mc_iter.restype = _P; L.mc_iter.argtypes = [_P]
    L.mc_iter_next.argtypes = [_P] + [C.POINTER(_P), C.POINTER(C.c_size_t)] * 2
    L.mc_iter_free.argtypes = [_P]
    L.mc_batch.restype = _P
    L.mc_batch_put.argtypes = [_P, C.c_char_p, C.c_size_t, C.c_char_p, C.c_size_t]
    L.mc_write.argtypes = [_P, _P, C.POINTER(_P)]
    L.mc_free.argtypes = [_P]
    _library = L
    return L

class DB:
    def __init__(self, path):
        self.L = _lib(); err = _P()
        self.h = self.L.mc_open(os.fsencode(path), C.byref(err))
        if not self.h:
            message = C.string_at(err).decode(errors="replace") if err else "unknown LevelDB error"
            if err: self.L.mc_free(err)
            raise IOError("cannot open %s: %s" % (path, message))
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
            message = C.string_at(err).decode(errors="replace") if err else "unknown LevelDB error"
            if err: self.L.mc_free(err)
            raise IOError("write failed: " + message)
    def close(self):
        if self.h: self.L.mc_close(self.h); self.h = None
    def __enter__(self): return self
    def __exit__(self, *a): self.close()
