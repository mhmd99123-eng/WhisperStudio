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
# The app's one inference patch (Parakeet blank penalty), applied to this checkout like the app does.
set(whisper_SOURCE_DIR "${WHISPER_DIR}")
if(EXISTS "${ENGINE_DIR}/patch-parakeet.cmake")
 include("${ENGINE_DIR}/patch-parakeet.cmake")
endif()
add_subdirectory("${WHISPER_DIR}" whisper)
add_executable(engine-harness harness.cpp "${ENGINE_DIR}/engine.cpp")
target_include_directories(engine-harness PRIVATE "${ENGINE_DIR}" ${JNI_INCLUDE_DIRS})
target_compile_definitions(engine-harness PRIVATE NDEBUG WS_HARNESS)
target_compile_options(engine-harness PRIVATE -O3)
target_link_libraries(engine-harness PRIVATE whisper parakeet m pthread)
