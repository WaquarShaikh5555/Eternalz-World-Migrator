# Bedrock player-data migration (phone world -> Dedicated Server)

## What your world contains
| Record | Meaning |
|---|---|
| `~local_player` | you: level 7, 36 inventory stacks |
| `player_server_517957ba-...` | your friend: level 4, 24 stacks + shield |
| `player_1102f71a-...`, `player_b3ccbbd6-...` | only pointers to your friend's record |

The server never reads `~local_player` for a network login, so your items look lost.
The database stores UUIDs, not XUIDs, so this tool finds your record instead of guessing it.

## Install (Termux from F-Droid)
    pkg update && pkg install python clang git zlib unzip
    cd ~ && unzip /sdcard/Download/mc-migrate.zip && cd mc-migrate
    sh build.sh
    python test_migrate.py /sdcard/Download/YOURWORLD.mcworld   # must end ALL TESTS PASSED

Work inside `~`, not `/sdcard` (shared storage has unreliable locking/renames).
Run `termux-setup-storage` once so Termux can read Downloads.

## Migrate
BDS does not run natively on Android. If your server is on a PC or host, copy the
world folder (`worlds/<name>/`) to the phone, migrate, and copy it back.

1. Keep `online-mode=true` in server.properties and keep it that way (changing login mode can change player IDs).
2. Stop BDS. Copy the world folder to `~/before`.
3. Start BDS. **Only you** join, do not pick anything up, then leave. Stop BDS.
4. Copy the world folder to `~/bds-world`. Then:

        python migrate.py newplayers ~/before ~/bds-world

   The `NEW player_server_...` line is your BDS record. The server log also prints your name and XUID on join.
5. Dry run (changes nothing):

        python migrate.py migrate --source /sdcard/Download/YOURWORLD.mcworld \
          --target ~/bds-world --map local=player_server_YOURS

   Read every line: level, items, ender chest, position.
6. Apply, using the PLAN ID it printed:

        python migrate.py migrate ...same arguments... --apply --confirm PLANID

7. Copy the whole folder back (replace the old world folder; do not merge into it, and delete
   nothing until tested). `db.pre-migration-*` inside it can be left out of the upload.
8. Start BDS, join, check. Keep the backup until you are happy.

`--map local=xuid:YOUR_XUID` also works when the server used the usual XUID-derived ID
(a hint from community libraries, not a Mojang guarantee). It aborts if nothing matches.

## Your friend
Let him join once, then check what the server did:

    python migrate.py newplayers ~/before-friend ~/after-friend

- **No NEW record** and his items are there: the server recognised his old record. Do nothing.
- **A NEW record** (empty inventory): add `--map player_server_517957ba-f10b-4353-a0ab-8d400b92abc1=player_server_HIS`.
  He has pets in the world; their owner reference is moved to his new ID.

## What each step of `migrate` does
1. Copies the source db to scratch space and reads it (your originals are never opened).
2. Refuses if the BDS world is locked by a running server, then reads a scratch copy.
3. Validates: both records decode and re-encode byte-exactly, required tags exist,
   versions are compatible, the target exists, is empty, and is not another player's record.
4. (apply) Zips the whole BDS world and checks every file's SHA-256.
5. (apply) Writes to a staged copy of db/ in one synced batch, compares every record,
   then swaps folders. If any check fails the live db is not touched.

## Merge rules
- From your original: inventory, armour, offhand, hotbar slot, ender chest, XP, position,
  rotation, dimension, spawn point, health/hunger attributes, recipes and other gameplay tags.
- Kept from BDS: UniqueID, entity StorageKey, identifier, abilities and permission levels
  (so you will not be op automatically; set that on the server).
- Game mode: your local record has none, so the BDS record's value stays.
- `ActiveEffects` is removed if your original had none. Other server-only tags stay.
- Pets, leads and village reputation tied to the old UniqueID are repointed.
- Never created or deleted: player records, pointer records. Never changed: unmapped players.

## Undo
    python migrate.py restore --backup ~/migration-backups/bds-backup-....zip --target ~/bds-world
The current world is moved aside, not deleted. Restoring also reverts any play after the backup.

## Overrides (use only if you understand the message)
`--allow-overwrite player_server_X` target already has items (you picked something up after joining).
`--allow-version-mismatch` BDS older than the source world. Updating BDS is safer.

## Verification status
Tested on your actual export with a simulated BDS world (fresh records added for two players).
NOT tested: a real BDS launch, or a real Android phone. The first real run should be on a copy.

## Sources
- Record layout: github.com/cjwatson/minecraft-convert-local-player, Mojang bug BDS-5121
- LevelDB: github.com/Amulet-Team/leveldb-mcpe @ 4846fc72 (bundled, BSD licence)
- XUID hint: github.com/cinnabar-mc/cinnabar-api/pull/4 (describes gophertunnel)
