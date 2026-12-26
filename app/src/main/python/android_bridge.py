"""Structured Android adapter for the supplied migration engine.

This module never calls migrate.main(), parses stdout, or exits the process. All
writes are confined to the app-supplied working directory; input archives are
only opened for reading. The original migrate.py functions perform planning,
backups, atomic writes and verification.
"""
import hashlib
import os
import shutil
import stat
import struct
import tempfile
import traceback
import uuid
import zipfile
from types import SimpleNamespace

import ldb
import migrate as m
import nbt


class AppError(Exception):
    def __init__(self, message, code="invalid_input"):
        super().__init__(message)
        self.code = code


def _ok(**values):
    return dict(ok=True, **values)


def _error(exc, **extra):
    message = str(exc)
    lower = message.lower()
    code = getattr(exc, "code", "migration_error")
    if isinstance(exc, AppError):
        plain = message
    elif isinstance(exc, zipfile.BadZipFile):
        plain = "This file is not a valid ZIP or .mcworld archive. Choose a fresh Minecraft export."
        code = "invalid_archive"
    elif isinstance(exc, (MemoryError,)):
        plain = "There is not enough memory to process this world. Close other apps and try again; no picked files were changed."
        code = "memory"
    elif isinstance(exc, PermissionError):
        plain = "The app could not read or write its private storage. Free some space and try again."
        code = "storage"
    elif isinstance(exc, RuntimeError) and ("password" in lower or "encrypt" in lower):
        plain = "This archive is encrypted. Export an unencrypted Minecraft world and try again."
        code = "encrypted_archive"
    elif "unsafe path" in lower or "unsafe archive" in lower:
        plain = "This archive contains unsafe paths and was not opened. Choose a normal Minecraft export."
        code = "unsafe_archive"
    elif "no bedrock world" in lower or "db/current" in lower or "not a world backup" in lower:
        plain = "This is not a complete Bedrock world. Choose an export containing level.dat and db/CURRENT."
        code = "invalid_world"
    elif "libmcleveldb" in lower:
        plain = "The bundled LevelDB engine could not load. Reinstall the app; this build supports arm64-v8a Android devices."
        code = "native_library"
    elif "already has items or xp" in lower:
        plain = "This server player already has items or XP. If this is definitely the right account, enable Allow overwrite for that player and preview again."
        code = "target_used"
    elif "belongs to another player" in lower:
        plain = "This server record belongs to another player in the original world. It was not changed; choose a different record."
        code = "wrong_player"
    elif "older than the source" in lower:
        plain = "The server world is older than the original. Update BDS, or explicitly allow a version mismatch if you understand the risk."
        code = "version_mismatch"
    elif "cannot read the world version" in lower:
        plain = "The world version could not be read. Use a normal Bedrock export, or explicitly allow a version mismatch if you are sure."
        code = "version_missing"
    elif "format_version differs" in lower:
        plain = "These player records use different formats. Update BDS to the same or a newer version and try again."
        code = "player_version"
    elif "lacks tags" in lower or "unreadable nbt" in lower or "cannot re-encode" in lower:
        plain = "A player record is damaged or uses an unsupported format. It was not changed; try a fresh export from a compatible Bedrock version."
        code = "invalid_player"
    elif "in use" in lower or "running server" in lower:
        plain = "The world is in use. Stop BDS and download the world again before continuing."
        code = "world_locked"
    elif "--confirm" in lower or "plan id" in lower or "changed since the plan" in lower:
        plain = "The preview changed or its confirmation is incorrect. Preview again before applying; nothing was written."
        code = "plan_changed"
    elif "verification failed" in lower or "backup verification" in lower:
        plain = "Verification failed. The migration was stopped; do not upload the output. Keep any backup that was created."
        code = "verification"
    elif "iteration failed" in lower or "cannot open" in lower or "corrupt" in lower:
        plain = "The world database could not be opened. It may be incomplete or damaged; re-export it after stopping the server."
        code = "database"
    elif isinstance(exc, (OSError, nbt.NBTError)):
        plain = "The world could not be read safely. It may be incomplete or damaged; choose a fresh Minecraft export."
        code = "read_error"
    elif isinstance(exc, m.Abort):
        plain = message
    else:
        plain = "The migration could not finish safely. No picked files were changed. Try again with a fresh export."
        code = "unexpected"
    result = {"ok": False, "code": code, "error": plain}
    if code == "unexpected":
        result["details"] = traceback.format_exc()
    result.update(extra)
    return result


def _safe(fn, *args):
    try:
        return fn(*args)
    except Exception as exc:
        return _error(exc)


def configure(library_path=None):
    def action():
        ldb.set_library(library_path)
        ldb._lib()
        return _ok()
    return _safe(action)


def _key(key):
    return key.decode("utf-8", "replace")


def _text(value):
    if isinstance(value, bytes):
        return value.decode("utf-8", "replace")
    return value


def _workspace(path):
    if not path:
        raise AppError("The app could not create its private working folder. Free some space and try again.", "storage")
    os.makedirs(path, exist_ok=True)
    return path


def _archive(path):
    if not os.path.isfile(path):
        raise AppError("The selected file is no longer available. Pick it again.", "missing_file")
    if not zipfile.is_zipfile(path):
        raise AppError("This file is not a valid ZIP or .mcworld archive. Choose a fresh Minecraft export.", "invalid_archive")
    with zipfile.ZipFile(path) as z:
        seen, roots = set(), set()
        for i in z.infolist():
            name = i.filename
            parts = name.rstrip("/").split("/")
            if name.startswith(("/", "\\")) or "\\" in name or ".." in parts or ":" in parts[0] or "\0" in name:
                raise AppError("This archive contains unsafe paths and was not opened. Choose a normal Minecraft export.", "unsafe_archive")
            if stat.S_ISLNK(i.external_attr >> 16):
                raise AppError("This archive contains links instead of world files. Choose a normal Minecraft export.", "unsafe_archive")
            normalized = "/".join(parts)
            if normalized in seen:
                raise AppError("This archive contains duplicate paths. Choose a fresh Minecraft export.", "invalid_archive")
            seen.add(normalized)
            if i.flag_bits & 1:
                raise AppError("This archive is encrypted. Export an unencrypted Minecraft world and try again.", "encrypted_archive")
            if parts[-2:] == ["db", "CURRENT"] and not _temporary_world_path(name):
                roots.add("/".join(parts[:-2]))
        if len(roots) != 1:
            raise AppError("This archive must contain exactly one Bedrock world with db/CURRENT. Choose a single world export.", "invalid_world")
        root = roots.pop()
        level = (root + "/" if root else "") + "level.dat"
        if level not in seen:
            raise AppError("This archive is missing level.dat. Choose a complete Bedrock world export.", "invalid_world")
        with z.open(level) as f:
            data = f.read(8)
            if len(data) != 8:
                raise AppError("level.dat is incomplete. Choose a fresh Bedrock world export.", "invalid_world")
        with z.open(level) as f:
            payload = f.read()[8:]
        try:
            nbt.loads(payload)
        except (nbt.NBTError, UnicodeDecodeError) as exc:
            raise AppError("level.dat is damaged or uses an unsupported format. Choose a fresh Bedrock world export.", "invalid_world") from exc


def _validate_world(world):
    level = os.path.join(world.dir, "level.dat")
    if not os.path.isfile(level):
        raise AppError("This world is missing level.dat. Choose a complete Bedrock world export.", "invalid_world")
    with open(level, "rb") as f:
        data = f.read()
    if len(data) < 8:
        raise AppError("level.dat is incomplete. Choose a fresh Bedrock world export.", "invalid_world")
    try:
        nbt.loads(data[8:])
    except (nbt.NBTError, UnicodeDecodeError) as exc:
        raise AppError("level.dat is damaged or uses an unsupported format. Choose a fresh Bedrock world export.", "invalid_world") from exc


def _world(path, tmp):
    if os.path.isfile(path):
        _archive(path)
    world = m.World(path, tmp)
    _validate_world(world)
    return world


def _float(value):
    if value is None:
        return None
    try:
        return m.flt(value)
    except (struct.error, TypeError):
        return None


def _items(comp):
    return {name: m.stacks(comp, name) for name in ("Inventory", "Armor", "Offhand", "EnderChestInventory")}


def _player(world, key):
    comp = world.player(key)[1]
    items = _items(comp)
    pos = m.val(comp, "Pos", (0, []))[1]
    rotation = m.val(comp, "Rotation", (0, []))[1]
    return {
        "key": _key(key),
        "label": "Me (phone host)" if key == m.LOCAL else "Friend / network player",
        "level": m.val(comp, "PlayerLevel"),
        "xp_progress": _float(m.val(comp, "PlayerLevelProgress")),
        "dimension": m.val(comp, "DimensionId"),
        "position": [_float(x) for x in pos],
        "rotation": [_float(x) for x in rotation],
        "unique_id": m.val(comp, "UniqueID"),
        "counts": {name: len(value) for name, value in items.items()},
        "items": items,
        "used": m.looks_used(comp),
        "pointers": [_key(p) for p, sid in sorted(world.pointers().items()) if sid == key],
    }


def _world_info(world):
    with open(os.path.join(world.dir, "level.dat"), "rb") as f:
        root = nbt.loads(f.read()[8:])[1]
    name = _text(m.val(root, "LevelName"))
    return {
        "name": name if isinstance(name, str) else None,
        "version": list(world.version()) if world.version() else [],
        "players": [_player(world, k) for k in world.records()],
        "pointers": [{"key": _key(k), "server_id": _key(v)} for k, v in sorted(world.pointers().items())],
    }


def inspect_world(path, workspace):
    def action():
        with tempfile.TemporaryDirectory(dir=_workspace(workspace)) as tmp:
            world = _world(path, tmp)
            return _ok(world=_world_info(world))
    return _safe(action)


def _new_keys(source, target):
    return sorted(k for k in target.records() if k.startswith(m.PS) and k not in source.kv)


def discover(source_path, target_path, workspace):
    def action():
        with tempfile.TemporaryDirectory(dir=_workspace(workspace)) as tmp:
            source, target = _world(source_path, tmp), _world(target_path, tmp)
            new = _new_keys(source, target)
            recognized = [k for k in source.records() if k != m.LOCAL and k in target.kv]
            return _ok(
                original=_world_info(source), server=_world_info(target),
                new_players=[_player(target, k) for k in new],
                recognized=[_key(k) for k in recognized],
                message=("No new server player records were found. If a friend already has their items, no migration is needed. Otherwise join once, leave, stop BDS, and download the world again." if not new else None),
            )
    return _safe(action)


def _maps(source, target, maps):
    if not maps:
        raise AppError("Choose at least one player to migrate. Unmapped players will be left untouched.", "no_mapping")
    new = set(_new_keys(source, target))
    sources, targets, result = set(), set(), []
    for spec in maps:
        if not isinstance(spec, str) or "=" not in spec:
            raise AppError("A player match is incomplete. Choose a source and a new server record.", "invalid_mapping")
        a, b = spec.split("=", 1)
        sk, tk = m.resolve(source, a), m.resolve(target, b)
        if sk not in source.records():
            raise AppError("Only real player records from the original world can be matched; pointers are not player data.", "invalid_mapping")
        if tk not in new:
            raise AppError("The target must be a new player_server_ record created after joining the server. Choose a different record.", "invalid_mapping")
        if sk in sources or tk in targets:
            raise AppError("Each original player and each new server record may be matched only once.", "duplicate_mapping")
        sources.add(sk); targets.add(tk); result.append(spec)
    return result


def _options(allow_overwrite, allow_version_mismatch):
    return SimpleNamespace(allow_overwrite=list(allow_overwrite or []), allow_version_mismatch=bool(allow_version_mismatch))


def _render(t, value):
    if t == nbt.END:
        return "not present"
    if t in (nbt.FLOAT, nbt.DOUBLE):
        try:
            return str(struct.unpack("<f" if t == nbt.FLOAT else "<d", value)[0])
        except (struct.error, TypeError):
            return repr(value)
    if t == nbt.STR:
        return _text(value)
    if t == nbt.BARR:
        return value.hex()
    if t in (nbt.IARR, nbt.LARR):
        fmt = "<i" if t == nbt.IARR else "<q"
        size = 4 if t == nbt.IARR else 8
        return "[" + ", ".join(str(struct.unpack(fmt, value[i:i + size])[0]) for i in range(0, len(value), size)) + "]"
    if t == nbt.LIST:
        return "[" + ", ".join(_render(value[0], x) for x in value[1]) + "]"
    if t == nbt.COMP:
        return "{" + ", ".join("%s: %s" % (n, _render(et, x)) for n, et, x in value) + "}"
    return str(value)


def _diff(old, new, path=""):
    old_map = {n: (t, v) for n, t, v in old}
    new_map = {n: (t, v) for n, t, v in new}
    out = []
    for name in list(old_map) + [n for n in new_map if n not in old_map]:
        before, after = old_map.get(name), new_map.get(name)
        if before == after:
            continue
        field = (path + "." if path else "") + name
        if before and after and before[0] == after[0] == nbt.COMP:
            out.extend(_diff(before[1], after[1], field))
        elif before and after and before[0] == after[0] == nbt.LIST and before[1][0] == after[1][0] == nbt.COMP:
            # Keep inventory lists together so the UI can show every item and slot.
            if name in ("Inventory", "Armor", "Offhand", "EnderChestInventory"):
                out.append({"field": field, "before": _render(*before), "after": _render(*after)})
            else:
                old_list, new_list = before[1][1], after[1][1]
                for i in range(max(len(old_list), len(new_list))):
                    if i >= len(old_list):
                        out.append({"field": field + "[%d]" % i, "before": "not present", "after": _render(nbt.COMP, new_list[i])})
                    elif i >= len(new_list):
                        out.append({"field": field + "[%d]" % i, "before": _render(nbt.COMP, old_list[i]), "after": "not present"})
                    elif old_list[i] != new_list[i]:
                        out.extend(_diff(old_list[i], new_list[i], field + "[%d]" % i))
        else:
            out.append({"field": field, "before": _render(*before) if before else "not present", "after": _render(*after) if after else "not present"})
    return out


def _details(source, target, maps, puts):
    players, records = [], []
    mapped = set()
    for spec in maps:
        a, b = spec.split("=", 1)
        sk, tk = m.resolve(source, a), m.resolve(target, b)
        mapped.add(tk)
        src, dst = source.player(sk)[1], target.player(tk)[1]
        merged, notes = m.merge(src, dst)
        root = nbt.loads(puts[tk])
        players.append({
            "source": _player(source, sk), "target": _player(target, tk),
            "result": _player_data(merged, _key(tk)),
            "copied": notes["copied"], "kept": notes["kept"], "dropped": notes["dropped"],
            "server_only": notes["server_only"],
            "changes": _diff(dst, root[1]),
        })
    for key, value in sorted(puts.items()):
        if key in mapped:
            continue
        try:
            before, after = nbt.loads(target.kv[key])[1], nbt.loads(value)[1]
            changes = _diff(before, after)
        except nbt.NBTError:
            changes = [{"field": "record", "before": "changed", "after": "changed"}]
        records.append({"key": _key(key), "changes": changes})
    return players, records


def _player_data(comp, key):
    items = _items(comp)
    return {
        "key": key, "level": m.val(comp, "PlayerLevel"), "xp_progress": _float(m.val(comp, "PlayerLevelProgress")),
        "dimension": m.val(comp, "DimensionId"), "position": [_float(x) for x in m.val(comp, "Pos", (0, []))[1]],
        "rotation": [_float(x) for x in m.val(comp, "Rotation", (0, []))[1]],
        "unique_id": m.val(comp, "UniqueID"), "counts": {name: len(value) for name, value in items.items()},
        "items": items,
    }


def _plan(source, target, maps, allow_overwrite, allow_version_mismatch):
    maps = _maps(source, target, maps)
    puts, _report, plan_id = m.build_plan(source, target, maps, _options(allow_overwrite, allow_version_mismatch))
    players, records = _details(source, target, maps, puts)
    warnings = []
    for spec in maps:
        _, b = spec.split("=", 1)
        tk = m.resolve(target, b)
        needed = set()
        m.collect_maps(nbt.loads(puts[tk])[1], nbt.COMP, needed)
        for mid in sorted(needed):
            if b"map_%d" % mid not in target.kv:
                warnings.append("Filled map %d is in the inventory but its map record is not in the BDS world." % mid)
    return puts, plan_id, players, records, warnings


def preview(source_path, target_path, maps, allow_overwrite, allow_version_mismatch, workspace):
    def action():
        with tempfile.TemporaryDirectory(dir=_workspace(workspace)) as tmp:
            source, target = _world(source_path, tmp), _world(target_path, tmp)
            puts, plan_id, players, records, warnings = _plan(source, target, maps, allow_overwrite, allow_version_mismatch)
            return _ok(plan_id=plan_id, record_count=len(puts), players=players, references=records, warnings=warnings)
    return _safe(action)


def _hash(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def _temporary_world_path(rel):
    return any(part.startswith(("db.pre-migration", "db.staging-", "db.restoring-", "db.replaced-")) for part in rel.split("/"))


def _pack(world_dir, output):
    manifest = {}
    temp = output + ".tmp"
    try:
        with zipfile.ZipFile(temp, "w", zipfile.ZIP_DEFLATED, compresslevel=6, allowZip64=True) as z:
            for rel, path in m.files_under(world_dir):
                if _temporary_world_path(rel):
                    continue
                if os.path.islink(path):
                    raise AppError("The working world contains a link instead of a world file. Nothing was exported.", "unsafe_archive")
                manifest[rel] = _hash(path)
                z.write(path, rel)
        with zipfile.ZipFile(temp) as z:
            names = z.namelist()
            if "level.dat" not in names or "db/CURRENT" not in names:
                raise AppError("The output is missing level.dat or db/CURRENT. Nothing was exported.", "invalid_world")
            if any(_temporary_world_path(name) for name in names):
                raise AppError("The output contains a temporary migration folder. Nothing was exported.", "invalid_world")
            for rel, digest in manifest.items():
                h = hashlib.sha256()
                with z.open(rel) as f:
                    for chunk in iter(lambda: f.read(1024 * 1024), b""):
                        h.update(chunk)
                if h.hexdigest() != digest:
                    raise AppError("The output verification failed. Nothing was exported.", "verification")
        os.replace(temp, output)
    finally:
        if os.path.exists(temp):
            os.remove(temp)
    return len(manifest)


def apply(source_path, target_path, maps, allow_overwrite, allow_version_mismatch, confirmation, workspace):
    backup_path = None
    work = None
    try:
        workspace = _workspace(workspace)
        with tempfile.TemporaryDirectory(dir=workspace) as tmp:
            _archive(target_path)
            work = tempfile.mkdtemp(prefix="work-", dir=workspace)
            m.unzip_safe(target_path, work)
            target_dir = m.find_world(work)
            m.assert_stopped(target_dir)
            source, target = _world(source_path, tmp), _world(target_dir, tmp)
            puts, plan_id, players, records, warnings = _plan(source, target, maps, allow_overwrite, allow_version_mismatch)
            if confirmation != plan_id:
                raise AppError("The preview changed or its confirmation is incorrect. Preview again before applying; nothing was written.", "plan_changed")
            del source
            backup_dir = os.path.join(workspace, "backups")
            backup_path, backup_files = m.backup(target_dir, backup_dir)
            old = m.apply_plan(target_dir, target.kv, puts, lambda message: None)
            output = os.path.join(workspace, "migrated-%s.mcworld" % uuid.uuid4().hex)
            output_files = _pack(target_dir, output)
            # Reopen the exported database and compare every record, not just player records.
            expected = dict(target.kv); expected.update(puts)
            if _world(output, tmp).kv != expected:
                raise AppError("The exported world failed verification. Do not upload it; keep the backup.", "verification")
            if os.path.isdir(old):
                shutil.rmtree(old, ignore_errors=True)
            return _ok(plan_id=plan_id, output_path=output, backup_path=backup_path,
                       backup_files=backup_files, output_files=output_files, record_count=len(puts),
                       output_sha256=_hash(output), backup_sha256=_hash(backup_path), verified=True,
                       players=players, references=records, warnings=warnings)
    except Exception as exc:
        return _error(exc, backup_path=backup_path)
    finally:
        if work and os.path.isdir(work):
            shutil.rmtree(work, ignore_errors=True)


def restore(backup_path, workspace):
    def action():
        workspace_dir = _workspace(workspace)
        with tempfile.TemporaryDirectory(dir=workspace_dir) as tmp:
            _archive(backup_path)
            work = os.path.join(tmp, "restore")
            os.makedirs(work)
            m.unzip_safe(backup_path, work)
            target_dir = m.find_world(work)
            before = m.World(target_dir, tmp)
            _validate_world(before)
            output = os.path.join(workspace_dir, "restored-%s.mcworld" % uuid.uuid4().hex)
            files = _pack(target_dir, output)
            if _world(output, tmp).kv != before.kv:
                raise AppError("The restored world failed verification. Nothing was exported.", "verification")
            return _ok(output_path=output, output_files=files, output_sha256=_hash(output), verified=True)
    return _safe(action)
