# Two build-system-only fixes for pinned whisper.cpp v1.7.6 Android cross-builds.
# No inference code changes. Replacements are idempotent across CMake reconfiguration.
set(vulkan_file "${whisper_SOURCE_DIR}/ggml/src/ggml-vulkan/CMakeLists.txt")
file(READ "${vulkan_file}" vulkan_cmake)
string(REPLACE "CMAKE_ARGS -DCMAKE_INSTALL_PREFIX=" "CMAKE_ARGS -DCMAKE_MAKE_PROGRAM=\${CMAKE_MAKE_PROGRAM}\n                   -DCMAKE_INSTALL_PREFIX=" vulkan_cmake "${vulkan_cmake}")
file(WRITE "${vulkan_file}" "${vulkan_cmake}")
set(cpu_file "${whisper_SOURCE_DIR}/ggml/src/ggml-cpu/CMakeLists.txt")
file(READ "${cpu_file}" cpu_cmake)
string(REPLACE "COMMAND \${CMAKE_C_COMPILER} \${ARCH_FLAGS} -dM -E -" "COMMAND \${CMAKE_C_COMPILER} --target=\${CMAKE_C_COMPILER_TARGET} \${ARCH_FLAGS} -dM -E -" cpu_cmake "${cpu_cmake}")
file(WRITE "${cpu_file}" "${cpu_cmake}")
