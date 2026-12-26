# Eternalz World Migrator

Fix a Minecraft Bedrock player's lost inventory, XP and position after
moving a phone world to Bedrock Dedicated Server (BDS).

> Unofficial community tool. Not affiliated with Mojang or Microsoft.
> Includes code under the LevelDB LICENSE (see `LICENSE-leveldb` once the
> tool sources land).

**Status:** waiting for `mc-migrate.zip` to be uploaded — see
[`docs/TOOL_DROP_IN.md`](docs/TOOL_DROP_IN.md). The tested Python + C++
migration tool will be reused verbatim (no rewritten or guessed data
format), wrapped in a Kotlin + Jetpack Compose Android app (Chaquopy,
NDK `libmcleveldb.so`, arm64-v8a), with the APK built by GitHub Actions.
