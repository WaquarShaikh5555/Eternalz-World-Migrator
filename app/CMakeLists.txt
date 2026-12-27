cmake_minimum_required(VERSION 3.22.1)
project(eternalz_mcleveldb CXX)

# Builds libmcleveldb.so for arm64-v8a with the Android NDK.
#
# This mirrors the desktop/Termux build in src/main/cpp/build.sh exactly:
#   * same source list: the target_sources(leveldb_mcpe ...) list from
#     leveldb-mcpe/CMakeLists.txt, excluding Windows files and the
#     zstd/zopfli/snappy compressors (Mojang worlds use raw-deflate id 4
#     and zlib id 2; see shim.cpp),
#   * same defines: -DOS_ANDROID -DLEVELDB_PLATFORM_POSIX -DDLLX=
#   * C++11, position-independent code, links system zlib (-lz).
# The vendored sources live in src/main/cpp/leveldb-mcpe
# (Amulet-Team/leveldb-mcpe @ 4846fc72, BSD licence - see its LICENSE).

set(MCPE ${CMAKE_CURRENT_SOURCE_DIR}/src/main/cpp/leveldb-mcpe)

set(MCLEVELDB_SOURCES
    ${MCPE}/db/builder.cc
    ${MCPE}/db/c.cc
    ${MCPE}/db/db_impl.cc
    ${MCPE}/db/db_iter.cc
    ${MCPE}/db/dbformat.cc
    ${MCPE}/db/filename.cc
    ${MCPE}/db/log_reader.cc
    ${MCPE}/db/log_writer.cc
    ${MCPE}/db/memtable.cc
    ${MCPE}/db/repair.cc
    ${MCPE}/db/table_cache.cc
    ${MCPE}/db/version_edit.cc
    ${MCPE}/db/version_set.cc
    ${MCPE}/db/write_batch.cc
    ${MCPE}/db/zlib_compressor.cc
    ${MCPE}/port/port_posix.cc
    ${MCPE}/port/port_posix_sse.cc
    ${MCPE}/table/block.cc
    ${MCPE}/table/block_builder.cc
    ${MCPE}/table/filter_block.cc
    ${MCPE}/table/format.cc
    ${MCPE}/table/iterator.cc
    ${MCPE}/table/merger.cc
    ${MCPE}/table/table.cc
    ${MCPE}/table/table_builder.cc
    ${MCPE}/table/two_level_iterator.cc
    ${MCPE}/util/arena.cc
    ${MCPE}/util/bloom.cc
    ${MCPE}/util/cache.cc
    ${MCPE}/util/coding.cc
    ${MCPE}/util/comparator.cc
    ${MCPE}/util/crc32c.cc
    ${MCPE}/util/env.cc
    ${MCPE}/util/env_posix.cc
    ${MCPE}/util/filter_policy.cc
    ${MCPE}/util/hash.cc
    ${MCPE}/util/histogram.cc
    ${MCPE}/util/logging.cc
    ${MCPE}/util/options.cc
    ${MCPE}/util/status.cc
    ${CMAKE_CURRENT_SOURCE_DIR}/src/main/cpp/shim.cpp
)

add_library(mcleveldb SHARED ${MCLEVELDB_SOURCES})

target_include_directories(mcleveldb PRIVATE ${MCPE} ${MCPE}/include)
target_compile_definitions(mcleveldb PRIVATE
    LEVELDB_PLATFORM_POSIX=1
    OS_ANDROID=1
    "DLLX=")
set_target_properties(mcleveldb PROPERTIES
    CXX_STANDARD 11
    CXX_STANDARD_REQUIRED ON
    CXX_EXTENSIONS OFF
    POSITION_INDEPENDENT_CODE ON)

target_link_libraries(mcleveldb PRIVATE z)

# Android 15 devices configured with 16 KB memory pages reject 4 KB-aligned
# native libraries during package installation (the misleading generic
# "App not installed" message). NDK 27 does not use 16 KB alignment by
# default, so request it explicitly for the 64-bit ABIs.
if(ANDROID_ABI STREQUAL "arm64-v8a" OR ANDROID_ABI STREQUAL "x86_64")
    target_link_options(mcleveldb PRIVATE
        "-Wl,-z,max-page-size=16384"
        "-Wl,-z,common-page-size=16384")
endif()
