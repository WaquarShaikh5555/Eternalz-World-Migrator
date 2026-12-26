#!/usr/bin/env sh
# Builds libmcleveldb.so (Termux: pkg install python clang git zlib)
set -eu
HERE=$(cd "$(dirname "$0")" && pwd)
REPO=https://github.com/Amulet-Team/leveldb-mcpe.git
COMMIT=4846fc72c7eda860b1bcf6efc58920a9273da928
SRC="$HERE/leveldb-mcpe"
if [ ! -f "$SRC/CMakeLists.txt" ]; then
[ -d "$SRC/.git" ] || { git init -q "$SRC"; git -C "$SRC" remote add origin "$REPO"; }
git -C "$SRC" fetch -q --depth 1 origin "$COMMIT"
git -C "$SRC" checkout -q "$COMMIT"
fi
cd "$SRC"
FILES=$(grep -oE 'target_sources\(leveldb_mcpe PRIVATE [^)]+\)' CMakeLists.txt | awk '{print $3}' | tr -d ')' | grep -vE '_win|win_logger|zstd|zopfli|snappy')
CXX=${CXX:-$(command -v clang++ || command -v g++)}
# Termux/Android: the fork selects bionic-safe code paths via OS_ANDROID
EXTRA=""
if [ -n "${TERMUX_VERSION:-}" ] || [ "$(uname -o 2>/dev/null)" = "Android" ]; then EXTRA="-DOS_ANDROID"; fi
"$CXX" $EXTRA ${CXXFLAGS:-} -std=c++11 -O2 -fPIC -shared -pthread -DLEVELDB_PLATFORM_POSIX -DDLLX= -I. -Iinclude \
  $FILES "$HERE/shim.cpp" -lz -o "$HERE/libmcleveldb.so"
echo "Built $HERE/libmcleveldb.so"
