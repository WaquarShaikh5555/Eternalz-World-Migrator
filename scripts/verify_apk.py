#!/usr/bin/env python3
"""Fail CI unless the APK contains the actual arm64 Mojang LevelDB native library."""
from pathlib import Path
import hashlib
import struct
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[1]


def main(path):
    apk = Path(path)
    if not apk.is_file(): raise SystemExit("APK missing: " + str(apk))
    with zipfile.ZipFile(apk) as z:
        names = set(z.namelist())
        native = "lib/arm64-v8a/libmcleveldb.so"
        if native not in names: raise SystemExit("APK does not contain " + native)
        if any(n.startswith("lib/") and not n.startswith("lib/arm64-v8a/") for n in names):
            raise SystemExit("APK unexpectedly contains a non-arm64 native library")
        data = z.read(native)
        if len(data) < 20 or data[:4] != b"\x7fELF" or data[4] != 2 or data[5] != 1:
            raise SystemExit("libmcleveldb.so is not a little-endian ELF64 library")
        machine = struct.unpack_from("<H", data, 18)[0]
        if machine != 183: raise SystemExit("libmcleveldb.so is not AArch64 (ELF machine %s)" % machine)
        for name in ("LEVELDB-LICENSE.txt", "CHAQUOPY-LICENSE.txt"):
            asset = "assets/licenses/" + name
            if asset not in names: raise SystemExit("APK is missing " + asset)
        if z.read("assets/licenses/LEVELDB-LICENSE.txt") != (ROOT / "mc-migrate/leveldb-mcpe/LICENSE").read_bytes():
            raise SystemExit("Bundled LevelDB license differs from the vendored license")
        if not any(n.startswith("assets/chaquopy/") for n in names):
            raise SystemExit("APK is missing the Chaquopy Python runtime assets")
        print("Verified %s (%d bytes, ELF64 AArch64)" % (native, len(data)))
        print("libmcleveldb.so SHA-256: " + hashlib.sha256(data).hexdigest())
        print("Verified LevelDB and Chaquopy licenses and Python runtime assets")
    print("APK SHA-256: " + hashlib.sha256(apk.read_bytes()).hexdigest())


if __name__ == "__main__":
    if len(sys.argv) != 2: raise SystemExit("usage: verify_apk.py APK")
    main(sys.argv[1])
