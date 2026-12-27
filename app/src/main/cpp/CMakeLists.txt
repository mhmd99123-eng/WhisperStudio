cmake_minimum_required(VERSION 3.22.1)
project(whisperstudio LANGUAGES C CXX)
set_property(GLOBAL PROPERTY JOB_POOLS ws_compile=2)
set(CMAKE_JOB_POOL_COMPILE ws_compile)
include(FetchContent)

# Vulkan never ran correctly on the target phone's Adreno 740 (the app always fell back to the
# CPU), so it is left out: a smaller, simpler build. Turn on to experiment.
option(WHISPER_VULKAN "Enable Vulkan with runtime CPU fallback" OFF)
set(CMAKE_CXX_STANDARD 17)
# Keep the inference backend optimized even in the installable debug APK.
add_compile_options(-O3)
add_compile_definitions(NDEBUG)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
# Snapdragon 8 Gen 1+/Tensor/Dimensity 9000+ class CPUs (S23 Ultra target): FP16 arithmetic,
# int8 dot product (SDOT) and int8 matrix multiply (SMMLA). The quantized Q5/Q8 matmul kernels
# use dotprod/i8mm directly; without them they fall back to much slower widening multiplies.
set(GGML_CPU_ARM_ARCH "armv8.2-a+fp16+dotprod+i8mm" CACHE STRING "" FORCE)
set(GGML_VULKAN ${WHISPER_VULKAN} CACHE BOOL "" FORCE)
if(WHISPER_VULKAN)
 find_program(WS_HOST_CC NAMES cc gcc clang NO_CMAKE_FIND_ROOT_PATH REQUIRED)
 find_program(WS_HOST_CXX NAMES c++ g++ clang++ NO_CMAKE_FIND_ROOT_PATH REQUIRED)
 configure_file(host-toolchain.cmake.in "${CMAKE_CURRENT_BINARY_DIR}/ws-host-toolchain.cmake" @ONLY)
 set(GGML_VULKAN_SHADERS_GEN_TOOLCHAIN "${CMAKE_CURRENT_BINARY_DIR}/ws-host-toolchain.cmake" CACHE FILEPATH "" FORCE)
 FetchContent_Declare(vulkan_headers GIT_REPOSITORY https://github.com/KhronosGroup/Vulkan-Headers.git GIT_TAG v1.3.296 GIT_SHALLOW TRUE)
 FetchContent_GetProperties(vulkan_headers)
 if(NOT vulkan_headers_POPULATED)
  FetchContent_Populate(vulkan_headers)
 endif()
 set(Vulkan_INCLUDE_DIR "${vulkan_headers_SOURCE_DIR}/include" CACHE PATH "" FORCE)
 find_library(ANDROID_VULKAN vulkan REQUIRED)
 set(Vulkan_LIBRARY "${ANDROID_VULKAN}" CACHE FILEPATH "" FORCE)
 # Android SDK NDK supplies a Linux host glslc, even for a clean Android Studio build.
 find_program(HOST_GLSLC glslc HINTS "${ANDROID_NDK}/shader-tools/linux-x86_64" "${ANDROID_NDK}/shader-tools/darwin-x86_64" NO_CMAKE_FIND_ROOT_PATH REQUIRED)
 set(Vulkan_GLSLC_EXECUTABLE "${HOST_GLSLC}" CACHE FILEPATH "" FORCE)
endif()
# whisper.cpp v1.9.5: also builds the Parakeet (NVIDIA TDT) engine used for Parakeet models.
# (v1.9.6 was measured with the engine check: the same everywhere except whispers in a room,
# 8.0 -> 8.9 % WER with Parakeet Ultra, so it stays on v1.9.5.)
FetchContent_Declare(whisper GIT_REPOSITORY https://github.com/ggml-org/whisper.cpp.git GIT_TAG d1be6fde11ac6e0407606b4e42fe72d34add8037)
FetchContent_GetProperties(whisper)
if(NOT whisper_POPULATED)
 FetchContent_Populate(whisper)
endif()
include(patch-upstream.cmake)
include(studio-encoder.cmake)
studio_encoder_door("${whisper_SOURCE_DIR}/src/parakeet.cpp")
# Optional external Whisper encoder. Keep the original CPU graph for per-window fallback.
set(ws_file "${whisper_SOURCE_DIR}/src/whisper.cpp")
file(READ "${ws_file}" ws_src)
if(NOT ws_src MATCHES "studio_whisper_encode")
 set(ws_old [=[        if (!ggml_graph_compute_helper(sched, gf, n_threads)) {
            return false;
        }
    }

    // cross
    if (!whisper_cross_external(wstate)) {]=])
 set(ws_new [=[        bool accelerated = false;
        if (studio_whisper_encode && wstate.inp_mel.size() == 128*3000 &&
            wstate.embd_enc->type == GGML_TYPE_F32 && ggml_is_contiguous(wstate.embd_enc) &&
            wstate.embd_enc->ne[0] == 1280 && ggml_nelements(wstate.embd_enc) == 1500*1280) {
            std::vector<float> encoded(1500*1280);
            if (studio_whisper_encode(wstate.inp_mel.data(), encoded.data())) {
                ggml_backend_tensor_set(wstate.embd_enc, encoded.data(), 0, encoded.size()*sizeof(float));
                // The CPU helper resets the allocation flag. The external path must do so too.
                ggml_backend_sched_reset(sched);
                accelerated = true;
            }
        }
        if (!accelerated && !ggml_graph_compute_helper(sched, gf, n_threads)) {
            return false;
        }
    }

    // cross
    if (!whisper_cross_external(wstate)) {]=])
 string(FIND "${ws_src}" "${ws_old}" ws_pos)
 if(ws_pos LESS 0)
   message(FATAL_ERROR "Whisper encoder hook does not match upstream")
 endif()
 string(REPLACE "${ws_old}" "${ws_new}" ws_src "${ws_src}")
 string(REPLACE "static bool whisper_encode_internal(" "bool (*studio_whisper_encode)(const float *, float *) = nullptr;\nstatic bool whisper_encode_internal(" ws_src "${ws_src}")
 file(WRITE "${ws_file}" "${ws_src}")
elseif(NOT ws_src MATCHES "external path must do so too")
 # Incremental builds can already contain the 2.39.0 hook.
 string(REPLACE "                accelerated = true;" "                // The external path must do so too\n                ggml_backend_sched_reset(sched);\n                accelerated = true;" ws_src "${ws_src}")
 file(WRITE "${ws_file}" "${ws_src}")
endif()
add_subdirectory("${whisper_SOURCE_DIR}" "${whisper_BINARY_DIR}")
# FFmpeg (LGPL, audio decoders + mp4/mkv demux/mux only), built from source for this ABI.
include(ExternalProject)
set(FF_PREFIX "${CMAKE_BINARY_DIR}/ffmpeg-install")
set(FF_BIN "${ANDROID_TOOLCHAIN_ROOT}/bin")
set(FF_CC "${FF_BIN}/aarch64-linux-android${ANDROID_PLATFORM_LEVEL}-clang")
set(FF_LIBS avformat avcodec swresample avutil)
set(FF_ARCHIVES "")
foreach(lib ${FF_LIBS})
 list(APPEND FF_ARCHIVES "${FF_PREFIX}/lib/lib${lib}.a")
endforeach()
ExternalProject_Add(ffmpeg_build
 GIT_REPOSITORY https://github.com/FFmpeg/FFmpeg.git
 GIT_TAG n7.1
 GIT_SHALLOW TRUE
 CONFIGURE_COMMAND <SOURCE_DIR>/configure --prefix=${FF_PREFIX} --target-os=android --arch=aarch64 --cpu=armv8.2-a --enable-cross-compile
  --cc=${FF_CC} --cxx=${FF_CC}++ --ar=${FF_BIN}/llvm-ar --nm=${FF_BIN}/llvm-nm --ranlib=${FF_BIN}/llvm-ranlib --strip=${FF_BIN}/llvm-strip
  --disable-autodetect --disable-everything --disable-programs --disable-doc --disable-avdevice --disable-postproc
  --disable-avfilter --disable-swscale --disable-network --disable-debug --enable-pic --enable-static --disable-shared
  --enable-avformat --enable-avcodec --enable-swresample --enable-protocol=file
  --enable-demuxer=mov,matroska,mp3,aac,wav,ogg,flac,avi,mpegts,flv,asf,amr
  --enable-decoder=aac,aac_latm,aac_fixed,mp3,mp3float,mp2,mp2float,opus,vorbis,flac,ac3,ac3_fixed,eac3,alac,pcm_s16le,pcm_s16be,pcm_s24le,pcm_s32le,pcm_f32le,pcm_u8,pcm_alaw,pcm_mulaw,wmav1,wmav2,amrnb,amrwb
  --enable-parser=aac,aac_latm,mpegaudio,opus,vorbis,flac,ac3,h264,hevc,mpeg4video,vp9,av1
  --enable-muxer=mp4,mov,matroska,webm --enable-bsf=aac_adtstoasc,h264_mp4toannexb,hevc_mp4toannexb,extract_extradata
 BUILD_COMMAND make -j4
 INSTALL_COMMAND make install
 BUILD_BYPRODUCTS ${FF_ARCHIVES}
 LOG_CONFIGURE ON LOG_BUILD ON LOG_INSTALL ON LOG_OUTPUT_ON_FAILURE ON)
file(MAKE_DIRECTORY "${FF_PREFIX}/include")
foreach(lib ${FF_LIBS})
 add_library(ff_${lib} STATIC IMPORTED)
 set_target_properties(ff_${lib} PROPERTIES IMPORTED_LOCATION "${FF_PREFIX}/lib/lib${lib}.a" INTERFACE_INCLUDE_DIRECTORIES "${FF_PREFIX}/include")
 add_dependencies(ff_${lib} ffmpeg_build)
endforeach()

add_library(whisperstudio SHARED engine.cpp media_jni.cpp)
target_link_libraries(whisperstudio PRIVATE whisper parakeet ff_avformat ff_avcodec ff_swresample ff_avutil android log m)
target_compile_options(whisperstudio PRIVATE -O3)
# The voice network's weights are linked into the library (engine.cpp).
target_compile_definitions(whisperstudio PRIVATE STUDIO_VOICE_NET="${CMAKE_CURRENT_SOURCE_DIR}/voice_net.bin")
set_source_files_properties(engine.cpp PROPERTIES OBJECT_DEPENDS "${CMAKE_CURRENT_SOURCE_DIR}/voice_net.bin")
# -Bsymbolic: FFmpeg's ARM64 assembly references its own tables directly (as FFmpeg's own shared build does).
target_link_options(whisperstudio PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,-Bsymbolic")

# ---------------------------------------------------------------------------
# Context assistant: llama.cpp in its own library. It is configured as a separate
# CMake project (its ggml differs from whisper.cpp's) and linked into
# libstudiollm.so with every symbol local except the JNI entry points.
set(LLAMA_PREFIX "${CMAKE_BINARY_DIR}/llama-install")
set(LLAMA_ARCHIVES "${LLAMA_PREFIX}/lib/libllama.a" "${LLAMA_PREFIX}/lib/libggml.a" "${LLAMA_PREFIX}/lib/libggml-cpu.a" "${LLAMA_PREFIX}/lib/libggml-base.a")
ExternalProject_Add(llama_build
 GIT_REPOSITORY https://github.com/ggml-org/llama.cpp.git
 GIT_TAG b12538
 GIT_SHALLOW TRUE
 CMAKE_ARGS
  -DCMAKE_TOOLCHAIN_FILE=${CMAKE_TOOLCHAIN_FILE} -DANDROID_ABI=${ANDROID_ABI} -DANDROID_PLATFORM=${ANDROID_PLATFORM}
  -DANDROID_STL=${ANDROID_STL} -DCMAKE_MAKE_PROGRAM=${CMAKE_MAKE_PROGRAM} -DCMAKE_BUILD_TYPE=Release
  -DCMAKE_INSTALL_PREFIX=${LLAMA_PREFIX} -DCMAKE_INSTALL_LIBDIR=lib -DBUILD_SHARED_LIBS=OFF -DCMAKE_POSITION_INDEPENDENT_CODE=ON
  -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DLLAMA_BUILD_SERVER=OFF -DLLAMA_BUILD_TOOLS=OFF -DLLAMA_BUILD_COMMON=OFF -DLLAMA_BUILD_APP=OFF
  -DLLAMA_CURL=OFF -DLLAMA_OPENSSL=OFF -DGGML_NATIVE=OFF -DGGML_OPENMP=OFF -DGGML_VULKAN=OFF
  "-DGGML_CPU_ARM_ARCH=armv8.2-a+fp16+dotprod+i8mm"
 BUILD_COMMAND ${CMAKE_COMMAND} --build <BINARY_DIR> --config Release -j 4
 INSTALL_COMMAND ${CMAKE_COMMAND} --install <BINARY_DIR> --config Release
 BUILD_BYPRODUCTS ${LLAMA_ARCHIVES}
 LOG_CONFIGURE ON LOG_BUILD ON LOG_INSTALL ON LOG_OUTPUT_ON_FAILURE ON)
add_library(studiollm SHARED llm_jni.cpp)
add_dependencies(studiollm llama_build)
target_include_directories(studiollm PRIVATE "${LLAMA_PREFIX}/include")
target_compile_options(studiollm PRIVATE -O3 -Wno-deprecated-declarations)
target_link_libraries(studiollm PRIVATE -Wl,--start-group ${LLAMA_ARCHIVES} -Wl,--end-group android log m)
target_link_options(studiollm PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,-Bsymbolic" "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/llm.map")

# Two voices at once (voices.h). ONNX Runtime itself is the one beside sherpa-onnx, opened by name
# when needed; only its headers are needed here, of the same version, checked by hash.
set(ORT_HEADERS "${CMAKE_BINARY_DIR}/ort-1.28.2")
foreach(pair
 "onnxruntime_c_api.h:b69a133143c0da61782b2b02cc8a620d21ac139231fd211719776d10385135c1"
 "onnxruntime_cxx_api.h:c6bf005e4063b7db911d0a6b030452bcb9d4fc5e87530a39d94c4a5fcd311b61"
 "onnxruntime_cxx_inline.h:97f960b1bc4a372918893ef4c77102dee725ccfce0d76607f4570b03e7e28325"
 "onnxruntime_ep_c_api.h:db86df0f846b8d3bdbf429a5c76c5805293196575ca3c475878612591cd18e51"
 "onnxruntime_error_code.h:5ce3b054e798eced8d14f5b86e98692fd33470463f96194ce0700a2d53dd8721"
 "onnxruntime_float16.h:88b242845d25981633a0bbd1c148e273cf8bfb016ea3f57c4af41a06530f72b0")
 string(REPLACE ":" ";" pair "${pair}")
 list(GET pair 0 header)
 list(GET pair 1 hash)
 file(DOWNLOAD "https://raw.githubusercontent.com/microsoft/onnxruntime/v1.28.2/include/onnxruntime/core/session/${header}"
  "${ORT_HEADERS}/${header}" EXPECTED_HASH SHA256=${hash})
endforeach()
add_library(voices SHARED voices_jni.cpp)
target_include_directories(voices PRIVATE "${ORT_HEADERS}")
target_link_libraries(voices PRIVATE android log dl m)
target_compile_options(voices PRIVATE -O3)
target_link_options(voices PRIVATE "-Wl,-z,max-page-size=16384")
