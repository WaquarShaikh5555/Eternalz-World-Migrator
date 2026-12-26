# Eternalz World Migrator

Unofficial Android tool for moving Minecraft Bedrock phone player data to Bedrock Dedicated Server (BDS). It is not affiliated with Mojang, Microsoft, or Minecraft.

## Download the APK

GitHub Actions builds an installable **arm64-v8a** APK and uploads it as `Eternalz-World-Migrator-arm64-v8a`. Download the [latest published APK](https://github.com/WaquarShaikh5555/Eternalz-World-Migrator/releases/latest/download/Eternalz-World-Migrator-arm64-v8a.apk) directly, or open the [Android APK workflow](https://github.com/WaquarShaikh5555/Eternalz-World-Migrator/actions/workflows/android.yml), choose a successful run, and download and extract its artifact. Maintainers can publish a verified build via the workflow's **Run workflow** button and **Publish the verified APK as a public GitHub release** option. The release build is debug-signed for sideloading; it is not a Play Store signing key. The workflow caches the debug signing key so subsequent builds can update the same installation when the cache is available.

The workflow verifies that `lib/arm64-v8a/libmcleveldb.so` is present, is ELF64/AArch64, and that the LevelDB license and Chaquopy runtime assets are bundled. It also runs the supplied `test_migrate.py` unchanged, structured-wrapper tests, Kotlin tests, and Android lint.

## Use

1. Pick the original phone `.mcworld`.
2. Upload it to BDS, keep `online-mode=true`, and have each player join once without picking anything up. Leave, stop BDS completely, and download the server world.
3. Pick that server `.mcworld`. New `player_server_<uuid>` records are found by comparing the two worlds; no record is auto-selected. Match each to **Me** or a friend from the original world. Leave unknown records untouched.
4. Preview every changed field, items, XP, position, and pet/lead/village references. `player_<uuid>` records are pointers, not player data.
5. Confirm and apply. The app creates and verifies a full backup, writes to a staged copy, reopens and verifies every database record, and exports a root-layout `.mcworld` with no `db.pre-migration*` folders.
6. Choose a folder to save the backup and the server-ready world. A new file is created; existing files are never overwritten. Keep the backup until you have checked in game.

Restore: choose a backup `.zip` from the device or a backup retained in app storage. The app validates it and saves a new restored `.mcworld`. Restoring reverts any play after the backup.

All processing is offline and uses private app storage. The app has no internet permission. Picked files are only read; Android's folder picker creates new output files without overwriting inputs. The app cannot remotely detect whether BDS is running, so stop BDS yourself before downloading the world.

## Reused source and native build

- `mc-migrate/` contains the supplied Python and C++ tool, including `migrate.py`, `ldb.py`, `nbt.py`, `shim.cpp`, `build.sh`, `test_migrate.py`, and the Amulet-Team LevelDB fork at `4846fc72c7eda860b1bcf6efc58920a9273da928`.
- `ldb.py` can load the bundled Android native library; its CLI fallback remains beside the script. Missing libraries return an error instead of calling `sys.exit`.
- `migrate.py` retains the supplied merge and safety logic; `Dead` and `DeathTime` are also removed when absent from the source, alongside `ActiveEffects`.
- `app/src/main/python/android_bridge.py` calls the core functions directly and returns structured dictionaries. It never calls the CLI, parses printed output, or exits the process.
- `app/src/main/cpp/CMakeLists.txt` uses the exact source list from `build.sh`, `-DOS_ANDROID`, `-DLEVELDB_PLATFORM_POSIX`, `-DDLLX=`, `-std=c++11`, `-O2`, `-fPIC`, `-pthread`, and zlib. It builds only `arm64-v8a` with NDK `26.3.11579264`.
- The LevelDB BSD license is preserved in `mc-migrate/leveldb-mcpe/LICENSE` and bundled at `assets/licenses/LEVELDB-LICENSE.txt`. The Chaquopy MIT license is also bundled.

## Local verification

Android Studio with JDK 17, Android SDK 35, build-tools 35.0.0, NDK 26.3.11579264 and CMake 3.22.1:

```sh
./gradlew :app:assembleRelease :app:testDebugUnitTest :app:lintDebug
python3 scripts/verify_apk.py app/build/outputs/apk/release/app-release.apk
```

Python/native tests (Linux, zlib development headers required):

```sh
(cd mc-migrate && sh build.sh)
python3 tests/create_fixture.py tests/fixtures/original.mcworld
python3 mc-migrate/test_migrate.py tests/fixtures/original.mcworld
python3 -m unittest discover -s tests -p 'test_bridge.py' -v
```

The attachment contained the tool, not a real `.mcworld`. The fixture generator creates real Mojang-format LevelDB databases and little-endian NBT for both zlib compressor IDs 4 (raw) and 2. The supplied test remains unchanged; a real BDS launch and a physical Android device were not available in this workspace.
