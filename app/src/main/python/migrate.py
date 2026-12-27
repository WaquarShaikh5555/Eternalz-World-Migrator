#!/usr/bin/env python3
"""Bedrock local-player -> Dedicated Server player-data migration.

Data model (verified on real worlds / community tooling, never assumed at runtime):
  ~local_player                 host player's data on a phone/PC world
  player_server_<uuid>          a network player's data
  player_<MsaId|SelfSignedId>   small pointer record: MsaId, SelfSignedId, ServerId
"""
import argparse, hashlib, json, os, shutil, sys, tempfile, time, uuid, zipfile
try:
    import fcntl
except ImportError:
    fcntl = None
import ldb, nbt

LOCAL = b"~local_player"
PS = b"player_server_"

# Kept from the BDS record: they tie the record to this server, not to the character.
KEEP_TARGET = {
    "UniqueID": "entity id the server assigned to this account",
    "identifier": "entity type",
    "internalComponents": "holds the server world's entity StorageKey",
    "abilities": "server permissions (op, teleport, fly...)",
    "permissionsLevel": "server permission level",
    "playerPermissionsLevel": "member/operator level",
}
# State that exists only sometimes: if the source lacks it, the fresh BDS value is stale.
# (Dead/DeathTime included per the app spec: a fresh server record's death state
# must not leak into the migrated character when the original has none.)
DROP_IF_NOT_IN_SOURCE = {"ActiveEffects", "Dead", "DeathTime"}
# Without these a record is not usable player data.
REQUIRED = ("Inventory", "Armor", "Offhand", "EnderChestInventory", "Pos", "DimensionId",
            "PlayerLevel", "PlayerLevelProgress", "UniqueID", "identifier")
# Tags in other records that point at a player's UniqueID.
OWNER_TAGS = {"OwnerNew", "OwnerID", "LeasherID"}

class Abort(Exception):
    pass

# ---------------------------------------------------------------- world loading
def _ci_child(dirpath, wanted):
    """Actual path of `wanted` inside dirpath, matched case-insensitively.

    Real-world archives are not always perfectly cased (DB/current, Level.dat),
    especially after passing through Windows tools and cloud drives. The
    canonical Bedrock names are db/, CURRENT and level.dat; accepting case
    variants here only widens *detection* — canonicalisation happens when a
    world is copied/packaged by the app.
    """
    exact = os.path.join(dirpath, wanted)
    if os.path.lexists(exact):
        return exact
    try:
        entries = os.listdir(dirpath)
    except OSError:
        return None
    want = wanted.lower()
    for e in sorted(entries):
        if e.lower() == want:
            return os.path.join(dirpath, e)
    return None

def _db_dir(world_root):
    """The actual db directory (any case) under a world root, or None."""
    p = _ci_child(world_root, "db")
    return p if p and os.path.isdir(p) else None

def _has_current(dbdir):
    p = _ci_child(dbdir, "CURRENT") if dbdir else None
    return bool(p and os.path.isfile(p))

def find_world(path):
    candidates, hints = [], []
    for root, dirs, files in os.walk(path):
        dirs.sort()
        files.sort()
        for name in dirs + files:
            if name.lower() in ("level.dat", "current", "db") and len(hints) < 6:
                hints.append(os.path.relpath(os.path.join(root, name), path) if path != root else name)
        dbdir = _db_dir(root)
        if dbdir and _has_current(dbdir):
            has_level = _ci_child(root, "level.dat") is not None
            depth = os.path.relpath(root, path).count(os.sep) + 1 if os.path.relpath(root, path) != "." else 0
            candidates.append((0 if has_level else 1, depth, root))
    if candidates:
        candidates.sort()
        return candidates[0][2]
    seen = ("; entries seen: " + ", ".join(hints)) if hints else ""
    raise Abort("no Bedrock world (level.dat + db/CURRENT) found under " + path + seen)

def _norm_arcname(name):
    """Normalise a zip entry name to a safe relative POSIX path.

    Archives produced on Windows (and by some server panels) may use
    backslashes (db\\CURRENT), drive prefixes (C:\\world\\...) or leading
    slashes. On Linux/Android those would otherwise extract as literal
    filenames and the world would never be recognised. `..` components are
    still rejected outright, and callers re-check containment, so this does
    not weaken the traversal protection.
    """
    n = name.replace("\\", "/")
    if len(n) >= 2 and n[1] == ":" and n[0].isalpha():
        n = n[2:]
    parts = [p for p in n.split("/") if p not in ("", ".")]
    if any(p == ".." for p in parts):
        raise Abort("unsafe path in archive: " + name)
    return "/".join(parts)

def unzip_safe(src, dst):
    os.makedirs(dst, exist_ok=True)
    base = os.path.realpath(dst)
    with zipfile.ZipFile(src) as z:
        for i in z.infolist():
            rel = _norm_arcname(i.filename)
            if not rel:
                continue
            target = os.path.join(base, *rel.split("/"))
            if target != base and not target.startswith(base + os.sep):
                raise Abort("unsafe path in archive: " + i.filename)
            if i.is_dir() or i.filename.endswith(("/", "\\")):
                os.makedirs(target, exist_ok=True)
                continue
            os.makedirs(os.path.dirname(target), exist_ok=True)
            with z.open(i) as fin, open(target, "wb") as fout:
                shutil.copyfileobj(fin, fout, 1024 * 1024)

class World:
    """Read-only view. The db is copied to scratch space first, because merely
    opening a LevelDB can rewrite its files."""
    def __init__(self, path, tmp):
        work = tempfile.mkdtemp(dir=tmp)
        if os.path.isfile(path):
            unzip_safe(path, work); self.dir = find_world(work)
        else:
            self.dir = find_world(path)
        self.path = path
        scratch = tempfile.mkdtemp(dir=tmp)
        shutil.copytree(os.path.join(self.dir, "db"), os.path.join(scratch, "db"))
        with ldb.DB(os.path.join(scratch, "db")) as d:
            self.kv = dict(d.items())

    def records(self):
        return sorted(k for k in self.kv if k == LOCAL or k.startswith(PS))

    def pointers(self):
        out = {}
        for k, v in self.kv.items():
            if k.startswith(b"player_") and not k.startswith(PS):
                try:
                    c = nbt.loads(v)[1]
                    sid = nbt.get(c, "ServerId")
                    if sid and sid[0] == nbt.STR:
                        out[k] = sid[1]
                except nbt.NBTError:
                    pass  # unknown format: left alone
        return out

    def player(self, key):
        try:
            root = nbt.loads(self.kv[key])
        except KeyError:
            raise Abort("record %s does not exist in %s" % (key.decode(), self.path))
        except nbt.NBTError as e:
            raise Abort("%s: unreadable NBT (%s); refusing to continue" % (key.decode(), e))
        if nbt.dumps(root) != self.kv[key]:
            raise Abort("%s: cannot re-encode byte-exactly; unsupported format" % key.decode())
        return root

    def version(self):
        try:
            with open(os.path.join(self.dir, "level.dat"), "rb") as f:
                c = nbt.loads(f.read()[8:])[1]
            return tuple(nbt.get(c, "lastOpenedWithVersion")[1][1])
        except (OSError, TypeError, nbt.NBTError):
            return None

# ---------------------------------------------------------------- summaries
def val(c, n, default=None):
    x = nbt.get(c, n)
    return default if x is None else x[1]

def flt(b):
    import struct
    if b is None:
        return None
    if isinstance(b, (int, float)):
        return round(float(b), 2)
    if len(b) == 8:  # DOUBLE tag (decoder keeps raw bytes for FLOAT/DOUBLE)
        return round(struct.unpack("<d", b)[0], 2)
    return round(struct.unpack("<f", b)[0], 2)

def stacks(c, name):
    out = []
    for i, item in enumerate(val(c, name, (0, []))[1]):
        nm, n = val(item, "Name", b""), val(item, "Count", 0)
        if nm and n:
            out.append("%s:%s x%d" % (val(item, "Slot", i), nm.decode().replace("minecraft:", ""), n))
    return out

def summary(c):
    pos = [flt(x) for x in val(c, "Pos", (0, []))[1]]
    return ("level %s (+%s)  dimension %s  pos %s  UniqueID %s\n"
            "      inventory %d, armour %d, offhand %d, ender chest %d stacks" % (
                val(c, "PlayerLevel"), flt(val(c, "PlayerLevelProgress")), val(c, "DimensionId"), pos,
                val(c, "UniqueID"), len(stacks(c, "Inventory")), len(stacks(c, "Armor")),
                len(stacks(c, "Offhand")), len(stacks(c, "EnderChestInventory"))))

def looks_used(c):
    return bool(stacks(c, "Inventory") or stacks(c, "Armor") or stacks(c, "Offhand")
                or stacks(c, "EnderChestInventory") or val(c, "PlayerLevel", 0))

def xuid_uuid(xuid):
    """Identity UUID as derived by gophertunnel for current logins. Used only as a
    lookup hint: it resolves solely to pointer records that already exist."""
    h = bytearray(hashlib.md5(("pocket-auth-1-xuid:" + xuid).encode()).digest())
    h[6] = (h[6] & 0x0F) | 0x30; h[8] = (h[8] & 0x3F) | 0x80
    return str(uuid.UUID(bytes=bytes(h)))

def resolve(world, sel):
    """Selector -> record key. Accepts local, xuid:N, player_server_..., or a uuid."""
    ptr = world.pointers()
    if sel == "local":
        key = LOCAL
    elif sel.startswith("xuid:"):
        x = sel[5:]
        if not x.isdigit():
            raise Abort("XUID must be digits")
        p = b"player_" + xuid_uuid(x).encode()
        if p not in ptr:
            raise Abort("no record matches XUID %s. Use 'newplayers' to identify it instead." % x)
        key = ptr[p]
    else:
        s = sel.encode()
        cands = [s, PS + s, b"player_" + s]
        key = None
        for k in cands:
            if k.startswith(PS) and k in world.kv:
                key = k; break
            if k in ptr:
                key = ptr[k]; break
        if key is None:
            raise Abort("'%s' matches no player in %s" % (sel, world.path))
    if key not in world.kv:
        raise Abort("record %r does not exist in %s" % (key, world.path))
    return key

# ---------------------------------------------------------------- planning
def merge(src, dst):
    """Return (merged compound, notes). Start from the BDS record, take gameplay
    tags from the source."""
    s = {n: (t, v) for n, t, v in src}
    notes = {"copied": [], "kept": [], "dropped": [], "server_only": []}
    out, seen = [], set()
    for n, t, v in dst:
        seen.add(n)
        if n in KEEP_TARGET:
            out.append([n, t, v]); notes["kept"].append(n)
        elif n in s:
            out.append([n, s[n][0], s[n][1]])
            if s[n] != (t, v):
                notes["copied"].append(n)
        elif n in DROP_IF_NOT_IN_SOURCE:
            notes["dropped"].append(n)
        else:
            out.append([n, t, v]); notes["server_only"].append(n)
    for n, t, v in src:
        if n not in seen and n not in KEEP_TARGET:
            out.append([n, t, v]); notes["copied"].append(n)
    return out, notes

def repoint(node, t, mapping, hits):
    """Rewrite owner references (old UniqueID -> new) in place."""
    if t == nbt.COMP:
        for e in node:
            if e[0] in OWNER_TAGS and e[1] == nbt.LONG and e[2] in mapping:
                e[2] = mapping[e[2]]; hits.append(e[0])
            else:
                repoint(e[2], e[1], mapping, hits)
    elif t == nbt.LIST:
        for x in node[1]:
            repoint(x, node[0], mapping, hits)

def owner_changes(target, mapping):
    """All reads use the ORIGINAL values, so A->B, B->C swaps cannot chain."""
    changes, report = {}, []
    if not mapping:
        return changes, report
    for k, v in sorted(target.kv.items()):
        actor = k.startswith(b"actorprefix")
        village = k.startswith(b"VILLAGE_") and k.endswith(b"_PLAYERS")
        if not (actor or village):
            continue
        try:
            root = nbt.loads(v)
        except nbt.NBTError:
            report.append("skipped unreadable record %r (left untouched)" % k)
            continue
        hits = []
        if actor:
            repoint(root[1], nbt.COMP, mapping, hits)
        else:
            players = nbt.get(root[1], "Players")
            if players and players[0] == nbt.LIST and players[1][0] == nbt.COMP:
                for p in players[1][1]:
                    for e in p:
                        if e[0] == "ID" and e[1] == nbt.LONG and e[2] in mapping:
                            e[2] = mapping[e[2]]; hits.append("village reputation")
        if hits:
            if nbt.dumps(nbt.loads(v)) != v:
                raise Abort("cannot safely rewrite record %r" % k)
            changes[k] = nbt.dumps(root)
            report.append("%s in %r" % (", ".join(hits), k[:40]))
    return changes, report

def build_plan(source, target, maps, opts):
    sv, tv = source.version(), target.version()
    if (not sv or not tv) and not opts.allow_version_mismatch:
        raise Abort("cannot read the world version from level.dat (--allow-version-mismatch to override)")
    if sv and tv and tv[:3] < sv[:3] and not opts.allow_version_mismatch:
        raise Abort("BDS world version %s is older than the source %s. Update BDS first." % (tv, sv))
    pairs, used = [], {}
    for m in maps:
        if "=" not in m:
            raise Abort("--map needs SOURCE=TARGET, got " + m)
        a, b = m.split("=", 1)
        sk, tk = resolve(source, a), resolve(target, b)
        if tk == LOCAL:
            raise Abort("the target must be a BDS player_server_ record, not ~local_player")
        if tk in used or sk in [p[0] for p in pairs]:
            raise Abort("each source and each target may be mapped only once")
        used[tk] = sk
        pairs.append((sk, tk))
    puts, lines, uid_map, warnings = {}, [], {}, []
    for sk, tk in pairs:
        src, dst = source.player(sk), target.player(tk)
        for label, comp, key in (("source", src[1], sk), ("target", dst[1], tk)):
            miss = [t for t in REQUIRED if nbt.get(comp, t) is None]
            if miss:
                raise Abort("%s %s lacks tags %s; not a supported player record" % (label, key.decode(), miss))
            fv = val(comp, "format_version")
            if fv != val(src[1], "format_version"):
                raise Abort("player format_version differs between source and target")
        # Another original player's own record is protected from being overwritten.
        if tk != sk and tk in source.kv:
            raise Abort("%s belongs to another player in the original world; refusing" % tk.decode())
        if looks_used(dst[1]) and tk.decode() not in opts.allow_overwrite:
            raise Abort("target %s already has items or XP:\n      %s\n"
                        "If this is really the right account, add --allow-overwrite %s" %
                        (tk.decode(), summary(dst[1]), tk.decode()))
        merged, notes = merge(src[1], dst[1])
        blob = nbt.dumps((dst[0], merged))
        puts[tk] = blob
        old, new = val(src[1], "UniqueID"), val(dst[1], "UniqueID")
        if old != new:
            uid_map[old] = new
        lines += ["", "MIGRATE %s  ->  %s" % (sk.decode(), tk.decode()),
                  "  source: " + summary(src[1]),
                  "  BDS now: " + summary(dst[1]),
                  "  result: " + summary(merged),
                  "  replaced from source: " + ", ".join(notes["copied"]),
                  "  kept from BDS: " + ", ".join("%s (%s)" % (n, KEEP_TARGET[n]) for n in notes["kept"]),
                  "  server-only tags left as is: " + (", ".join(notes["server_only"]) or "none"),
                  "  removed: " + (", ".join(notes["dropped"]) or "none")]
        for name in ("Inventory", "Armor", "Offhand", "EnderChestInventory"):
            lines.append("  %s: %s" % (name, ", ".join(stacks(merged, name)) or "empty"))
        maps_needed = set()
        collect_maps(merged, nbt.COMP, maps_needed)
        for mid in sorted(maps_needed):
            if b"map_%d" % mid not in target.kv:
                warnings.append("filled map %d is in the inventory but its map record is not in the BDS world" % mid)
    changes, report = owner_changes(target, uid_map)
    puts.update(changes)
    lines += ["", "OWNER REFERENCES (pets, leads, village reputation) repointed to the new UniqueID:"]
    lines += ["  " + r for r in report] or ["  none needed"]
    lines += ["WARNING: " + w for w in warnings]
    lines += ["", "UNTOUCHED: all other player records, every pointer record, ~local_player, blocks and chunks."]
    h = hashlib.sha256()
    for k in sorted(puts):
        for part in (k, target.kv[k], puts[k]):
            h.update(hashlib.sha256(part).digest())
    return puts, "\n".join(lines), h.hexdigest()[:12]

def collect_maps(node, t, out):
    if t == nbt.COMP:
        for n, et, v in node:
            if n == "map_uuid" and et == nbt.LONG:
                out.add(v)
            else:
                collect_maps(v, et, out)
    elif t == nbt.LIST:
        for x in node[1]:
            collect_maps(x, node[0], out)

# ---------------------------------------------------------------- safe writing
def assert_stopped(world_dir):
    """LevelDB holds an fcntl lock on db/LOCK while a server or game has it open."""
    lock = os.path.join(world_dir, "db", "LOCK")
    if fcntl is None or not os.path.exists(lock):
        return
    with open(lock, "r+b") as f:
        try:
            fcntl.lockf(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError:
            raise Abort("the BDS world is in use. Stop the server first.")

def files_under(d):
    for root, dirs, files in os.walk(d):
        dirs.sort()
        for f in sorted(files):
            p = os.path.join(root, f)
            yield os.path.relpath(p, d).replace(os.sep, "/"), p

def sha(data):
    return hashlib.sha256(data).hexdigest()

def backup(world_dir, out_dir):
    os.makedirs(out_dir, exist_ok=True)
    path = os.path.join(out_dir, "bds-backup-%s-%s.zip" % (time.strftime("%Y%m%d-%H%M%S"), uuid.uuid4().hex[:4]))
    manifest = {}
    with zipfile.ZipFile(path, "x", zipfile.ZIP_DEFLATED) as z:
        for rel, p in files_under(world_dir):
            with open(p, "rb") as f:
                data = f.read()
            manifest[rel] = sha(data)
            z.writestr(rel, data)
    with zipfile.ZipFile(path) as z:
        for rel, digest in manifest.items():
            if sha(z.read(rel)) != digest:
                raise Abort("backup verification failed for " + rel)
    with open(path, "rb") as f:
        os.fsync(f.fileno())
    return path, len(manifest)

def apply_plan(world_dir, expected_before, puts, say):
    """Write to a staged copy, verify it, then swap the db folder."""
    live = _db_dir(world_dir) or os.path.join(world_dir, "db")
    stamp = time.strftime("%Y%m%d-%H%M%S") + "-" + uuid.uuid4().hex[:4]
    stage, old = live + ".staging-" + stamp, live + ".pre-migration-" + stamp
    try:
        say("staging a copy of db/")
        shutil.copytree(live, stage)
        with ldb.DB(stage) as d:
            if dict(d.items()) != expected_before:
                raise Abort("world changed since the plan was made; nothing written")
            say("writing %d record(s) in one synced batch" % len(puts))
            d.write(puts)
        say("re-opening the staged db and comparing every record")
        with ldb.DB(stage) as d:
            after = dict(d.items())
        want = dict(expected_before); want.update(puts)
        if after != want:
            raise Abort("verification failed; live world not modified")
        assert_stopped(world_dir)
        os.rename(live, old)
        try:
            os.rename(stage, live)
        except BaseException:
            os.rename(old, live)
            raise
    finally:
        if os.path.isdir(stage):
            shutil.rmtree(stage, ignore_errors=True)
    return old

# ---------------------------------------------------------------- commands
def cmd_inspect(a, tmp):
    w = World(a.world, tmp)
    print("world version:", w.version())
    ptr = w.pointers()
    for k in w.records():
        print("\n" + k.decode())
        for p, sid in sorted(ptr.items()):
            if sid == k:
                print("   pointed to by", p.decode())
        c = w.player(k)[1]
        print("      " + summary(c))
        print("      items: " + (", ".join(stacks(c, "Inventory")[:8]) or "none"))
    for x in a.xuid:
        p = b"player_" + xuid_uuid(x).encode()
        print("\nXUID %s -> %s" % (x, ptr[p].decode() if p in ptr else "no matching record"))

def cmd_newplayers(a, tmp):
    b, c = World(a.before, tmp), World(a.after, tmp)
    new = [k for k in c.records() if k not in b.kv]
    if not new:
        print("No new player records. Did the player join, and was the server stopped before copying?")
    for k in new:
        print("NEW %s" % k.decode())
        for p, sid in c.pointers().items():
            if sid == k:
                print("   pointer", p.decode())
        print("      " + summary(c.player(k)[1]))

def cmd_migrate(a, tmp):
    if os.path.isfile(a.target):
        raise Abort("--target must be the BDS world folder, not an archive")
    target_dir = find_world(a.target)
    print("1. Reading source (scratch copy)")
    source = World(a.source, tmp)
    assert_stopped(target_dir)
    print("2. Reading BDS world (scratch copy)")
    target = World(a.target, tmp)
    print("3. Planning and validating")
    puts, text, plan_id = build_plan(source, target, a.map, a)
    print(text)
    print("\nPLAN ID:", plan_id, " (%d record(s) would be written)" % len(puts))
    if not a.apply:
        print("DRY RUN: nothing was modified. To apply, rerun with:  --apply --confirm " + plan_id)
        return
    if a.confirm != plan_id:
        raise Abort("--confirm does not match this plan. Review the dry run and use its PLAN ID.")
    assert_stopped(target_dir)
    out = a.backup_dir or os.path.join(os.path.dirname(os.path.abspath(target_dir)), "migration-backups")
    if os.path.realpath(out).startswith(os.path.realpath(target_dir) + os.sep):
        raise Abort("backup folder must be outside the world folder")
    print("4. Backing up the whole BDS world")
    path, n = backup(target_dir, out)
    print("   %s (%d files, checksums verified)" % (path, n))
    print("5. Applying")
    old = apply_plan(target_dir, target.kv, puts, lambda m: print("  ", m))
    print("\nDONE. Previous db kept at %s\nFull backup: %s\n"
          "Start BDS and check in game BEFORE deleting either." % (old, path))

def cmd_restore(a, tmp):
    target = find_world(a.target)
    assert_stopped(target)
    stamp = time.strftime("%Y%m%d-%H%M%S") + "-" + uuid.uuid4().hex[:4]
    new = target.rstrip("/") + ".restoring-" + stamp
    os.makedirs(new)
    unzip_safe(a.backup, new)
    if not os.path.isfile(os.path.join(new, "db", "CURRENT")):
        shutil.rmtree(new)
        raise Abort("archive is not a world backup")
    aside = target.rstrip("/") + ".replaced-" + stamp
    os.rename(target, aside)
    os.rename(new, target)
    print("Restored. The replaced world is at " + aside)

def main(argv=None):
    ap = argparse.ArgumentParser(description="Migrate Bedrock player data onto a Dedicated Server world.")
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("inspect", help="list player records (read-only)")
    p.add_argument("world", help=".mcworld file or world folder")
    p.add_argument("--xuid", action="append", default=[])
    p.set_defaults(fn=cmd_inspect)
    p = sub.add_parser("newplayers", help="compare two snapshots to see who joined (read-only)")
    p.add_argument("before"); p.add_argument("after")
    p.set_defaults(fn=cmd_newplayers)
    p = sub.add_parser("migrate", help="dry run unless --apply")
    p.add_argument("--source", required=True, help="original .mcworld or folder")
    p.add_argument("--target", required=True, help="BDS world folder")
    p.add_argument("--map", action="append", required=True, metavar="SRC=DST",
                   help="local=xuid:123 or local=player_server_... (repeatable)")
    p.add_argument("--apply", action="store_true")
    p.add_argument("--confirm", help="PLAN ID from the dry run")
    p.add_argument("--backup-dir")
    p.add_argument("--allow-overwrite", action="append", default=[], metavar="player_server_ID")
    p.add_argument("--allow-version-mismatch", action="store_true")
    p.set_defaults(fn=cmd_migrate)
    p = sub.add_parser("restore", help="put a backup zip back")
    p.add_argument("--backup", required=True); p.add_argument("--target", required=True)
    p.set_defaults(fn=cmd_restore)
    a = ap.parse_args(argv)
    try:
        with tempfile.TemporaryDirectory() as tmp:
            a.fn(a, tmp)
    except (Abort, IOError, nbt.NBTError, zipfile.BadZipFile) as e:
        sys.exit("ABORTED: %s" % e)

if __name__ == "__main__":
    main()
