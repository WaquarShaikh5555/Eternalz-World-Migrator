cmake_minimum_required(VERSION 3.22.1)
project(mcleveldb LANGUAGES CXX)

# Exact source selection from mc-migrate/build.sh (the Mojang fork, not stock LevelDB).
set(FORK "${CMAKE_CURRENT_SOURCE_DIR}/../../../../mc-migrate/leveldb-mcpe")
set(SHIM "${CMAKE_CURRENT_SOURCE_DIR}/../../../../mc-migrate/shim.cpp")
set(LEVELDB_SOURCES
  db/builder.cc db/c.cc db/db_impl.cc db/db_iter.cc db/dbformat.cc
  db/filename.cc db/log_reader.cc db/log_writer.cc db/memtable.cc db/repair.cc
  db/table_cache.cc db/version_edit.cc db/version_set.cc db/write_batch.cc
  table/block.cc table/block_builder.cc table/filter_block.cc table/format.cc
  table/iterator.cc table/merger.cc table/table.cc table/table_builder.cc
  table/two_level_iterator.cc util/arena.cc util/bloom.cc util/cache.cc
  util/coding.cc util/comparator.cc util/crc32c.cc util/env.cc
  util/filter_policy.cc util/hash.cc util/histogram.cc util/logging.cc
  util/options.cc util/status.cc db/zlib_compressor.cc port/port_posix_sse.cc
  port/port_posix.cc util/env_posix.cc
)
list(TRANSFORM LEVELDB_SOURCES PREPEND "${FORK}/")

add_library(mcleveldb SHARED ${SHIM} ${LEVELDB_SOURCES})
set_target_properties(mcleveldb PROPERTIES CXX_STANDARD 11 CXX_STANDARD_REQUIRED YES CXX_EXTENSIONS NO POSITION_INDEPENDENT_CODE YES)
target_include_directories(mcleveldb PRIVATE "${FORK}" "${FORK}/include")
target_compile_definitions(mcleveldb PRIVATE OS_ANDROID LEVELDB_PLATFORM_POSIX DLLX=)
target_compile_options(mcleveldb PRIVATE -O2 -pthread)
find_library(ZLIB_LIBRARY z REQUIRED)
target_link_libraries(mcleveldb PRIVATE ${ZLIB_LIBRARY})
