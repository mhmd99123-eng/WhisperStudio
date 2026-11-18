# Validation and remaining acceptance work

Validation date: 2026-11-18.

## Verified in the build environment

- Linux, Temurin JDK 17.0.21, Gradle 8.11.1, Android Gradle Plugin 8.9.2.
- Android SDK 35, NDK 27.2.12479018, CMake 3.22.1.
- ARM64 JNI native library cross-compiles and links with whisper.cpp v1.7.6,
  FP16/NEON CPU code and the Vulkan backend/shader bundle.
- `./gradlew testDebugUnitTest lintDebug assembleDebug` completed successfully.
- Ten JVM unit tests passed, zero failures/errors: six SRT/editor tests and four
  polyphase resampler tests. Includes long source-time gaps, one-hour sample origins,
  44.1 kHz conversion without cumulative drift, filter timing, and alias suppression.
- Android lint reports zero errors. Remaining warnings concern intentional ARM-only
  support, pinned dependency versions, storage API/style suggestions, and icon metadata.
- APK signature verification passes (debug signing, APK Signature Scheme v2).
- APK ZIP alignment passes with 16 KB native-library page alignment. ELF load
  segments of the native library use 0x4000 alignment.
- Manifest declares min SDK 31, target SDK 35, a private dataSync foreground service,
  wake lock permission, optional Vulkan, notification permission, and explicit
  exclusions from backup/device transfer.
- Workflow YAML structure validated: push, pull_request, workflow_dispatch;
  Ubuntu, JDK 17, pinned SDK/NDK/CMake, tests/lint/assembleDebug, and APK upload v4.

## Not verified / blocked

- No Android phone or emulator was available for executing this ARM64/FP16 build.
- Actual English/Arabic recognition, cue alignment, model memory requirements,
  Vulkan performance and driver recovery need physical-device tests.
- Foreground service behavior with screen off, OS timeouts, process death, notification
  denial, OEM battery policies, and one-hour recordings need device acceptance tests.
- Player/editor gestures, SAF model/media import, cancellation during downloads,
  persistence after process death, and actual MediaStore Downloads exports need
  on-device checks. Host tests do not substitute for these checks.
- Silero can miss whispered speech at low sensitivity; use high sensitivity or turn
  detection off for such recordings. The RMS fallback is used only if Silero fails to load.
- Accurate source offsets prevent silence-removal drift; they cannot guarantee
  frame-accurate speech timing. Whisper timestamps remain model estimates.
- Fatal driver crashes, native assertions and OS low-memory termination cannot be
  recovered as ordinary Java exceptions. Android 15's six-hour background data-sync
  limit still applies.
- Version 2.0 speed and timing changes (whole-file Silero map, packed windows, flash
  attention, thread choice, cue trimming) are unit-tested on the host for window packing
  and trimming only; real speed and accuracy on the S23 Ultra still need measurement.
- Community language-tuned models have no pinned SHA-256 and were not downloaded in CI.

## Device acceptance checklist before production release

1. Install the debug APK on an Android 12+ ARMv8.2/FP16 device (target: S23 Ultra).
2. Download and import models; verify cancellation, deletion, and airplane-mode use.
3. Transcribe English and Arabic, including a clip with initial silence, a long
   silent gap, low-volume speech, music, and nonzero audio PTS. Compare cue timings
   against the original player timeline with VAD on and off.
4. Compare GPU on/off; confirm CPU operation on a device with unusable/no Vulkan GPU.
5. Run a one-hour video with the screen off, cancel midway, reopen the app, and
   verify retained cues. Test Android 15's timeout and OEM battery restrictions.
6. Seek, edit text/times, nudge 100 ms, merge/delete, play live overlays, export SRT,
   reopen the exported file, and verify all edits and Unicode text.
7. Configure a private release signing key and complete release/device validation
   before distributing a production build. Never commit signing credentials.
