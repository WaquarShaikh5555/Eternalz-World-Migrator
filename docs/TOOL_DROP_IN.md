# Eternalz World Migrator — tool drop-in (waiting for mc-migrate.zip)

Status: **paused for upload.** The zip was not attached to the first chat
session, and the data format must not be guessed, so no migration logic has
been written yet. Everything below is the agreed landing zone — once the
files arrive, the app is built around them verbatim.

## Please upload

Attach **`mc-migrate.zip`** in chat (or commit it at the repo root on branch
`arena/28eb4597-eternalz-world-migrator`). Unzipped, it should contain at
least:

- `README.md` (the tool's own readme)
- `migrate.py`
- `ldb.py`
- `nbt.py`
- `shim.cpp`
- `build.sh`
- `test_migrate.py`
- the Mojang LevelDB C++ sources referenced by `build.sh` (plus its LICENSE)

## What happens next (no guessing)

1. Read `README.md`, `migrate.py`, `ldb.py`, `nbt.py`, `shim.cpp`,
   `build.sh`, `test_migrate.py` in full.
2. Run `test_migrate.py` on desktop to confirm the tool works as-is.
3. Android app (Kotlin + Jetpack Compose, Chaquopy):
   - Python (`migrate.py`/`ldb.py`/`nbt.py`) → `app/src/main/python/`,
     with `ldb.py` adjusted **only** to load the bundled `libmcleveldb.so`.
   - C++ (`shim.cpp` + LevelDB sources from `build.sh`, same source list,
     flags, `-DOS_ANDROID`, zlib) → `app/src/main/cpp/` + CMake, NDK,
     `arm64-v8a` only.
   - A thin Python wrapper exposes structured results (dicts) to Kotlin;
     no stdout parsing, no `sys.exit` reaching the app.
4. App flow per spec: pick original `.mcworld` → instructions → pick server
   `.mcworld` → match new `player_server_<uuid>` records manually (never
   auto-pick when ambiguous) → dry-run preview → confirm → backup +
   verify → save server-ready `.mcworld` (`level.dat` at zip root, no
   `db.pre-migration`), plus Restore from backup. Fully offline; picked
   files are never modified (work on copies in app storage).
5. GitHub Actions builds an **installable, signed** APK (debug-signed for
   testing; release signing documented) and uploads it as an artifact.

## Decisions locked in

- APK: installable (signed by CI) — not an unsigned release.
- ABIs: `arm64-v8a` only.
- Backups: automatic copy in app storage for one-tap Restore, plus an
  explicit "Save a copy" export after Apply.
- LevelDB LICENSE kept in-repo; app marked unofficial / not made by Mojang.

## Environment note

This sandbox has no JDK/Android SDK, so the APK is built by GitHub Actions
(as requested), not locally.
