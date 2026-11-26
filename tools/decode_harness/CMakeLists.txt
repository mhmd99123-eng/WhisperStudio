# The app's FFmpeg audio decoding (app/src/main/cpp/media_core.h) on Linux, for measuring it
# (tools/engine_eval.py --surround). Needs the FFmpeg development packages.
cmake_minimum_required(VERSION 3.22)
project(decode_harness LANGUAGES CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_BUILD_TYPE Release CACHE STRING "" FORCE)
set(ENGINE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../app/src/main/cpp" CACHE PATH "engine sources")
find_package(PkgConfig REQUIRED)
pkg_check_modules(FF REQUIRED IMPORTED_TARGET libavformat libavcodec libswresample libavutil)
add_executable(decode-harness decode.cpp)
target_include_directories(decode-harness PRIVATE "${ENGINE_DIR}")
target_link_libraries(decode-harness PRIVATE PkgConfig::FF m pthread)
