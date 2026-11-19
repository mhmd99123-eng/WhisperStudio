# Third-party components

- whisper.cpp / ggml v1.7.6 — MIT, Georgi Gerganov and contributors.
  License reproduced in `WHISPER_LICENSE`; source fetched by CMake.
  https://github.com/ggml-org/whisper.cpp/tree/v1.7.6
- Vulkan-Headers v1.3.296 — Khronos Group, Inc.; Apache-2.0 OR MIT licensing and
  individual notices as stated in upstream LICENSE.md and file headers.
  https://github.com/KhronosGroup/Vulkan-Headers/tree/v1.3.296
- AndroidX Compose, Material 3, Core, Lifecycle, Activity, Media3 — Apache-2.0.
  https://android.googlesource.com/platform/frameworks/support/
- Kotlin / kotlinx.coroutines — Apache-2.0, JetBrains and contributors.
  https://github.com/JetBrains/kotlin
- Gradle — Apache-2.0. Wrapper included in source distribution.
  https://github.com/gradle/gradle
- Silero VAD v5.1.2 — MIT, Silero Team. The license is included in
  `app/src/main/assets/SILERO_LICENSE.txt`. The GGML model is downloaded and
  checksum-verified at build time, then bundled in the APK for offline use.
  https://github.com/snakers4/silero-vad/tree/v5.1.2
  https://huggingface.co/ggml-org/whisper-vad
- Whisper model downloads: OpenAI Whisper and ggerganov/whisper.cpp model repository.
  Models are separate downloads, not bundled with the APK. Review the upstream model
  card/license when redistributing models.
  https://huggingface.co/ggerganov/whisper.cpp

Application MIT licensing does not replace component licenses. Preserve upstream
licenses and notices with any redistributed source or binary package.

## Fonts (SIL Open Font License 1.1)

Bundled in `app/src/main/assets/fonts/` from google/fonts (commit cc5661d), each with its OFL text:
Tajawal Bold (Boutros Fonts / Mourad Boutros), Almarai Bold (Boutros Fonts), Lalezar (Borna Izadpanah),
Amiri Bold (Khaled Hosny). The fonts are used unmodified to render burned-in subtitles.
