#!/usr/bin/env python3
import hashlib
import os
from pathlib import Path
import shutil
import struct
import sys
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "mc-migrate"))
sys.path.insert(0, str(ROOT / "app/src/main/python"))
import android_bridge as bridge
import create_fixture as fixture
import ldb, migrate as m, nbt


class BridgeTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.original = self.root / "original.mcworld"
        fixture.archive(self.original)
        self.server = self.root / "server.mcworld"
        self.make_server(self.server)
        self.workspace = self.root / "workspace"
        self.workspace.mkdir()

    def tearDown(self):
        self.tmp.cleanup()

    def make_server(self, output, used=False, old_version=False, temp_folder=False):
        root = self.root / (output.stem + "-world")
        root.mkdir(exist_ok=True)
        with zipfile.ZipFile(self.original) as z: z.extractall(root)
        with tempfile.TemporaryDirectory() as scratch:
            source = m.World(str(root), scratch)
        puts = {}
        for source_key, target_key, uid, storage in (
            (fixture.LOCAL, fixture.ME, -900001, b"\0\0\0\2\0\0\0\1"),
            (fixture.FRIEND, fixture.NEW_FRIEND, -900002, b"\0\0\0\2\0\0\0\2"),
        ):
            name, comp = nbt.loads(source.kv[source_key])
            for n, t, v in comp:
                if n in ("Inventory", "Armor", "Offhand", "EnderChestInventory"):
                    for item in v[1]: self.setv(item, "Name", nbt.STR, b""); self.setv(item, "Count", nbt.BYTE, 0)
            self.setv(comp, "UniqueID", nbt.LONG, uid)
            self.setv(comp, "PlayerLevel", nbt.INT, 0)
            self.setv(comp, "PlayerLevelProgress", nbt.FLOAT, struct.pack("<f", 0))
            self.setv(comp, "ActiveEffects", nbt.LIST, (nbt.COMP, []))
            self.setv(comp, "Dead", nbt.BYTE, 1)
            self.setv(comp, "DeathTime", nbt.SHORT, 10)
            self.setv(comp, "GameType", nbt.INT, 1)
            storage_comp = m.val(m.val(comp, "internalComponents"), "EntityStorageKeyComponent")
            self.setv(storage_comp, "StorageKey", nbt.STR, storage)
            if used and target_key == fixture.ME:
                inv = m.val(comp, "Inventory"); inv[1][0] = fixture.item("minecraft:dirt", 1, 0)
            puts[target_key] = nbt.dumps((name, comp))
        with ldb.DB(str(root / "db")) as db: db.write(puts)
        if old_version:
            data = (root / "level.dat").read_bytes(); name, comp = nbt.loads(data[8:])
            self.setv(comp, "lastOpenedWithVersion", nbt.LIST, (nbt.INT, [1, 20, 0, 0, 0]))
            payload = nbt.dumps((name, comp)); (root / "level.dat").write_bytes(struct.pack("<ii", 10, len(payload)) + payload)
        if temp_folder:
            old = root / "db.pre-migration-123" / "db"; old.mkdir(parents=True); (old / "CURRENT").write_text("ignore")
        with zipfile.ZipFile(output, "w", zipfile.ZIP_DEFLATED) as z:
            for p in sorted(root.rglob("*")):
                if p.is_file(): z.write(p, p.relative_to(root).as_posix())

    @staticmethod
    def setv(comp, name, t, value):
        for entry in comp:
            if entry[0] == name: entry[1], entry[2] = t, value; return
        comp.append([name, t, value])

    def maps(self):
        return ["local=" + fixture.ME.decode(), fixture.FRIEND.decode() + "=" + fixture.NEW_FRIEND.decode()]

    def preview(self, maps=None, overwrite=None, version=False, server=None):
        return bridge.preview(str(self.original), str(server or self.server), self.maps() if maps is None else maps, overwrite or [], version, str(self.workspace))

    def apply(self, plan, maps=None, overwrite=None, version=False, server=None):
        return bridge.apply(str(self.original), str(server or self.server), self.maps() if maps is None else maps, overwrite or [], version, plan, str(self.workspace))

    def read(self, path):
        with tempfile.TemporaryDirectory() as tmp: return m.World(str(path), tmp).kv

    def test_inspect_and_discovery(self):
        info = bridge.inspect_world(str(self.original), str(self.workspace))
        self.assertTrue(info["ok"]); self.assertEqual(info["world"]["name"], "Eternalz Fixture")
        self.assertEqual({x["key"] for x in info["world"]["players"]}, {fixture.LOCAL.decode(), fixture.FRIEND.decode(), fixture.UNMAPPED.decode()})
        discovery = bridge.discover(str(self.original), str(self.server), str(self.workspace))
        self.assertTrue(discovery["ok"]); self.assertEqual({x["key"] for x in discovery["new_players"]}, {fixture.ME.decode(), fixture.NEW_FRIEND.decode()})
        self.assertTrue(all(x["level"] == 0 for x in discovery["new_players"]))
        self.assertTrue(all("selected" not in x for x in discovery["new_players"]))

    def test_preview_apply_restore_and_immutability(self):
        before_hash = hashlib.sha256(self.server.read_bytes()).hexdigest(); original_hash = hashlib.sha256(self.original.read_bytes()).hexdigest()
        before = self.read(self.server)
        preview = self.preview(); self.assertTrue(preview["ok"], preview); self.assertEqual(len(preview["plan_id"]), 12)
        self.assertEqual(preview["record_count"], 4)
        self.assertEqual({x["key"] for x in preview["references"]}, {"actorprefix0001", "VILLAGE_Test_PLAYERS"})
        for p in preview["players"]:
            self.assertTrue({"ActiveEffects", "Dead", "DeathTime"}.issubset(p["dropped"]))
            self.assertIn("GameType", p["server_only"])
            self.assertIn("UniqueID", p["kept"])
        self.assertEqual(hashlib.sha256(self.server.read_bytes()).hexdigest(), before_hash)
        wrong = self.apply("000000000000"); self.assertFalse(wrong["ok"]); self.assertEqual(wrong["code"], "plan_changed")
        result = self.apply(preview["plan_id"]); self.assertTrue(result["ok"], result); self.assertTrue(result["verified"])
        self.assertEqual(hashlib.sha256(self.server.read_bytes()).hexdigest(), before_hash)
        self.assertEqual(hashlib.sha256(self.original.read_bytes()).hexdigest(), original_hash)
        with zipfile.ZipFile(result["output_path"]) as z:
            self.assertIn("level.dat", z.namelist()); self.assertIn("db/CURRENT", z.namelist())
            self.assertFalse(any("db.pre-migration" in n for n in z.namelist()))
        after = self.read(result["output_path"]); self.assertEqual(set(before), set(after))
        self.assertEqual(after[fixture.UNMAPPED], before[fixture.UNMAPPED]); self.assertEqual(after[fixture.LOCAL], before[fixture.LOCAL])
        for key in before:
            if key.startswith(b"player_") and not key.startswith(m.PS): self.assertEqual(after[key], before[key])
        pet = nbt.loads(after[b"actorprefix0001"])[1]
        self.assertEqual(m.val(pet, "OwnerNew"), -900002); self.assertEqual(m.val(pet, "LeasherID"), -900002); self.assertEqual(m.val(pet, "OwnerID"), -900001)
        for key in (fixture.ME, fixture.NEW_FRIEND):
            comp = nbt.loads(after[key])[1]
            self.assertIsNone(nbt.get(comp, "ActiveEffects")); self.assertIsNone(nbt.get(comp, "Dead")); self.assertIsNone(nbt.get(comp, "DeathTime"))
        restored = bridge.restore(result["backup_path"], str(self.workspace)); self.assertTrue(restored["ok"], restored); self.assertTrue(restored["verified"])
        self.assertEqual(self.read(restored["output_path"]), before)

    def test_no_mapping_duplicate_and_used_target(self):
        self.assertEqual(self.preview([])["code"], "no_mapping")
        self.assertEqual(self.preview(["local=" + fixture.ME.decode(), fixture.FRIEND.decode() + "=" + fixture.ME.decode()])["code"], "duplicate_mapping")
        used = self.root / "used.mcworld"; self.make_server(used, used=True)
        refused = self.preview(server=used); self.assertFalse(refused["ok"]); self.assertEqual(refused["code"], "target_used")
        allowed = self.preview(overwrite=[fixture.ME.decode()], server=used); self.assertTrue(allowed["ok"], allowed)

    def test_version_mismatch_and_temporary_folders(self):
        old = self.root / "old.mcworld"; self.make_server(old, old_version=True, temp_folder=True)
        refused = self.preview(server=old); self.assertFalse(refused["ok"]); self.assertEqual(refused["code"], "version_mismatch")
        allowed = self.preview(version=True, server=old); self.assertTrue(allowed["ok"], allowed)
        result = self.apply(allowed["plan_id"], version=True, server=old); self.assertTrue(result["ok"], result)
        with zipfile.ZipFile(result["output_path"]) as z: self.assertFalse(any("db.pre-migration" in n for n in z.namelist()))

    def test_unsafe_archive(self):
        evil = self.root / "evil.mcworld"
        with zipfile.ZipFile(evil, "w") as z: z.writestr("../escape", "bad")
        result = bridge.inspect_world(str(evil), str(self.workspace)); self.assertFalse(result["ok"]); self.assertEqual(result["code"], "unsafe_archive")

    def test_compression_ids_2_and_4(self):
        data = fixture.records()
        for compression in (2, 4):
            db_path = self.root / ("db-" + str(compression))
            fixture.create_db(db_path, data, compression)
            self.assertTrue(list(db_path.glob("*.ldb")))
            with ldb.DB(str(db_path)) as db: self.assertEqual(dict(db.items()), data)


if __name__ == "__main__": unittest.main(verbosity=2)
