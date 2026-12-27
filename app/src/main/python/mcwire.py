"""Structured bridge between the Kotlin UI and the (reused) migrate.py engine.

Every public function returns a JSON *string*:
  success -> {"ok": true, ...structured payload...}
  failure -> {"ok": false, "code": "<CODE>", "message": "<plain sentence>"}

Rules honoured here:
  * migrate.py is called as a library; nothing is scraped from stdout and
    migrate.Abort / NBTError / OSError become JSON, never exceptions.
  * Worlds are only ever opened from scratch copies (migrate.World does that),
    and all writes happen on copies inside app storage (work_dir / backup_dir).
  * The preview is a real dry run through migrate.build_plan; applying re-runs
    build_plan and refuses unless the confirmed plan id matches exactly.
"""
import json
import os
import shutil
import sys
import tempfile
import time
import zipfile
from types import SimpleNamespace

import ldb
import migrate as m
import nbt

SKIP_MARKERS = (".pre-migration-", ".staging-", ".restoring-", ".replaced-")


# ------------------------------------------------------------------ plumbing
def _error_dict(e):
    msg = str(e) or e.__class__.__name__
    if isinstance(e, m.Abort):
        code = "ABORT"
    elif isinstance(e, nbt.NBTError):
        code = "NBT"
    elif isinstance(e, zipfile.BadZipFile):
        code = "BAD_ZIP"
    elif isinstance(e, FileNotFoundError):
        code = "NOT_FOUND"
    elif isinstance(e, RuntimeError) and "libmcleveldb" in msg:
        code = "NATIVE"
    elif isinstance(e, OSError):
        code = "IO"
    else:
        code = "ERROR"
    return {"ok": False, "code": code, "message": msg}


def _jsonable(o):
    """Deep-convert a payload to strict JSON types.

    The NBT codec returns raw `bytes` for FLOAT/DOUBLE/STR/BYTEARRAY tags,
    so a numeric field stored with an unexpected tag type (e.g. PlayerLevel
    as FLOAT) would otherwise crash json.dumps with "Object of type bytes
    is not JSON serializable". Bytes become text here as a last resort;
    the typed getters in _summary_dict convert numerics properly first.
    """
    import math
    if isinstance(o, dict):
        return {str(k): _jsonable(v) for k, v in o.items()}
    if isinstance(o, (list, tuple)):
        return [_jsonable(x) for x in o]
    if isinstance(o, (set, frozenset)):
        return [_jsonable(x) for x in o]
    if isinstance(o, (bytes, bytearray)):
        return bytes(o).decode("utf-8", "replace")
    if isinstance(o, float) and not math.isfinite(o):
        return None
    if o is None or isinstance(o, (str, int, float, bool)):
        return o
    return str(o)


def _run(fn):
    try:
        return json.dumps(_jsonable({"ok": True, **fn()}))
    except Exception as e:  # never throw across the JNI boundary
        return json.dumps(_error_dict(e))


class _Scratch:
    """TemporaryDirectory inside app storage (never relies on $TMPDIR)."""

    def __init__(self, parent):
        self.parent = parent
        self._td = None

    def __enter__(self):
        if self.parent:
            os.makedirs(self.parent, exist_ok=True)
            self._td = tempfile.TemporaryDirectory(dir=self.parent)
        else:
            self._td = tempfile.TemporaryDirectory()
        return self._td.__enter__()

    def __exit__(self, *a):
        return self._td.__exit__(*a)


def _to_float(v):
    """NBT scalar -> float/None, whatever tag type it arrived as."""
    import struct
    if v is None:
        return None
    if isinstance(v, bool):
        return float(v)
    if isinstance(v, (int, float)):
        return float(v)
    if isinstance(v, (bytes, bytearray)):
        b = bytes(v)
        try:
            if len(b) == 8:
                return struct.unpack("<d", b)[0]
            if len(b) == 4:
                return struct.unpack("<f", b)[0]
            return float(int.from_bytes(b, "little", signed=True))
        except Exception:
            return None
    try:
        return float(v)
    except (TypeError, ValueError):
        return None


def _to_int(v):
    f = _to_float(v)
    return None if f is None else int(f)


def _int_field(c, name):
    x = nbt.get(c, name)
    return _to_int(x[1]) if x else None


def _float_field(c, name):
    x = nbt.get(c, name)
    f = _to_float(x[1]) if x else None
    return None if f is None else round(f, 2)


def _summary_dict(c):
    posvals = m.val(c, "Pos", (0, []))[1]
    pos = []
    for x in posvals:
        f = _to_float(x)
        pos.append(None if f is None else round(f, 2))
    fv = m.val(c, "format_version")
    out = {
        "level": _int_field(c, "PlayerLevel"),
        "progress": _float_field(c, "PlayerLevelProgress"),
        "dimension": _int_field(c, "DimensionId"),
        "pos": pos,
        "uniqueId": _int_field(c, "UniqueID"),
        "formatVersion": list(fv[1]) if isinstance(fv, tuple) else fv,
        "inventory": m.stacks(c, "Inventory"),
        "armor": m.stacks(c, "Armor"),
        "offhand": m.stacks(c, "Offhand"),
        "enderChest": m.stacks(c, "EnderChestInventory"),
    }
    out["inventoryCount"] = len(out["inventory"])
    out["armorCount"] = len(out["armor"])
    out["offhandCount"] = len(out["offhand"])
    out["enderCount"] = len(out["enderChest"])
    out["itemsTotal"] = (out["inventoryCount"] + out["armorCount"]
                         + out["offhandCount"] + out["enderCount"])
    return out


def _record_info(world, key, names=None):
    c = world.player(key)[1]
    info = _summary_dict(c)
    info["key"] = key.decode()
    info["kind"] = "local" if key == m.LOCAL else "server"
    info["pointers"] = [p.decode() for p, sid in world.pointers().items() if sid == key]
    # Best-effort gamertag (see _world_names); None when the world files
    # carry no name for this player — the UI then shows "Player N".
    info["name"] = (names or {}).get(key)
    return info


def _str_val(c, name):
    v = m.val(c, name)
    return v.decode("utf-8", "replace") if isinstance(v, bytes) else None


def _pointer_rows(world):
    """(pointer_key, ServerId, MsaId, SelfSignedId) for every pointer record,
    parsed raw (migrate.pointers() drops records with an empty ServerId,
    but those leftover pointers are exactly how the phone host's identity
    can still be present in a phone export)."""
    rows = []
    for k, v in world.kv.items():
        if k.startswith(b"player_") and not k.startswith(m.PS):
            try:
                c = nbt.loads(v)[1]
            except nbt.NBTError:
                continue
            rows.append((k, _str_val(c, "ServerId"), _str_val(c, "MsaId"),
                         _str_val(c, "SelfSignedId")))
    return rows


def _find_json(world, filename):
    for base in (world.dir, os.path.dirname(world.dir)):
        try:
            entries = os.listdir(base)
        except OSError:
            continue
        for entry in entries:
            if entry.lower() == filename:
                path = os.path.join(base, entry)
                if os.path.isfile(path):
                    try:
                        with open(path, encoding="utf-8") as f:
                            return json.load(f)
                    except Exception:
                        return None
    return None


def _world_names(world):
    """record key -> gamertag, best effort. World files normally store no
    gamertag at all: the one place BDS writes it is whitelist.json
    (xuid -> name), resolved through the pointer records' MsaId. As a
    fallback, a name-like string tag stored in the player record itself
    (PlayerName/Gamertag/...) is used. Anything else -> no name, and the
    UI falls back to Player 1/2/3 in record order."""
    names = {}
    whitelist = _find_json(world, "whitelist.json")
    if isinstance(whitelist, list):
        xuid_to_name = {}
        for e in whitelist:
            if isinstance(e, dict) and e.get("xuid") and e.get("name"):
                xuid_to_name[str(e["xuid"])] = str(e["name"])
        if xuid_to_name:
            for _pk, sid, msa, _ss in _pointer_rows(world):
                if sid and msa in xuid_to_name:
                    names[sid.encode()] = xuid_to_name[msa]
    for k in world.records():
        if k in names:
            continue
        try:
            c = world.player(k)[1]
        except Exception:
            continue
        for tag in ("PlayerName", "Gamertag", "DisplayName", "name", "Name"):
            v = _str_val(c, tag)
            if v:
                v = v.strip()
                if 1 <= len(v) <= 32 and ":" not in v and all(ch.isprintable() for ch in v):
                    names[k] = v
                break
    return names


def _operator_xuids(world):
    data = _find_json(world, "permissions.json")
    out = set()
    if isinstance(data, list):
        for e in data:
            if (isinstance(e, dict) and str(e.get("permission", "")).lower() == "operator"
                    and e.get("xuid")):
                out.add(str(e["xuid"]))
    return out


def _auto_mappings(before, after):
    """Decide every mapping automatically — no user picking, ever.

    1. Same-key records exist in both worlds (the player was carried over
       with the uploaded world): already correct, left alone — unless the
       server copy is an empty shell while the original has items.
    2. Pointer identity (MsaId/SelfSignedId, plus the XUID->UUID derivation
       the engine already uses as a lookup hint) links a remaining original
       player to exactly one new server record.
    3. The BDS operator list (permissions.json) identifies the host when a
       single original player remains.
    4. One-to-one elimination: one unmatched original player and one
       unmatched new server record must belong to each other.
    Anything still ambiguous is NOT guessed: it stays unmatched and the
    engine's own duplicate/protection refusals remain as the backstop.
    """
    b_keys, a_keys = set(before.records()), set(after.records())
    pairs, overwrite, done = [], [], []
    used_src, used_tgt = set(), set()

    for k in sorted((b_keys & a_keys) - {m.LOCAL}):
        used_src.add(k)
        used_tgt.add(k)
        if before.kv[k] == after.kv[k]:
            done.append(k)
            continue
        bs = _summary_dict(before.player(k)[1])
        as_ = _summary_dict(after.player(k)[1])
        if bs["itemsTotal"] > 0 and as_["itemsTotal"] == 0 and not as_["level"]:
            pairs.append((k, k))
            overwrite.append(k.decode())
        else:
            done.append(k)

    remaining_src = [k for k in sorted(b_keys - used_src)]
    remaining_tgt = [k for k in sorted(a_keys - used_tgt) if k.startswith(m.PS)]

    def id_map(world, wanted, local_key):
        world_records = set(world.records())
        mp = {}
        for _pk, sid, msa, ss in _pointer_rows(world):
            sid_b = sid.encode() if sid else None
            if sid_b is not None and sid_b in wanted:
                tgt = sid_b
            elif local_key is not None and (sid_b is None or sid_b not in world_records):
                tgt = local_key  # leftover pointer: the phone host's identity
            else:
                continue
            for ident in (msa, ss):
                if ident:
                    mp.setdefault(ident, set()).add(tgt)
        return mp

    local_remaining = m.LOCAL if m.LOCAL in remaining_src else None
    b_id = id_map(before, set(remaining_src), local_remaining)
    a_id = id_map(after, set(remaining_tgt), None)

    proposals = {}
    for ident, srcs in b_id.items():
        tgts = set(a_id.get(ident, ()))
        if ident.isdigit():
            derived = b"player_server_" + m.xuid_uuid(ident).encode()
            if derived in remaining_tgt:
                tgts.add(derived)
        for s in srcs:
            proposals.setdefault(s, set()).update(tgts)
    claims = {}
    for s, ts in proposals.items():
        for t in ts:
            claims.setdefault(t, set()).add(s)
    for s in sorted(proposals):
        ok = {t for t in proposals[s]
              if len(claims[t]) == 1 and t in remaining_tgt and t not in used_tgt}
        if len(ok) == 1:
            t = next(iter(ok))
            pairs.append((s, t))
            used_src.add(s)
            used_tgt.add(t)
    remaining_src = [k for k in remaining_src if k not in used_src]
    remaining_tgt = [k for k in remaining_tgt if k not in used_tgt]

    if len(remaining_src) == 1 and remaining_tgt:
        ops = _operator_xuids(after)
        if ops:
            op_targets = [
                t for t in remaining_tgt
                if any(msa in ops for _pk, sid, msa, _ss in _pointer_rows(after)
                       if sid and sid.encode() == t)
            ]
            if len(op_targets) == 1:
                pairs.append((remaining_src[0], op_targets[0]))
                used_src.add(remaining_src[0])
                used_tgt.add(op_targets[0])
                remaining_src, remaining_tgt = [], [t for t in remaining_tgt if t != op_targets[0]]

    if len(remaining_src) == 1 and len(remaining_tgt) == 1:
        pairs.append((remaining_src[0], remaining_tgt[0]))
        used_src.add(remaining_src[0])
        used_tgt.add(remaining_tgt[0])
        remaining_src, remaining_tgt = [], []

    pairs.sort(key=lambda p: p[1])
    return {
        "pairs": [[s.decode(), t.decode()] for s, t in pairs],
        "overwrite": overwrite,
        "alreadyDone": [k.decode() for k in sorted(done)],
        "unmatchedNew": len(remaining_tgt),
        "unmatchedSources": len(remaining_src),
    }


def _world_version(world):
    v = world.version()
    return list(v) if v else []


def _opts_from_payload(payload):
    return SimpleNamespace(
        allow_overwrite=list(payload.get("allow_overwrite") or []),
        allow_version_mismatch=bool(payload.get("allow_version_mismatch")),
    )


def _maps_from_payload(payload):
    return ["%s=%s" % (src, dst) for src, dst in payload.get("mappings") or []]


def _structured_pairs(source, target, payload, puts):
    pairs, uid_map = [], {}
    src_names, tgt_names = _world_names(source), _world_names(target)
    for src_sel, dst_sel in payload.get("mappings") or []:
        sk, tk = m.resolve(source, src_sel), m.resolve(target, dst_sel)
        src_c, dst_c = source.player(sk)[1], target.player(tk)[1]
        merged_c = nbt.loads(puts[tk])[1]
        _merged, notes = m.merge(src_c, dst_c)
        old, new = m.val(src_c, "UniqueID"), m.val(dst_c, "UniqueID")
        if old != new:
            uid_map[old] = new
        maps_needed = set()
        m.collect_maps(merged_c, nbt.COMP, maps_needed)
        warnings = ["Filled map %d is in the inventory but its map record is not "
                    "in the server world." % mid for mid in sorted(maps_needed)
                    if b"map_%d" % mid not in target.kv]
        pairs.append({
            "sourceKey": sk.decode(), "targetKey": tk.decode(),
            "sourceName": src_names.get(sk), "targetName": tgt_names.get(tk),
            "source": _summary_dict(src_c),
            "targetNow": _summary_dict(dst_c),
            "result": _summary_dict(merged_c),
            "copiedTags": notes["copied"],
            "keptTags": notes["kept"],
            "droppedTags": notes["dropped"],
            "serverOnlyTags": notes["server_only"],
            "warnings": warnings,
        })
    return pairs, uid_map


def _preview_dict(source, target, payload):
    puts, text, plan_id = m.build_plan(source, target,
                                       _maps_from_payload(payload),
                                       _opts_from_payload(payload))
    pairs, uid_map = _structured_pairs(source, target, payload, puts)
    changes, _report = m.owner_changes(target, uid_map)
    return {
        "planId": plan_id,
        "putsCount": len(puts),
        "pairs": pairs,
        "ownerChangedRecords": len(changes),
        "ownerRecords": [k.decode("utf-8", "replace")[:60] for k in sorted(changes)],
        "warnings": [w for p in pairs for w in p["warnings"]],
        "details": text,
    }


def _extract_world(zip_path, work_dir):
    os.makedirs(work_dir, exist_ok=True)
    dest = os.path.join(work_dir, "server_world")
    if os.path.isdir(dest):
        shutil.rmtree(dest)
    m.unzip_safe(zip_path, dest)
    return m.find_world(dest)


def _canon_arc(rel):
    """Canonical server-side names for the entries detection tolerates in
    any case: level.dat, db/, db/CURRENT. Everything else is kept as-is."""
    parts = rel.split("/")
    if len(parts) == 1 and parts[0].lower() == "level.dat":
        return "level.dat"
    if parts and parts[0].lower() == "db":
        if len(parts) == 2 and parts[1].lower() == "current":
            return "db/CURRENT"
        return "db/" + "/".join(parts[1:]) if len(parts) > 1 else "db"
    return rel


def _package_world(world_dir, out_zip):
    """Zip a world folder as a server-ready .mcworld: level.dat at the zip
    root, and none of the migration staging/backup folders."""
    root = m.find_world(world_dir)
    if m._ci_child(root, "level.dat") is None:
        raise m.Abort("world folder has no level.dat at its root; refusing to package it")
    if os.path.exists(out_zip):
        os.remove(out_zip)
    seen = set()
    with zipfile.ZipFile(out_zip, "w", zipfile.ZIP_DEFLATED) as z:
        for rel, p in m.files_under(root):
            parts = rel.split("/")
            if any(marker in part for part in parts for marker in SKIP_MARKERS):
                continue
            arc = _canon_arc(rel)
            if arc in seen:
                continue
            seen.add(arc)
            z.write(p, arc)
    with zipfile.ZipFile(out_zip) as z:
        if "level.dat" not in z.namelist():
            raise m.Abort("packaged world is missing level.dat at the zip root")
    return out_zip


# ------------------------------------------------------------------ callable API
def ping():
    return _run(lambda: (ldb._lib(), {"python": sys.version.split()[0]})[1])


def inspect_world(path, scratch_dir):
    def go():
        with _Scratch(scratch_dir) as tmp:
            w = m.World(path, tmp)
            names = _world_names(w)
            return {
                "worldVersion": _world_version(w),
                "records": [_record_info(w, k, names) for k in w.records()],
                "pointerCount": len(w.pointers()),
            }
    return _run(go)


def find_new_players(before_path, after_path, scratch_dir):
    def go():
        with _Scratch(scratch_dir) as tmp:
            before, after = m.World(before_path, tmp), m.World(after_path, tmp)
            new_keys = [k for k in after.records() if k not in before.kv]
            b_names, a_names = _world_names(before), _world_names(after)
            auto = _auto_mappings(before, after)
            return {
                "beforeVersion": _world_version(before),
                "afterVersion": _world_version(after),
                "beforeRecords": [_record_info(before, k, b_names) for k in before.records()],
                "afterRecords": [_record_info(after, k, a_names) for k in after.records()],
                "newKeys": [k.decode() for k in new_keys],
                "autoMappings": auto["pairs"],
                "autoOverwrite": auto["overwrite"],
                "alreadyDone": auto["alreadyDone"],
                "unmatchedNew": auto["unmatchedNew"],
                "unmatchedSources": auto["unmatchedSources"],
                # True when the "server" file's database is record-for-record
                # identical to the original: the user re-picked the original
                # world, or downloaded before ever joining the server. The UI
                # turns this into a clear "join the server first" rescue path
                # instead of a confusing empty match list.
                "worldsEqual": before.kv == after.kv,
            }
    return _run(go)


def build_preview(source_path, target_path, payload_json, scratch_dir):
    def go():
        payload = json.loads(payload_json)
        with _Scratch(scratch_dir) as tmp:
            source, target = m.World(source_path, tmp), m.World(target_path, tmp)
            return _preview_dict(source, target, payload)
    return _run(go)


def apply_migration(source_path, server_zip_path, work_dir, backup_dir,
                    payload_json, scratch_dir):
    backup_path = None
    try:
        payload = json.loads(payload_json)
        confirm = payload.get("confirm_plan_id")
        os.makedirs(work_dir, exist_ok=True)
        os.makedirs(backup_dir, exist_ok=True)
        target_dir = _extract_world(server_zip_path, work_dir)
        with _Scratch(scratch_dir) as tmp:
            source, target = m.World(source_path, tmp), m.World(target_dir, tmp)
            puts, _text, plan_id = m.build_plan(
                source, target, _maps_from_payload(payload), _opts_from_payload(payload))
            if confirm != plan_id:
                raise m.Abort("The plan changed since the preview (plan %s does not "
                              "match %s). Nothing was written; please preview again."
                              % (confirm, plan_id))
            m.assert_stopped(target_dir)
            backup_path, n_files = m.backup(target_dir, backup_dir)
            m.apply_plan(target_dir, target.kv, puts, lambda _msg: None)
            out_zip = os.path.join(work_dir, "migrated-world-%s.mcworld"
                                   % time.strftime("%Y%m%d-%H%M%S"))
            _package_world(target_dir, out_zip)
            return json.dumps(_jsonable({
                "ok": True,
                "planId": plan_id,
                "putsCount": len(puts),
                "backupPath": backup_path,
                "backupName": os.path.basename(backup_path),
                "backupFiles": n_files,
                "outputPath": out_zip,
            }))
    except Exception as e:  # noqa: BLE001 - report, never throw across JNI
        out = _error_dict(e)
        if backup_path:
            out["backupPath"] = backup_path
            out["backupName"] = os.path.basename(backup_path)
        return json.dumps(out)


def restore_backup(backup_path, work_dir):
    def go():
        os.makedirs(work_dir, exist_ok=True)
        staging = tempfile.mkdtemp(prefix="restore-", dir=work_dir)
        try:
            m.unzip_safe(backup_path, staging)
            root = m.find_world(staging)
        except BaseException:
            shutil.rmtree(staging, ignore_errors=True)
            raise
        out_zip = os.path.join(work_dir, "restored-world-%s.mcworld"
                               % time.strftime("%Y%m%d-%H%M%S"))
        _package_world(root, out_zip)
        with _Scratch(os.path.join(work_dir, "scratch")) as tmp:
            version = _world_version(m.World(root, tmp))
        return {
            "outputPath": out_zip,
            "backupName": os.path.basename(backup_path),
            "worldVersion": version,
        }
    return _run(go)
