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

## 2.35.0 host measurements

2026-12-20, the app's engine on x86-64 Linux with Parakeet Ultra Q8, 2.34.4 against 2.35.0.

Project lab (`tools/engine_eval.py`, LibriSpeech test-other, seeds 23, 31, 59 and 71, four threads,
default settings). Mean word error rate; "special" counts the whispered, quiet or overlapped words.
The 2.34.4 engine ran with one detector thread so that a busy machine could not stall it.

| Recording | WER 2.34.4 | WER 2.35.0 | Special 2.34.4 | Special 2.35.0 | Time |
| --- | ---: | ---: | ---: | ---: | ---: |
| Talk | 4.5% | 4.5% | | | 25 -> 26 s |
| Whispers | 6.2% | 6.2% | 9.0% | 9.0% | 24 -> 25 s |
| Quiet voice | 3.9% | 3.9% | 4.3% | 4.3% | 24 -> 25 s |
| Music under talk | 5.5% | 5.5% | | | 26 -> 30 s |
| Overlapping voices | 16.3% | 16.4% | 19.9% | 20.1% | 22 -> 22 s |
| Whispers in a room | 13.5% | 9.6% | 22.9% | 14.8% | 24 -> 30 s |
| Whispers under music | 49.1% | 23.9% | 94.6% | 42.4% | 13 -> 27 s |
| Sounds without words | 7.5% | 7.0% | | | 14 -> 24 s |

No words were written over the wordless sounds by either version. The check's own gate reports the
later start of cues in "whispers under music" (73 -> 335 ms on seed 23): they are lines the old
version did not write at all. With the strong boost the extra look gained nothing and wrote a few
words over sounds, so it is off there; the output is that of 2.34.4 but for a short word now and then
that is kept because the model is sure of it ("oh" and "hello" under music on seed 23, 5.2 -> 6.0%).

Second set: 18 mixes, 1942 s, two threads, seeds not used while tuning. Seven human recordings give
the voices (the same as while tuning, in other mixes); whispers and quiet voices are derived from
them; music and everyday sounds are real recordings. "Outside" counts words outside the marked speech.

| Run | Normal speech | Whispered or quiet | Outside | Time |
| --- | ---: | ---: | ---: | ---: |
| 2.34.4, default | 2.44% | 43.98% | 18 | 395 s |
| 2.35.0, default | 2.34% | 28.13% | 32 | 477 s |
| 2.34.4, smart whisper boost | 2.44% | 33.63% | 13 | 404 s |
| 2.35.0, smart whisper boost | 2.44% | 25.50% | 17 | 539 s |

By scene, default: whispers with everyday sounds 3.5 -> 3.5%, with music 10 dB louder 42.6 -> 18.4%,
20 dB louder 95.6 -> 67.6%, quiet voice under music 31.7 -> 20.8%. Of the 14 more words outside, 6 are
laughter that is in the sound, 2 are the true first word of a line written 0.3 to 0.5 s early and 6
are one phrase invented over music. Recordings without speech gave no words.

loudnorm (EBU R128, -16 LUFS) before the engine, seeds 23 and 31: special words in "whispers under
music" 51.4 -> 54.1% and 21.2 -> 24.8% by default, 25.2 -> 41.4% and 16.8 -> 18.6% with the strong
boost; whispers in a room also worse. Left out.

TheWhisper Large v3 Turbo (TheStage AI), converted to GGML Q8 and run as the main model in the same
engine, default settings. Seed 23, Turbo against TheWhisper: talk 3.5 and 3.8%, whispers 8.7 and 11.9%,
overlapping voices 9.1 and 9.1%, whispers in a room 26.4 and 55.8%. On seed 31 it repeated or invented
text over whispers (252.5% and 110.3% wrong words). Left out. The conversion is ours, so this does not
judge the model in its own runtime.

The second reader and the automatic writing of a word heard by both models are covered by unit tests
and by reading the same stretches with the model on Linux. Not verified: the Cohere model and the
newer sherpa-onnx library on a phone, the time and memory there, and true whispers from a film.

## 2.36.0 host measurements

2026-12-23, x86-64 Linux. The pack `overlap-ultra-int8.tar` is made by `tools/overlap_pack.py` in CI
and its files are byte for byte the ones measured here.

Overlapping voices: 12 mixes, 770 s, two or three speakers from LibriSpeech test-other, the app's own
code (Ultra's cues, then `Overlap` with `voices.h`). Extra words are out of 2351.

| Run | Words lost in overlaps | Words lost elsewhere | Extra words |
| --- | ---: | ---: | ---: |
| 2.35.1 | 36.0% | 3.9% | 118 |
| 2.36.0 with the pack | 13.9% | 2.8% | 145 |

Per 65 s recording: 0.7 s to find, about 4 s to read (heavy overlap, two threads). 30 recordings
without overlapping voices (about 54 min): one place found, 0.3 s long. Peak memory of the pass,
measured in a Java process with the same native library: 1.5 GB.

Lines without times placed by the voice network, median error of a line's start and end, stretches cut
0 to 4 s too wide: normal speech 1679 -> 140 ms and 1308 -> 80 ms (69 lines); quiet voice under music
3241 -> 193 and 1721 -> 541 (9); whispers with everyday sounds 2442 -> 171 and 508 -> 142 (9); whispers
under music 10 dB louder 1778 -> 449 and 1521 -> 924 (9); 20 dB louder no gain (9, 3 not heard).

FireRedVAD ranking the extra look of 2.35 (seeds 23, 31, 59, 71, 83 and 97, a quarter of the speech as
the limit without the 60 s floor, so that the choice matters): whispers under music 39.6 -> 44.3%,
sounds without words 8.0 -> 7.2%, every other set the same. Left out; the engine is that of 2.35.1.

Not verified: the pass on a phone (time, memory and heat), films, and languages other than English.

## 2.37.0 host measurements

2026-12-23. The NPU cannot run here; `tools/encoder_pipe.py` stands in for it with the same encoder
(the 16-bit model the chip's file is compiled from) run by LiteRT on the CPU, behind the same door in
the engine. engine_eval, seeds 23, 59, 71 and 83, 64 results each, mean WER (%):

| Settings | Own encoder, 14 s | NPU model, 14 s | 20 s | 28 s |
| --- | ---: | ---: | ---: | ---: |
| default | 9.94 | 10.00 | 10.27 | 10.21 |
| whispers | 9.26 | 9.41 | 9.35 | 9.47 |
| whispers recording only | 5.5 | 5.5 | 5.9 | 6.3 |
| whispers in a room only | 9.2 | 9.3 | 9.3 | 10.1 |

Hence 14 s windows, and 20 s in fast mode only. Without the NPU the engine's output is byte for byte
that of 2.35.1 on the 183 s clip. An encoder that stops after 0 or 5 windows: the run finishes on the
CPU with all its lines.

Not verified: the app's own run on the phone (time, memory, and behaviour in the background).

## 2.37.1 on the user's phone, and 2.37.2

2026-12-23, Galaxy S23 Ultra, 2.37.1, 17 minutes of speech: NPU 419 windows at 332 ms (139 s);
overlapping voices 5 min to search and 3 min to read (21 places, 11 rewritten); peak memory 1.3 GB.

The same two models on a 4-core Neoverse-N2 (GitHub's ARM runner), ONNX Runtime 1.28.0, ms for 20 s
of sound. "Slow": two of the four cores shared with four busy programs each.

| Threads | Search, free | Search, slow | Read, free | Read, slow |
| --- | ---: | ---: | ---: | ---: |
| 4, spinning (before) | 125 | 1097 | 688 | 2653 |
| 5, spinning (before) | 355 | 1044 | 1457 | 3713 |
| 4, not spinning | 144 | 251 | 709 | 1343 |
| 5, not spinning | 183 | 273 | 993 | 1524 |

The 12 overlap recordings give the same text to the letter as 2.36.0 did. The new times on the phone
are not measured yet.

## 2.41 Lab: the full track, readings compared

2026-12-27, x86-64 Linux (GitHub runners, four threads), Parakeet Ultra Q8, the app's engine. "2.38.1" is the
engine of 542101f with the recovery of short words on (highest quality); without the full track 2.41 is that
engine unchanged. Fusion rules were chosen on seeds 23, 59, 71, 101-103, then all sets up to 305; seeds 401-408 and
long sets 1 and 5 were first used to compare finished versions (three window variants were compared on them too).
Recordings: `engine_eval.py` with 10 sentences (generated or real MUSAN music) and `long_talk.py`.

| 273 min, 39227 words | Wrong | Lost | Extra | WER |
| --- | ---: | ---: | ---: | ---: |
| 2.38.1, recovery of short words | 2662 | 1333 | 1020 | 12.78% |
| balanced, no full track | 2612 | 1328 | 1006 | 12.61% |
| 2.41, full track (balanced) | 2407 | 1260 | 1021 | 11.95% |

Only the sets kept for last (seeds 401-408): 14.17% -> 13.08%, lost 358 -> 336, extra 345 -> 331, better in 7 of 8.
Long natural speech (sets 1 and 5): 7.51% -> 6.58%, lost 27 -> 22, extra 54 -> 53. By scene, sets 401-408: whispers
6.89 -> 5.30, whispers in a room 9.29 -> 8.37, whispers under music 37.7 -> 34.6, talk 5.94 -> 6.01 (no gain), quiet voice
4.57 -> 4.57 (no gain). Time about twice the balanced run; peak memory 827 against 764 MB.

What was learned on the way:

- 2.40's full track (the stretches between speech windows, words above 0.62) changed no written word in six scenes and
  cost 24 % more time. Reading the whole track in plain windows *instead* loses whole windows now and then.
- A word that only gap fill heard, and no other reading, was right 16 times in 296. With the full track such words are
  no longer offered.
- Voting by majority looked best while tuning (13.16 -> 11.62%) but lost real words on other sets (233 -> 278): a word
  the first reading wrote is now left out only when nobody else heard it and it was under 50 % sure.
- The raised reading in the same windows as the first repeats its mistakes: half the gain of windows of its own.
- "Highest quality" (600 ms margins) was no better than balanced as the first reading on these sets.
- Cohere Transcribe 2 Nano on the same recordings, whole track: 11.55 against 12.51%. Letting it add and confirm words
  took lost words from 903 to 752 with extra words unchanged (638 -> 634). Not in the app yet.
- 20 s of silence and 20 s of noise gave no words.

Not verified: time, heat and memory on the phone, the NPU with the full track, and films.

## 2.42 Lab: quick review (Ultra once, Cohere on the doubtful places)

2026-12-27, GitHub runners, four threads, recordings not used before (seeds 501-507, long sets 2, 4 and 6; 15380
words; `quick_review_lab.py`, a port of VoiceCheck.kt). The full track is off by default from here on.

| | Wrong | Lost | Extra | WER | Time |
| --- | ---: | ---: | ---: | ---: | ---: |
| 2.38.1, recovery of short words | 1030 | 419 | 167 | 10.51% | 1736 s |
| Ultra, balanced | 972 | 461 | 151 | 10.30% | 1091 s |
| 2.42, quick review | 823 | 426 | 166 | 9.20% | 1383 s |

Cohere read about half of the sound. Better than 2.38.1 in 8 of 10 sets. Lost words did not improve on 2.38.1 here (419 -> 426),
unlike the estimate made on the older sets. Four synthesized sentences with swear words came back unmasked; a masked
word never replaces another in any case. The app itself weaves the words into the lines, which keeps a line whose words
Cohere did not hear, so its text can differ slightly from this port.

Not verified: Cohere's speed, heat and memory on the phone, and films.
