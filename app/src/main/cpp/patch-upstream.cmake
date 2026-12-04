# Build-system-only fixes for whisper.cpp Android cross-builds (written for v1.7.6; on newer
# releases a pattern that no longer exists is simply left alone). No inference code changes.
# Replacements are idempotent across CMake reconfiguration.
set(vulkan_file "${whisper_SOURCE_DIR}/ggml/src/ggml-vulkan/CMakeLists.txt")
file(READ "${vulkan_file}" vulkan_cmake)
string(REPLACE "CMAKE_ARGS -DCMAKE_INSTALL_PREFIX=" "CMAKE_ARGS -DCMAKE_MAKE_PROGRAM=\${CMAKE_MAKE_PROGRAM}\n                   -DCMAKE_INSTALL_PREFIX=" vulkan_cmake "${vulkan_cmake}")
file(WRITE "${vulkan_file}" "${vulkan_cmake}")
set(cpu_file "${whisper_SOURCE_DIR}/ggml/src/ggml-cpu/CMakeLists.txt")
file(READ "${cpu_file}" cpu_cmake)
string(REPLACE "COMMAND \${CMAKE_C_COMPILER} \${ARCH_FLAGS} -dM -E -" "COMMAND \${CMAKE_C_COMPILER} --target=\${CMAKE_C_COMPILER_TARGET} \${ARCH_FLAGS} -dM -E -" cpu_cmake "${cpu_cmake}")
file(WRITE "${cpu_file}" "${cpu_cmake}")

# Upstream starts up to 16 compiler subprocesses. Serialize them on modest
# runners to avoid fork failures and partial shader tables.
set(shader_generator "${whisper_SOURCE_DIR}/ggml/src/ggml-vulkan/vulkan-shaders/vulkan-shaders-gen.cpp")
file(READ "${shader_generator}" shader_source)
string(REPLACE "uint32_t N = 16;" "uint32_t N = 1;" shader_source "${shader_source}")
string(REPLACE "compiles.push_back(std::async(string_to_spv_func, _name, in_fname, defines, fp16, coopmat, coopmat2, f16acc));" "string_to_spv_func(_name, in_fname, defines, fp16, coopmat, coopmat2, f16acc);" shader_source "${shader_source}")
file(WRITE "${shader_generator}" "${shader_source}")
