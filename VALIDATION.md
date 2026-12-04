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

## 2.32.1 and 2.33.0 host measurements

On 2026-11-28, the pinned 668,757,119-byte Ultra Q8 file ran in the engine harness on x86-64
Linux with four threads. On the 34.90 s bundled fixture, the 2.31.0 and 2.32.1 smart paths used
8.47 s and 6.63 s including model initialization, with 18.2% WER and 14.2% CER on the main
transcript in both cases. The baseline comparison uses each version's normal recovery settings.
The 2.32.1 fast mode used 6.20 s. On a 418.82 s repetition of the same fixture, the 2.32.1 harness
finished in 78.24 s with 154 primary cues and zero overlapping primary cues.

The exact 2.33.0 optional model files were exercised in their pinned Linux runtimes. Each run
used the same 13 isolated 16 kHz mono clips taken from the reference fixture, about 32.70 s in
total including identical margin around each stimulus. Three clips contain only silence,
simulated breath, or music. WER and CER use reference words in the model's labeled languages.
A Linux process peak includes the runtime and is not an Android memory requirement.

| Model | Initialization and inference | WER | CER | Peak RSS |
| --- | ---: | ---: | ---: | ---: |
| Nemotron Unified 0.6B INT8 | 14.35 s | 22.2% | 15.9% | 2225 MiB |
| Qwen3-ASR 0.6B INT8 | 19.48 s | 21.2% | 14.9% | 1671 MiB |
| Moonshine Medium Streaming EN | 17.36 s | 13.7% | 8.9% | 722 MiB |
| Moonshine Tiny Streaming AR | 2.66 s | 100.0% | 40.0% | 126 MiB |
| Omnilingual CTC 300M INT8 | 6.04 s | 98.5% | 69.7% | 606 MiB |

The Arabic Tiny WER is based on a single three-word synthetic prompt. Omnilingual decoded its
upstream test recording, but dropped much of this fixture. Nemotron, Qwen3 and Moonshine Medium
each returned the full five-word synthetic whisper. On the five-word low-level phrase they
made one, two and one word error respectively. All five returned zero words for the three
non-speech clips. Most models still made errors in the English–French mixed prompt.

Android acceptance after download is a separate check: the app opens each verified model
package and requires text from a known short recording before making it selectable. The
benchmark in the app runs the installed models in sequence and reports timings, RTF, peak
observed memory and reference accuracy. Galaxy S23 Ultra performance has to be measured on
that device. The Linux numbers do not establish an improvement over the user's 6.1× measurement.


The broader regression run of the initial recovery implementation found increased primary
WER on overlapping speech (13.9% to 19.4%) and room whispers (7.4% to 14.4%) when the existing
second pass was bypassed. Version 2.33.1 restores that second pass and its conservative speech
map for Smart and Maximum Accuracy. The spectral detector is used for the additional bounded
review and for the empty-map fallback. The 2.32.1 speed figures above describe that tested
build only. See the Android and engine workflow runs for builds of the new revision.
