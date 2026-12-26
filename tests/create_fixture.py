#!/usr/bin/env python3
"""Build a deterministic, real Mojang-fork LevelDB fixture for the supplied tests.

No player world was included with mc-migrate.zip. This generator uses the same
vendored native fork and NBT codec, and does not replace or skip test_migrate.py.
"""
import ctypes as C
import os
from pathlib import Path
import shutil
import struct
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "mc-migrate"))
import ldb, nbt

LOCAL = b"~local_player"
FRIEND = b"player_server_517957ba-f10b-4353-a0ab-8d400b92abc1"
UNMAPPED = b"player_server_cccccccc-0000-0000-0000-000000000003"
ME = b"player_server_aaaaaaaa-0000-0000-0000-000000000001"
NEW_FRIEND = b"player_server_bbbbbbbb-0000-0000-0000-000000000002"
OLD_FRIEND_UID = -4294967287


def tag(name, t, value):
    return [name, t, value]


def f(value):
    return struct.pack("<f", value)


def item(name, count, slot):
    return [tag("Name", nbt.STR, name.encode()), tag("Count", nbt.BYTE, count), tag("Slot", nbt.BYTE, slot)]


def items(*values):
    return (nbt.COMP, list(values))


def player(uid, level, progress, x, y, z, inventory, key):
    return [
        tag("format_version", nbt.INT, 1), tag("identifier", nbt.STR, b"minecraft:player"),
        tag("UniqueID", nbt.LONG, uid), tag("PlayerLevel", nbt.INT, level), tag("PlayerLevelProgress", nbt.FLOAT, f(progress)),
        tag("Pos", nbt.LIST, (nbt.FLOAT, [f(x), f(y), f(z)])), tag("Rotation", nbt.LIST, (nbt.FLOAT, [f(10), f(20)])),
        tag("DimensionId", nbt.INT, 0), tag("SpawnX", nbt.INT, 100), tag("SpawnY", nbt.INT, 64), tag("SpawnZ", nbt.INT, -100),
        tag("Inventory", nbt.LIST, items(*inventory)), tag("Armor", nbt.LIST, items(item("minecraft:iron_helmet", 1, 0))),
        tag("Offhand", nbt.LIST, items(item("minecraft:shield", 1, 0))), tag("EnderChestInventory", nbt.LIST, items(item("minecraft:diamond", 3, 1))),
        tag("Attributes", nbt.LIST, items([tag("Name", nbt.STR, b"minecraft:health"), tag("Base", nbt.FLOAT, f(20)), tag("Current", nbt.FLOAT, f(18))])),
        tag("internalComponents", nbt.COMP, [tag("EntityStorageKeyComponent", nbt.COMP, [tag("StorageKey", nbt.STR, key)])]),
        tag("abilities", nbt.COMP, [tag("mayfly", nbt.BYTE, 0)]), tag("permissionsLevel", nbt.INT, 0), tag("playerPermissionsLevel", nbt.INT, 1),
    ]


def pointer(server):
    return [tag("MsaId", nbt.STR, b"fixture-msa"), tag("SelfSignedId", nbt.STR, b"fixture-self"), tag("ServerId", nbt.STR, server)]


def level_dat():
    root = [tag("LevelName", nbt.STR, b"Eternalz Fixture"), tag("lastOpenedWithVersion", nbt.LIST, (nbt.INT, [1, 21, 50, 0, 0]))]
    payload = nbt.dumps((b"", root))
    return struct.pack("<ii", 10, len(payload)) + payload


def records():
    local = player(-111111, 7, 0.25, 12.5, 64, -30.25, [item("minecraft:diamond_sword", 1, 0), item("minecraft:apple", 12, 1)], b"\0\0\0\1\0\0\0\1")
    friend = player(OLD_FRIEND_UID, 4, 0.0, -100.5, 70, 200.25, [item("minecraft:iron_pickaxe", 1, 0), item("minecraft:bread", 8, 1)], b"\0\0\0\1\0\0\0\2")
    unmapped = player(-333333, 11, 0.5, 3, 80, 4, [item("minecraft:netherite_ingot", 2, 0)], b"\0\0\0\1\0\0\0\3")
    pet = [tag("identifier", nbt.STR, b"minecraft:wolf"), tag("OwnerNew", nbt.LONG, OLD_FRIEND_UID), tag("LeasherID", nbt.LONG, OLD_FRIEND_UID), tag("OwnerID", nbt.LONG, -111111)]
    village = [tag("Players", nbt.LIST, (nbt.COMP, [[tag("ID", nbt.LONG, OLD_FRIEND_UID)], [tag("ID", nbt.LONG, -333333)]]))]
    return {
        LOCAL: nbt.dumps((b"", local)), FRIEND: nbt.dumps((b"", friend)), UNMAPPED: nbt.dumps((b"", unmapped)),
        b"player_1102f71a-0000-0000-0000-000000000001": nbt.dumps((b"", pointer(FRIEND))),
        b"player_b3ccbbd6-0000-0000-0000-000000000002": nbt.dumps((b"", pointer(FRIEND))),
        b"actorprefix0001": nbt.dumps((b"", pet)), b"VILLAGE_Test_PLAYERS": nbt.dumps((b"", village)),
        b"chunk_fixture": b"unchanged-chunk", b"fixture_padding": b"compressible fixture data " * 4096,
    }


def c_api():
    lib = ldb._lib(); p = C.c_void_p
    def sig(name, restype, args):
        fn = getattr(lib, name); fn.restype = restype; fn.argtypes = args; return fn
    return {
        "options": sig("leveldb_options_create", p, []), "create": sig("leveldb_options_set_create_if_missing", None, [p, C.c_ubyte]),
        "compression": sig("leveldb_options_set_compression", None, [p, C.c_int]), "open": sig("leveldb_open", p, [p, C.c_char_p, C.POINTER(p)]),
        "writeoptions": sig("leveldb_writeoptions_create", p, []), "sync": sig("leveldb_writeoptions_set_sync", None, [p, C.c_ubyte]),
        "put": sig("leveldb_put", None, [p, p, C.c_char_p, C.c_size_t, C.c_char_p, C.c_size_t, C.POINTER(p)]),
        "compact": sig("leveldb_compact_range", None, [p, C.c_char_p, C.c_size_t, C.c_char_p, C.c_size_t]),
        "close": sig("leveldb_close", None, [p]), "free": sig("leveldb_free", None, [p]),
        "options_destroy": sig("leveldb_options_destroy", None, [p]), "writeoptions_destroy": sig("leveldb_writeoptions_destroy", None, [p]),
    }


def create_db(path, data, compression=4):
    path = Path(path)
    if path.exists(): shutil.rmtree(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    api = c_api(); opts = api["options"](); writes = api["writeoptions"](); err = C.c_void_p()
    api["create"](opts, 1); api["compression"](opts, compression); api["sync"](writes, 1)
    db = api["open"](opts, os.fsencode(path), C.byref(err))
    if not db: raise RuntimeError(C.string_at(err).decode() if err else "LevelDB open failed")
    try:
        for key, value in data.items():
            api["put"](db, writes, key, len(key), value, len(value), C.byref(err))
            if err: raise RuntimeError(C.string_at(err).decode())
        api["compact"](db, None, 0, None, 0)
    finally:
        api["close"](db); api["options_destroy"](opts); api["writeoptions_destroy"](writes)
        if err: api["free"](err)


def world(path, compression=4):
    path = Path(path); path.mkdir(parents=True, exist_ok=True)
    (path / "level.dat").write_bytes(level_dat())
    (path / "world_icon.jpeg").write_bytes(b"fixture icon")
    create_db(path / "db", records(), compression)


def archive(path, compression=4):
    import tempfile
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp) / "world"; world(root, compression)
        with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as z:
            for p in sorted(root.rglob("*")):
                if p.is_file(): z.write(p, p.relative_to(root).as_posix())


if __name__ == "__main__":
    output = Path(sys.argv[1] if len(sys.argv) > 1 else ROOT / "tests/fixtures/original.mcworld")
    output.parent.mkdir(parents=True, exist_ok=True)
    archive(output)
    print(output)
