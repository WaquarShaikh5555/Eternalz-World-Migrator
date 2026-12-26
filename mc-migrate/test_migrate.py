#!/usr/bin/env python3
"""End-to-end test against a SIMULATED BDS world built from your own export.
Usage: python3 test_migrate.py original.mcworld   (never touches the original)"""
import contextlib, io, os, subprocess, sys, tempfile, zipfile
import ldb, nbt, migrate as m

ORIG = os.path.abspath(sys.argv[1])
ME, FRIEND = b"player_server_aaaaaaaa-0000-0000-0000-000000000001", b"player_server_bbbbbbbb-0000-0000-0000-000000000002"
OLD_FRIEND = b"player_server_517957ba-f10b-4353-a0ab-8d400b92abc1"

def setv(c, n, t, v):
    for e in c:
        if e[0] == n: e[1], e[2] = t, v; return
    c.append([n, t, v])

def fresh(template, uid, key):
    name, c = nbt.loads(template)
    for n, t, v in c:
        if n in ("Inventory", "Armor", "Offhand", "EnderChestInventory"):
            for item in v[1]:
                setv(item, "Name", nbt.STR, b""); setv(item, "Count", nbt.BYTE, 0)
    setv(c, "UniqueID", nbt.LONG, uid); setv(c, "PlayerLevel", nbt.INT, 0)
    setv(c, "permissionsLevel", nbt.INT, 0)
    sk = m.val(m.val(c, "internalComponents"), "EntityStorageKeyComponent")
    setv(sk, "StorageKey", nbt.STR, key)
    return nbt.dumps((name, c))

def run(*args, ok=True):
    buf = io.StringIO()
    try:
        with contextlib.redirect_stdout(buf):
            m.main(list(args))
        assert ok, "expected a refusal: %s" % (args,)
    except SystemExit as e:
        assert not ok, str(e)
        buf.write(str(e))
    return buf.getvalue()

def read(world):
    with tempfile.TemporaryDirectory() as t:
        return m.World(world, t).kv

with tempfile.TemporaryDirectory() as t:
    bds = os.path.join(t, "bds", "world"); os.makedirs(bds)
    with zipfile.ZipFile(ORIG) as z: z.extractall(bds)
    source = read(bds)
    with ldb.DB(bds + "/db") as d:
        d.write({ME: fresh(source[m.LOCAL], -900001, b"\0\0\0\2\0\0\0\1"),
                 FRIEND: fresh(source[OLD_FRIEND], -900002, b"\0\0\0\2\0\0\0\2")})
    before = read(bds)
    base = ["migrate", "--source", ORIG, "--target", bds,
            "--map", "local=" + ME.decode(), "--map", OLD_FRIEND.decode() + "=" + FRIEND.decode()]

    out = run(*base)
    assert "DRY RUN" in out and read(bds) == before
    pid = out.split("PLAN ID: ")[1].split()[0]
    print("ok  dry run changes nothing")
    run(*base, "--apply", "--confirm", "000000000000", ok=False)
    assert read(bds) == before
    print("ok  wrong plan id refused")
    run("migrate", "--source", ORIG, "--target", bds, "--map", "local=" + OLD_FRIEND.decode(), ok=False)
    print("ok  writing over friend's original record refused")

    holder = subprocess.Popen([sys.executable, "-c",
        "import fcntl,sys;f=open(sys.argv[1],'r+b');fcntl.lockf(f,fcntl.LOCK_EX);print(1,flush=True);sys.stdin.read()",
        bds + "/db/LOCK"], stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    holder.stdout.readline()
    run(*base, "--apply", "--confirm", pid, ok=False)
    holder.communicate()
    print("ok  running server detected")

    out = run(*base, "--apply", "--confirm", pid)
    after = read(bds)
    changed = {k for k in set(before) | set(after) if before.get(k) != after.get(k)}
    assert set(before) == set(after), "keys were added or removed"
    players = {k for k in changed if k.startswith(b"player")}
    assert players == {ME, FRIEND}, players
    assert all(k.startswith((b"actorprefix", b"VILLAGE_")) for k in changed - players)
    print("ok  only mapped records and owner references changed (%d refs records)" % len(changed - players))
    for sk, tk, uid in ((m.LOCAL, ME, -900001), (OLD_FRIEND, FRIEND, -900002)):
        s, r, b = (nbt.loads(x)[1] for x in (source[sk], after[tk], before[tk]))
        for n in ("Inventory", "Armor", "Offhand", "EnderChestInventory", "PlayerLevel",
                  "PlayerLevelProgress", "Pos", "Rotation", "DimensionId", "Attributes"):
            assert nbt.get(s, n) == nbt.get(r, n), n
        for n in ("UniqueID", "internalComponents", "abilities", "permissionsLevel"):
            assert nbt.get(b, n) == nbt.get(r, n), n
    print("ok  gameplay data from source, identity from BDS, for both players")
    blob = b"".join(v for k, v in after.items() if k.startswith(b"actorprefix"))
    import struct
    assert struct.pack("<q", -4294967287) not in blob and struct.pack("<q", -900002) in blob
    print("ok  friend's pets now owned by the new id")

    run(*base, "--apply", "--confirm", pid, ok=False)
    print("ok  second run refused (target now has items)")
    bk = out.split("Full backup: ")[1].split("\n")[0]
    run("restore", "--backup", bk, "--target", bds)
    assert read(bds) == before
    print("ok  restore returns the exact pre-migration records")
    evil = os.path.join(t, "evil.mcworld")
    with zipfile.ZipFile(evil, "w") as z: z.writestr("../x", "x")
    run("inspect", evil, ok=False)
    print("ok  unsafe archive refused")
print("ALL TESTS PASSED")
