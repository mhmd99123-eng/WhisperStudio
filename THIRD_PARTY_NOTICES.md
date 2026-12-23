# Third-party components

- whisper.cpp / ggml v1.9.5 (including its Parakeet engine) — MIT, Georgi Gerganov and
  contributors. License reproduced in `WHISPER_LICENSE`; source fetched by CMake.
  https://github.com/ggml-org/whisper.cpp/tree/v1.9.5
- Vulkan-Headers v1.3.296 — Khronos Group, Inc.; Apache-2.0 OR MIT. Only fetched when the
  optional Vulkan build is turned on (off by default).
  https://github.com/KhronosGroup/Vulkan-Headers/tree/v1.3.296
- AndroidX Compose, Material 3, Core, Lifecycle, Activity, Media3 — Apache-2.0.
  https://android.googlesource.com/platform/frameworks/support/
- Kotlin / kotlinx.coroutines — Apache-2.0, JetBrains and contributors.
  https://github.com/JetBrains/kotlin
- Gradle — Apache-2.0. Wrapper included in source distribution.
  https://github.com/gradle/gradle
- Silero VAD v6.2.0 — MIT, Silero Team. The license is included in
  `app/src/main/assets/SILERO_LICENSE.txt`. The GGML model is downloaded and
  checksum-verified at build time, then bundled in the APK for offline use.
  https://github.com/snakers4/silero-vad
  https://huggingface.co/ggml-org/whisper-vad
- Whisper models (MIT, OpenAI; GGML conversions by ggerganov/whisper.cpp). The full
  multilingual Small model (`ggml-small.bin`, checksum-verified) is bundled in the APK;
  other models are optional downloads. Review the upstream model card when redistributing.
  https://huggingface.co/ggerganov/whisper.cpp
- NVIDIA Parakeet TDT 0.6B v3 — CC-BY-4.0, NVIDIA (GGML conversion by ggml-org, MIT).
  Optional download from the Models tab, checksum-verified; not bundled.
  https://huggingface.co/nvidia/parakeet-tdt-0.6b-v3 · https://huggingface.co/ggml-org/parakeet-GGUF
- Parakeet Ultra — CC-BY-4.0, Moondream (a post-train of NVIDIA's Parakeet TDT 0.6B v3,
  CC-BY-4.0). Weights from moondream/parakeet-ultra at revision
  73175eb7aeb0d82f1e2a6b53b3aabc10a90bcd0b, placed into the v3 NeMo archive and converted with
  whisper.cpp v1.9.5's Parakeet converter, then quantized to Q8_0 (`tools/ultra_convert.py`,
  `.github/workflows/parakeet-ultra.yml`); its 6-tensor voice-activity head is not used.
  Optional, imported by the user; not bundled. https://huggingface.co/moondream/parakeet-ultra
- FFmpeg n7.1 — LGPL-2.1-or-later. A minimal static build (demuxers, audio decoders,
  MP4/MKV muxers, swresample; no GPL or non-free parts) is compiled from the official
  source at build time (`app/src/main/cpp/CMakeLists.txt` has the exact configuration).
  This application's own source is published, so it can be rebuilt and relinked with a
  modified FFmpeg. https://git.ffmpeg.org/ffmpeg.git (tag n7.1)
- sherpa-onnx at commit 37c91a1a513772576449a4d46ac83ddc7e9ced60 (after v2.0.4) — Apache-2.0,
  k2-fsa (Xiaomi) and contributors. Built unmodified for Android by
  `.github/workflows/sherpa-android.yml`, published with its license in this repository's
  `models` release and downloaded at build time; the Kotlin API files the app uses are under
  `app/src/main/java/com/k2fsa/sherpa/onnx/` (`OfflineRecognizer.kt` without its list of sample
  models). https://github.com/k2-fsa/sherpa-onnx
- ONNX Runtime 1.28.2 (shipped beside the sherpa-onnx Android library) — MIT, Microsoft.
  https://github.com/microsoft/onnxruntime
- pyannote segmentation 3.0 (speaker segmentation, ONNX export by sherpa-onnx) — MIT,
  Hervé Bredin / pyannote. https://huggingface.co/pyannote/segmentation-3.0
- WeSpeaker CAM++ speaker embeddings (VoxCeleb) — WeSpeaker toolkit Apache-2.0; the
  VoxCeleb-derived weights are CC-BY-4.0. https://github.com/wenet-e2e/wespeaker
- DPDFNet speech enhancement models (dpdfnet2, dpdfnet2_48khz_hr) — Apache-2.0, Ceva.
  https://huggingface.co/Ceva-IP/DPDFNet
  The speaker and enhancement models are downloaded from the sherpa-onnx releases at build
  time and bundled under `assets/speech/` for offline use.
- llama.cpp b12538 (including its own ggml) — MIT, Georgi Gerganov and contributors.
  Built from source at build time into `libstudiollm.so` for the context assistant.
  https://github.com/ggml-org/llama.cpp/tree/b12538
- Qwen3-4B-Instruct-2507 (GGUF Q4_K_M by lmstudio-community) — Apache-2.0, Alibaba Qwen.
  Optional download from the Models tab, checksum-verified; not bundled.
  https://huggingface.co/Qwen/Qwen3-4B-Instruct-2507

Application MIT licensing does not replace component licenses. Preserve upstream
licenses and notices with any redistributed source or binary package.

## Fonts (SIL Open Font License 1.1)

Bundled in `app/src/main/assets/fonts/` from google/fonts (commit cc5661d), each with its OFL text:
Tajawal Bold (Boutros Fonts / Mourad Boutros), Almarai Bold (Boutros Fonts), Lalezar (Borna Izadpanah),
Amiri Bold (Khaled Hosny). The fonts are used unmodified to render burned-in subtitles.

The offline recognition benchmark includes the public inaugural address excerpt distributed as
`samples/jfk.wav` with the pinned whisper.cpp source. The additional spoken prompts are
synthetic eSpeak NG voices. The whisper, exhalation, noise and music scenarios are constructed
fixtures. The Arabic and French prompts and the within-sentence switch have their own references.
Timing references are clip speech boundaries in milliseconds, not hand-aligned word boundaries.

- Moonshine Voice 0.1.6 and its Medium English Streaming and Tiny Arabic Streaming models are
  MIT-licensed by Useful Sensors, Inc. (Moonshine AI). The Android SDK and its matching ONNX
  Runtime are bundled, with notices in `app/src/main/assets/licenses`. The two quantized model
  packs are optional downloads from the official Moonshine CDN. The runtime's ELF library name
  is made distinct from Sherpa's ONNX Runtime to keep the two versioned dependencies separate.
  https://github.com/moonshine-ai/moonshine/tree/v0.1.6
- Qwen3-ASR 0.6B INT8 is the Sherpa-ONNX packaging of the Qwen3-ASR conversion. It is an
  optional checksum-verified download.
  https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models
- LiteRT (Google, Apache-2.0), with its Qualcomm dispatch library, and Qualcomm's QNN runtime 2.50.0
  (Qualcomm AI Engine Direct, under Qualcomm's own terms): Parakeet Ultra's encoder on the NPU.
  The encoder file (optional download) is Parakeet Ultra compiled for the SM8550, CC-BY-4.0.
  https://huggingface.co/timmyboy26/parakeet-ultra-LiteRT-NPU
- Multitalker Parakeet Ultra (optional download, reads one voice of several) — CC-BY-4.0. Based on
  Parakeet Ultra by Moondream and on NVIDIA's Parakeet TDT 0.6B v3; ONNX version by Enes Altun.
  Nemotron-3 Diarization by NVIDIA (same download, finds who talks when) — OpenMDW-1.1, its text is
  in the pack (`LICENSES.txt`). MatMul weights were stored in 8 bits by `tools/overlap_pack.py`.
  `voices.h` follows the feature extraction and decoding of parakeet-rs (MIT/Apache-2.0).
  https://huggingface.co/altunenes/parakeet-rs · https://github.com/altunenes/parakeet-rs
- FireRedVAD (where a line without times is said) — Apache-2.0, Copyright 2026 Xiaohongshu.
  `app/src/main/cpp/voice_net.bin` holds the weights of its non-streaming VAD checkpoint, re-ordered
  by `tools/voice_net.py`; `voice_net.h` is this project's own implementation of the network.
  https://github.com/FireRedTeam/FireRedVAD
- Cohere Transcribe 2 Nano INT8 is the sherpa-onnx packaging of Cohere's speech model,
  Apache-2.0. It is an optional checksum-verified download.
  https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models
- Nemotron Labs Unified ASR 0.6B INT8 uses Pozdnekov Labs' offline Sherpa-ONNX conversion
  under OpenMDW 1.1. The optional package uses the converter's embedded automatic language
  bias, and includes NVIDIA's license and copyright notice.
  https://huggingface.co/pisar/nemotron-unified-asr-0.6b-sherpa-onnx
- Meta Omnilingual ASR is the Sherpa 300M CTC INT8 conversion. The optional files include
  the license published with the weights.
  https://huggingface.co/csukuangfj/sherpa-onnx-omnilingual-asr-1600-languages-300M-ctc-int8-2025-11-12
- GigaAM v2 (Russian, NeMo transducer) — MIT, SberDevices/Salute Developers. Official
  sherpa-onnx conversion (`sherpa-onnx-nemo-transducer-giga-am-v2-russian-2025-04-19`), an
  optional checksum-verified download. Output is lowercase without punctuation (the model's
  own limitation); GigaAM v3, which adds punctuation and casing, has no sherpa-onnx-ready
  conversion yet as of this release.
  https://github.com/salute-developers/GigaAM ·
  https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models
- Apache Commons Compress 1.27.1 decompresses the verified Qwen3-ASR tarball. Apache-2.0.
  https://commons.apache.org/proper/commons-compress/
