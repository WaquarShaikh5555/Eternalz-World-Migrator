# Eternalz World Migrator

An unofficial Android app that moves Minecraft Bedrock players from a phone
world onto a Bedrock Dedicated Server (BDS) **without losing their inventory,
XP or position**.

> Unofficial community tool. Not affiliated with Mojang or Microsoft.
> Always keep your own backup of the server world before changing it, and
> test the first migration on a copy.

## The problem

When a phone world is uploaded to BDS, the server never reads your
`~local_player` record for a network login — so your items look lost. The
database stores UUIDs, not XUIDs, so the player's new server record
(`player_server_<uuid>`) has to be found by comparing the original world with
the server world after you've joined once.

## How the app works

1. **Pick your original phone world** (`.mcworld`, exported from Minecraft).
2. **Follow the on-screen instructions**: upload the world to the server
   (keeping `online-mode=true`), start BDS, join once, *don't pick anything
   up*, leave, stop the server completely, download the world.
3. **Pick the server `.mcworld`**. The app shows the NEW player records the
   server created, with level and item counts.
4. **The app matches everyone itself — there is nothing to pick.** Same-key
   records already on the server are left as they are; the remaining
   players are linked by pointer-record identity (MsaId/SelfSignedId and
   the XUID→UUID derivation), then the BDS operator list, then one-to-one
   elimination. Anything still ambiguous is not guessed. The engine still
   refuses duplicate mappings and any write onto another original player's
   existing record, so data cannot land on the wrong player. Players are
   shown by gamertag when the files carry one (e.g. `whitelist.json`),
   otherwise as Player 1, 2, … — never as raw record keys. If you picked
   the original world again instead of the downloaded server world, the
   app says so and shows the join-once steps.
5. **Preview (dry run)** — every change: items, XP, position, tags copied,
   tags kept from the server, owner references (pets/leads/villages) that
   will be repointed.
6. **Apply after confirmation.** The app backs up the server world inside the
   app, writes to a staged copy, verifies every record, and only then
   packages a server-ready `.mcworld` (`level.dat` at the zip root, no
   `db.pre-migration-*` folders) for you to save and upload.

Extras: restore any backup (the app's own or a picked file) back into a
server-ready `.mcworld`, and plain-language error messages throughout.

### Merge rules (exactly as in the reused engine)

- Gameplay tags (inventory, armour, offhand, ender chest, XP, position,
  rotation, dimension, health/hunger attributes, …) come from the original.
- `UniqueID`, `identifier`, `internalComponents` (the server world's entity
  storage key), `abilities` and permission levels stay from the server
  record — so you are **not** op automatically; set that on the server.
- `ActiveEffects`, `Dead` and `DeathTime` are removed if your original has
  none (a fresh server record's stale state must not leak into the migrated
  character).
- Pet, lead and village references to the old `UniqueID` are repointed to
  the server `UniqueID`.
- Player records are **never created or deleted**, pointer records
  (`player_<id>`) are never touched, and unmapped players are never changed.

## Safety guarantees

- The files you pick are **never modified** — the app works on copies in app
  storage.
- Migrating works **fully offline**. The only network use is the optional
  update check: on launch the app asks GitHub Releases whether a newer
  version exists and, if so, offers a popup that downloads it and opens
  Android's installer — the app updates in place, nothing is deleted.
  This needs one stable signing key for every build, so a keystore is
  committed at `signing/release.keystore` (password in
  `app/build.gradle.kts`); it signs only this sideloaded app and is not
  suitable for Play Store distribution.
- Nothing is written until you confirm the exact plan ID from the dry run;
  a checksum-verified backup is taken first, writes happen on a staged copy
  in one synced batch, and the result is compared record-by-record before
  the output is packaged.
- If anything fails validation, the app stops and explains why.

## Building

The APK is built by GitHub Actions (`.github/workflows/build-apk.yml`) on
every push to `main`/`arena/**`: it installs JDK 17, Android SDK 35, NDK
27.0.12077973 and CMake 3.22.1, runs `./gradlew :app:assembleDebug`, verifies
that `libmcleveldb.so` is inside the APK for arm64-v8a and x86_64, checks
16 KB ZIP/ELF native alignment, and uploads the APK as a downloadable
workflow artifact.

To build locally you need the Android SDK (API 35), NDK 27 and JDK 17:

```sh
gradle wrapper --gradle-version 8.9   # once, if gradlew is missing
./gradlew :app:assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

Device support: **arm64-v8a phones (plus x86_64 emulators), Android 7.0
(API 24) and newer.** Native libraries are built 16 KB page-aligned for
Android 15 devices configured with 16 KB memory pages.

## Tech notes / provenance

The data engine is the tested `mc-migrate` Python + C++ tool, reused rather
than rewritten:

| Original file | Where it lives now |
|---|---|
| `migrate.py` | `app/src/main/python/migrate.py` (merge rules; `Dead`/`DeathTime` also dropped when the source lacks them) |
| `nbt.py` | `app/src/main/python/nbt.py` (unchanged little-endian NBT codec) |
| `ldb.py` | `app/src/main/python/ldb.py` (loads the app-bundled `libmcleveldb.so`; desktop fallback kept) |
| `test_migrate.py` | `app/src/main/python/test_migrate.py` (upstream end-to-end test, needs a real `.mcworld`) |
| `shim.cpp` | `app/src/main/cpp/shim.cpp` (unchanged C ABI over Mojang LevelDB) |
| `build.sh` | `app/src/main/cpp/build.sh` (original desktop/Termux build, still works) |
| `leveldb-mcpe/` | `app/src/main/cpp/leveldb-mcpe/` (Amulet-Team/leveldb-mcpe @ 4846fc72, BSD — see its `LICENSE`, kept in full) |

New code is only the Android shell:

- `app/src/main/python/mcwire.py` — a structured wrapper: Kotlin calls
  functions and gets JSON back (never parsed stdout, engine aborts never
  crash the app).
- `app/CMakeLists.txt` — builds `libmcleveldb.so` with the NDK using
  `build.sh`'s exact source list and flags (`-DOS_ANDROID`,
  `-DLEVELDB_PLATFORM_POSIX`, `-DDLLX=`, C++11, system zlib).
- Kotlin + Jetpack Compose UI (`MainActivity.kt`, `McBridge.kt`), Chaquopy
  for Python 3.12, Android file picker (`OpenDocument`) for inputs and
  `ACTION_CREATE_DOCUMENT` for saving the result.

World format recap: `level.dat` = 8-byte header + little-endian NBT;
`db/` = Mojang's LevelDB fork (zlib compressors id 4 raw and id 2) — a
standard LevelDB library will not work, which is why the fork is built in.

## Status

The app flow, Python engine and native library are covered by a synthetic
end-to-end test (fabricated phone + server worlds driven through
inspect → new-player detection → preview → apply → restore) and by the
upstream `test_migrate.py` against real exports. As with the CLI tool, the
first real run should always be on a copy of your world.
