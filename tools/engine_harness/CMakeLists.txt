# The app's native engine on Linux, for measuring it (tools/engine_eval.py).
# ENGINE_DIR: the app's app/src/main/cpp of the commit to measure (default: this checkout).
# WHISPER_DIR: a whisper.cpp checkout at the app's pinned commit.
cmake_minimum_required(VERSION 3.22)
project(engine_harness LANGUAGES C CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_BUILD_TYPE Release CACHE STRING "" FORCE)
set(ENGINE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../app/src/main/cpp" CACHE PATH "engine sources")
set(WHISPER_DIR "" CACHE PATH "whisper.cpp at the app's commit")
find_package(JNI REQUIRED COMPONENTS JVM)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)
# One fixed instruction set (every GitHub runner has AVX2), so results do not depend on which
# CPU a job lands on: numbers from different jobs can be compared.
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_AVX ON CACHE BOOL "" FORCE)
set(GGML_AVX2 ON CACHE BOOL "" FORCE)
set(GGML_FMA ON CACHE BOOL "" FORCE)
set(GGML_F16C ON CACHE BOOL "" FORCE)
set(GGML_AVX512 OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE) # as in the app
# The door for another encoder (the phone's NPU); harness.cpp puts a program behind it when asked.
include("${CMAKE_CURRENT_SOURCE_DIR}/../../app/src/main/cpp/studio-encoder.cmake")
studio_encoder_door("${WHISPER_DIR}/src/parakeet.cpp")
add_subdirectory("${WHISPER_DIR}" whisper)
add_executable(engine-harness harness.cpp "${ENGINE_DIR}/engine.cpp")
target_include_directories(engine-harness PRIVATE "${ENGINE_DIR}" ${JNI_INCLUDE_DIRS})
# Experiments: extra definitions, e.g. -DENGINE_DEFS="STUDIO_WINDOW_MAX_S=60" (engine.cpp knobs).
set(ENGINE_DEFS "" CACHE STRING "extra engine definitions for experiments")
target_compile_definitions(engine-harness PRIVATE NDEBUG WS_HARNESS ${ENGINE_DEFS})
if(EXISTS "${ENGINE_DIR}/voice_net.bin")
  target_compile_definitions(engine-harness PRIVATE STUDIO_VOICE_NET="${ENGINE_DIR}/voice_net.bin")
endif()
target_compile_options(engine-harness PRIVATE -O3)
target_link_libraries(engine-harness PRIVATE whisper parakeet m pthread)
add_executable(ultra-reader EXCLUDE_FROM_ALL reader.cpp)
target_include_directories(ultra-reader PRIVATE "${ENGINE_DIR}")
target_compile_options(ultra-reader PRIVATE -O3)
target_link_libraries(ultra-reader PRIVATE parakeet m pthread)
