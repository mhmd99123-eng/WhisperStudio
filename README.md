# WhisperStudio

Offline Android subtitle workspace built with Kotlin, Jetpack Compose, Material 3,
Media3, and whisper.cpp v1.7.6 through JNI/NDK. No transcription server, API key,
account, or audio upload. Internet is used only when downloading a model.

## Requirements

- Android 12+ (API 31), ARM64 CPU with FP16, dot-product and int8 matrix-multiply (i8mm)
  instructions: Snapdragon 8 Gen 1 and newer, Tensor G1+, Dimensity 9000+, Exynos 2200+.
  Snapdragon 8 Gen 2 / Galaxy S23 Ultra is the target device. Older CPUs are unsupported.
- Space for the model plus roughly **230 MB per hour** of decoded float PCM.
- Sufficient free RAM for the selected model. The tiny/base/small models are safer
  starting points on phones. Model file size is not peak inference memory usage.
- Android-supported local media codec/container. DRM-protected media is unsupported.

## Version 2.0

- **Interface**: Arabic, right-to-left, four tabs: Transcribe (file, start, cues and editor),
  Watch (player with live subtitles and a following cue list), Models, Settings.
- **Models**: multilingual Tiny/Base/Small/Medium and Large v3 Turbo (Q5 and Q8, pinned SHA-256);
  language-tuned community Turbo models for Russian and dialectal Arabic (no pinned hash: GGML
  header validated, source shown); English-only models. Tuned models set their language.
- **Languages**: 34 Whisper languages in the picker plus Auto.
- **Decoding**: bulk PCM reads, block polyphase resampling (16 kHz passes through untouched),
  positional file writes and a non-blocking codec input loop. Decoders that support it downmix to
  stereo before output.
- **Transcription**: Silero maps speech over the whole file first, then windows (≤ 28 s) are packed
  on real pauses so words are not cut and silence is skipped. CPU flash attention; thread count
  defaults to performance cores (5 on Snapdragon 8 Gen 2). Utterances under one second are padded
  instead of being dropped. Accuracy mode adds temperature fallback to beam search.
- **Timing**: long sentences are split into balanced lines of at most N letters (default 42,
  counted in letters, not UTF-8 bytes), at word boundaries with punctuation preferred and no lone
  trailing word; each line is timed from its first token. Each cue is then trimmed to the speech
  it covers (never past detected speech). Existing transcripts can be split from the Transcribe tab.
- **v2.1 speed and stability**: three modes (fast / balanced default / accurate beam 5); Auto
  language is detected once then locked (no extra encoder pass per window); thread count follows
  the fast cores the process may use *now*, so backgrounding no longer oversubscribes CPUs; the
  inference thread runs at foreground priority; a Vulkan failure switches GPU off for good; cues
  with no detected speech under them, known hallucinated credits, and decoding loops are dropped;
  optional names/terms prompt; translate to English; ETA in status and notification.
- **Downloads**: four parallel HTTP Range segments with per-segment resume state, retries and
  a foreground service; whole-file SHA-256 check.
- **Export**: SRT, VTT, TXT, share sheet; search in cues; cue text follows its own script direction.
- **v2.2 quiet speech**: Silero runs on a high-passed, level-raised copy (min speech 60 ms) and
  also yields a low-threshold "maybe speech" map; the hallucination filter drops text only over
  background-level audio or for known credit phrases; repeated short replies are kept; a second
  pass re-transcribes speech-like regions that produced no text, with strong gain and a relaxed
  no-speech threshold.
- **v2.2 layout**: words from all segments of a window are re-cut by dynamic programming into
  cues of one or two balanced lines (≤ N letters each, ≤ 7 s, breaks preferred at sentence ends,
  pauses and clauses; continuing sentences stay together), then trimmed to speech and extended
  for readability (≥ 1 s, ~17 letters/s, ≤ 0.7 s after speech, 80 ms gap).
- **v2.2 audio preparation**: presets none / light (high-pass + level) / whisper (high-pass +
  upward compression, high sensitivity) / noisy (STFT Wiener-style reduction from a noise profile
  taken in silent parts + gentle compression). Sample positions never move.
- **v2.2 background**: the transcription service is sticky; if Android kills the process mid-run
  it restarts and resumes from the last saved cue (at most three automatic attempts). Decoding and
  detection also run at foreground thread priority.
- **Help**: a short how-to on the empty Transcribe tab and behind «التعليمات» in the top bar.
- **v2.3–2.5**: per-window language identification (optional allowed-language list); projects
  library with undo/redo; partial refinement with a larger model merged into the same transcript;
  clean-up rules (fillers toggle, digit style, replacements); quality report; ASS and PDF export;
  burn-in with draggable WYSIWYG placement, bundled Arabic fonts, colours, box, second (bilingual)
  track, safe-area guides, logo, clip and 9:16, H.264/HEVC; performance screen for long jobs.
- **v2.6 FFmpeg**: a minimal LGPL FFmpeg n7.1 is built into the app: audio decoding of most
  containers, instant MP4/MKV subtitle tracks (no re-encode), cleaned-audio WAV export at the
  source rate; share one or many videos from the gallery; transcription queue.
- **v2.7 speakers and AI clean-up**: on-device diarization (sherpa-onnx: pyannote segmentation
  3.0 + WeSpeaker CAM++; files over ~28 min are processed in 20-minute pieces whose voices are
  linked by voiceprint). Word timing now comes from the engine, so a cue in which a second voice
  answers gets a turn point and can be shown as a two-line dialogue with dashes, with speaker
  names, or in a colour per voice (preview, burn, ASS); simultaneous speech is flagged. Voices can
  be renamed, recoloured, merged and set per cue. A neural denoiser (DPDFNet, 16 kHz, spread over
  the fast cores, cached) can clean the audio before recognition, and a 48 kHz model cleans
  exported audio. Long-cue splitting uses real word times.
- **v2.8 word level**: spoken-word highlight (karaoke) in the preview and burn, and as one
  event per word in ASS; a waveform timeline under the player (peaks cached per file) with the
  cues as blocks in their speaker colours and word ticks: scrub, tap to jump, drag cue edges
  (bounded by the neighbours), set start/end at the playhead, split at the playhead (on the
  nearest word start). All edits are undoable.
- **v2.9 context assistant**: an optional on-device language model (Qwen3-4B-Instruct-2507,
  Q4_K_M, via llama.cpp in a separate library whose symbols stay private) reads the transcript
  in context. Proofreading sends uncertain words marked, accepts a line only when it stays close
  to the original (≤ about half the words changed), keeps timing, marks the cue and keeps its
  previous text for one-tap restore; all corrections are one undo step. A translator brief
  (topic, speakers, names and terms, dialect phrases with meaning) is saved as a text file.
  Prompts live in `assets/assistant/prompts.json` and are exercised in CI by
  `tools/assistant_check.py` through llama-server built from the same llama.cpp tag.
- **v2.11 hard audio**: audio preparation is two independent choices that combine: a whisper
  boost (strong upward compression, high speech sensitivity) and noise removal (none / steady
  noise from a noise print / DPDFNet). Without a speech map the noise print comes from the
  quietest frames of the file. *Smart transcription* runs a small model over the whole file and
  then re-transcribes only the doubtful cues with Large v3 Turbo, as suggestions. A stretch can be
  picked on the waveform timeline (widened so no cue is cut) and transcribed on its own with any
  model and its own audio preparation: beam 5, temperature fallback, full encoder window and a
  relaxed no-speech threshold, so quiet speech is kept; with DPDFNet only that stretch is cleaned.
  A speed test runs every installed model on the same 30 s of the open file (the most speech-dense
  stretch) and shows real-time factor, load time, an estimate for 10 minutes and each model's text.
  On the performance screen the app can stay black after the job and let the screen time out.
  Voices the speech detector misses: a fourth, very high sensitivity; at high sensitivity the
  second pass also checks stretches clearly louder than the background (hum-filtered frame level
  against the 10th percentile) that produced no text; *skip nothing* transcribes the stretches
  between speech windows too (cut at quiet points, pure background left out). Cue edges are
  trimmed to the speech map, or to loudness where it found nothing (also with speech detection
  off and for a picked stretch), so the cues no longer run into each other. In Watch a stretch
  is marked while playing: a tap at its start (set a second earlier), a tap at its end.
- **v2.12 engine**: whisper.cpp v1.9.5 and Silero VAD v6.2.0. Parakeet TDT v3 (NVIDIA, 25
  European languages including English and Russian) runs on whisper.cpp's Parakeet engine:
  greedy TDT decoding whose token frames and durations give the word timing directly; its cues
  go through the same layout, speech-map trimming, second pass, refinement and picked-stretch
  paths as Whisper's. Vulkan is no longer built. The context assistant is retired from the menus.
  `tools/english_check.py` (CI) compares Parakeet, Turbo and CrisperWhisper Turbo on the same
  English clips: plain, swear words, fillers, names, a quiet copy, and word timing.
- **v2.13 gap fill (Parakeet, off by default)**: Parakeet v3 is not tuned for code-switching
  and can drop the words of the second language in a mixed window. With *gap fill* on, after
  the passes the speech map minus the written words (0.15 s margin, at least 0.35 s, at most a
  quarter of the speech) is read again on its own with half a second of context; only the words
  inside each gap are reported (`onGap`) and become suggestions that put them, in time order,
  into the cue around them or a new cue. The main pass is unchanged and nothing is written
  until accepted. `tools/parakeet_check.py` (CI) found no clip-length text loss in whisper.cpp's
  Parakeet (every remainder of floor(samples/160) mod 8, unlike another port) and compares
  re-reading Spanish stretches of a mixed clip with Parakeet and Turbo.
- **v2.14 Parakeet Ultra and quiet voices**: Parakeet Ultra (Moondream's post-train of v3, same
  architecture) converted by CI with whisper.cpp's own converter, which reproduces ggml-org's
  v3 Q8 byte for byte. On 40 LibriSpeech test-other utterances in 25 s chunks (WER %, v3 →
  Ultra): clean 3.64 → 2.77, a quiet voice (-20 dB) between normal speech 3.50 → 2.92, far
  (-30 dB) 5.10 → 3.79, steady noise at 5 dB 14.29 → 13.56, wind-like noise at 0 dB 4.08 →
  4.37, music-like sound at 5 dB 3.79 → 3.50; same speed. The repository is private, so the
  file is downloaded in the browser and imported (the import recognises catalog files by
  their hash). Gap fill now also looks at "maybe speech" and stretches louder than the
  background, reading those (and confident-speech gaps that came back empty) with the
  whisper boost; outside confident speech a reading is kept only at mean confidence ≥ 0.45.
- **v2.15 engine check and Parakeet second pass**: `tools/engine_harness` compiles the app's
  `engine.cpp` unchanged for Linux behind a minimal JNIEnv, and `tools/engine_eval.py` (CI:
  `engine-check.yml`, `engine-settings.yml`) runs it with the app's settings on long recordings
  made from LibriSpeech test-other: talk, simulated whispers and a quiet voice between normal
  speech, music under talk, two overlapping voices, whispers in a room. It reports WER (cues,
  and with every gap-fill suggestion accepted), errors on the whispered/quiet/overlapped words,
  cue time in silence and sentence-onset error; each push is compared with the one before in
  the same job (identical engines give identical numbers; one fixed instruction set makes jobs
  comparable) and a regression fails the check. Findings: with Parakeet the second pass never
  looked inside a window (one segment per window); it now works between words and keeps only
  new, confident words (p ≥ 0.5): overlapping voices 16.7 → 14.3 % WER (second voice 26.1 →
  20.9), other recordings unchanged. Gap fill drops unsure words too. Whisper boost alone is
  the best setting for whispers, quiet voices and noisy rooms (room 9.8 → 7.4 %), at a small
  cost on clear talk (3.5 → 3.8); "skip nothing" and high sensitivity did not help. Filler
  removal keeps the remaining words' timing; auto performance mode is opt-in; a published
  APK version is never replaced.
- **v2.16 diagnosis and smart-model choice**: "Diagnose" in the picked-stretch dialog
  (Watch) measures why speech there was lost, numbers only so the report can be shared:
  Silero's speech share at medium and highest sensitivity, level and background (dB), words in
  the current transcript, and the words and mean confidence of the main model, the main model
  with the whisper boost and the smart model, each reading the stretch on its own; with a
  one-line conclusion (Silero skipped it, lost in the full run, too quiet, or another model
  hears it). The smart-transcription model is chosen next to its switch, and reports can be
  copied. Measured and left out: re-reading stretches with speech but no words with Turbo
  (engine flag 64, `smart-check.yml`). Replacing the cues around them took music under talk
  from 3.6 to 75.2 % WER; adding only new words Turbo was at least 70 % sure of still gave
  32.4 % (72 false words) and helped no recording, so it stays a measurement tool.
- **v2.17 faster burn-in**: the decoder is asked for its highest operating rate (Media3
  leaves it unset; the encoder already runs flat out), with one retry without it if a decoder
  refuses; an optional 30 fps cap drops frames before every other step (a 60 fps video burns
  about twice as fast, 24/30 fps keep every frame); the finished message gives the speed as a
  multiple of the video's length. One APK build per push. Measured and kept out: whisper.cpp
  v1.9.6 (identical except whispers in a room, 8.0 -> 8.9 % WER) and Silero VAD 6.3 (music
  under talk 3.6 -> 2.4 %, but whispers in a room 9.8 -> 12.9 % and whispers 8.3 -> 9.0 %);
  `vad-check.yml` converts and compares any Silero version, and the engine check builds each
  side with the whisper.cpp it pins.
- **v2.18 release build, smaller APK**: the published APK is a release build (not debuggable,
  so the Compose interface runs at full speed) signed with the same key, so it installs over
  earlier builds. Whisper Small is no longer inside the APK (624 -> about 140 MB, and no second
  488 MB copy on the phone); it downloads from the Models tab like the other models. A filler
  sound ("eh", "uh") heard only by the second pass needs 80 % confidence (a breath before a
  sentence was written as "Eh" over the next cue; engine check: two such "uh" gone, music under
  talk with all four whisper settings 4.4 -> 4.0 % WER, everything else identical). Subtitle
  files (SRT/VTT) can be shared to the app: with one video they open together, alone they go
  into the open video, and the burn tab opens. A file without speech gets an Arabic message
  with what to change.
- **v2.19 burn look, original to the trash, clearer queue**: text size on a slider (50-180 % of
  the former middle size); "behind the text": none, outline, or a box with its transparency
  (0-100 %), colour (black, white, navy, grey) and width (per line or the whole frame), the same
  in the preview, the burn and the ASS export. Optional: after a burn of the whole video whose
  result is as long as the source, the original goes to the trash (Android asks, unless the app
  may manage media; never after a clip). "Transcribe several videos" is always on the Transcribe
  tab; the queue shows each file done (tap to open its project), running or waiting, a failed
  file no longer stops the rest, and a notification says when the queue is done.
- **v2.20 measured presets, readability, quick review, saved styles**: the quick setups are now
  the three that measured best: "Normal film" (Parakeet Ultra, medium sensitivity, no gap fill),
  "Whispers and quiet voices" (the same plus the whisper boost) and "Smart transcription" (Ultra
  for the whole file, Turbo re-reads the doubtful lines as suggestions). A readability check
  (Netflix timing rules: at least 5/6 s on screen, at most 7 s, about 20 characters a second, a
  small gap before the next line) marks the lines that are hard to read; "Fix timing" stays
  longer into the silence after short or fast lines, gives touching lines the gap and splits
  lines over 7 s at the nearest pause, as one undoable step, never changing a word. Quick review
  on the Watch tab plays each doubtful line on repeat with Right / Edit / Next. Burn looks can
  be saved under a name and applied in one tap. A notification says when a transcription ends
  (when the app is not on screen) and opens the Watch tab.
- **v2.21 Android 17 memory, Netflix line breaks, reading limits per language**: Android 17 gives
  each app a memory limit from the phone's RAM, lower when the app is not on screen (on an 8 GB
  phone 3 GB, slowed down from about 90 %). The report now gives the most memory a transcription
  used (private memory plus swap, what the limit counts; mapped model and audio files are not)
  against that limit, or says the limit is off when the system shows it; if Android closed the app
  over the limit, it says so and does not restart the run in the background into the same wall.
  Optional Netflix line breaks for two-line cues: the longer line at the bottom, no one or two
  words alone on top, and in English a break after punctuation or before a conjunction or
  preposition, never after an article, a subject pronoun, an auxiliary or a preposition, nor
  inside a name; only the place of the break changes (new transcriptions, or "apply to the
  current transcript", undoable). The readability check follows each cue's language (Netflix:
  English 20 characters a second and 42 a line, Russian 17 and 39, most others 17 and 42) and
  marks lines longer than their language allows; "Fix timing" spreads such a line over two when
  the cue fits.
- **v2.22 ask another model in quick review**: the review card can read the doubtful line again
  with a model the user picks (Turbo, Small, Medium, Parakeet…; the last choice is kept), with a
  second of context on each side that is read but not taken; "+ second before" / "+ second
  after" widen what is taken (for a word cut at the edge), and the line may then grow into that
  time, never into its neighbour. The answer shows in the card with the changed words marked:
  take it, keep the original, or join the line (as answered, or as it is) to the line before
  (its words at the end) or after (its words at the start). One undoable step each.
- **v2.23 crash report, safer quick review**: when the app crashes (or Android closes it for not
  responding), the report is kept and shown at the next start to copy and send. The quick-review
  card takes at most about two fifths of the screen and scrolls inside, widening and merging sit
  behind "توسيع ودمج", and the transcript list no longer scrolls itself when it has no room.
- **v2.23.1**: fixed the crash when quick review starts (the waveform timeline drew a cue's text
  with a negative height while the tools folded away).
- **v2.24 quick review word by word**: the answer of the model asked shows each change on its own
  (in colour; dropped words struck through); tapping a change leaves the line's own words there,
  and "take" applies what is chosen. The line is found in the new reading by its words and their
  times together (a word the new reading timed just outside the line is kept when it is one of
  the line's words; the neighbouring line's words stay out). Measurements in the Quality lab
  workflow: Ultra unquantized (F16/F32) against Q8, and word voting across several readings.
- **v2.25 quick review edges**: the new reading often timed the neighbouring line's edge words into
  the line ("…with the fire, and" where "and" starts the next line); the last words that are the
  next line's first words, and the first words that are the previous line's last, now go back to
  them unless the line itself has them. Measured (Quality lab, Nov 2026): Ultra F16/F32 are no
  more accurate than Q8 (a word or two either way on 6 recordings) and 7 % / 40 % slower with
  1.5 / 2.7 GB of memory instead of 0.9, so Q8 stays. Before the edge fix, Ultra reading every
  line again made the mean WER worse (10.6 -> 13.7 %); after it, a little better (10.45 %; on the
  doubtful lines only 10.63 -> 10.54). A word vote of Ultra, Ultra with the whisper boost and Small
  was no better than Ultra alone (Small alone: worse), so there is no vote; the choice stays with
  the user, word by word. "Ask" now offers Ultra first, the best reader measured.
- **v2.30 output looks and shot changes**: a box per line drawn as one layer, so the small overlap
  between two lines is no longer a darker stripe (the preview now draws a box per line too, as
  burned); a third box choice, "one box" around all the lines; an optional soft shadow under the
  text (with or without an outline). "Timing to shot changes" (Transcribe, reading filter): the
  video is decoded once (hardware decoder, a few hundred brightness samples per frame, saved), hard
  cuts are found (camera moves and flashes are not cuts), and, as Netflix asks, an end within 12
  frames of a cut ends 2 frames before it, a start up to 12 frames after a cut (or 6 before)
  starts on it; never overlapping, never closer than the app's own gap, never making a line too
  fast to read (2.30.1); one undoable step. Checked on an Android 15 emulator: 85 of 85 cuts found
  in a test video.
- **v2.31 accuracy**: measured in the Quality lab's accuracy job (Nov 2026; Ultra Q8, two rounds,
  32 recordings of 30 sentences: talk, whispers, quiet voice, music, overlapping voices, room
  noise, wordless sounds). The engine now reads windows of at most 14 s (were 28): mean WER
  14.60 -> 14.13 % with the default settings, never worse on average in either round, the same
  with the whisper settings (10 s worse, 20 s like 14 s, 60 s worse; padding 150/600 ms no
  better than 300). The AI clean-up (DPDFNet, optional) is now half cleaned, half the original:
  the full clean-up took whispers for noise (whispered recordings 7 -> 41 % wrong words); half
  mixed keeps them, and with 14 s windows gave the best result measured (14.14 -> 12.64 %,
  music under talk 10.0 -> 6.9 %, no words written over laughs and sighs), at some cost on a
  few clean whispers, so it stays a choice for videos with music or noise.
- **v2.34 GigaAM (Russian)**: a new optional model under Modern, SberDevices' GigaAM, Russian
  only, through the sherpa-onnx engine already used for noise clean-up (no whisper.cpp change
  needed). This is the official sherpa-onnx conversion of GigaAM **v2** (~172 MB, int8 encoder),
  not v3: v3 (which adds punctuation and letter case) has no sherpa-onnx-ready conversion yet, so
  its output is lowercase with no punctuation. Verified against the model's own published test
  recording (full, correct Pushkin transcription) before being added; swap to v3 once a verified
  conversion exists. MIT licensed.
- **v2.34.1 missed-speech retry uses a second model**: "كلام ممكن ضايع" (possibly-missed speech)
  reaches that list only after the main model, boosted, already failed on it once (and, for
  Parakeet, after the automatic gap-fill pass tried too). Retrying it by hand ("ترجمة" / "فرّغ
  الكل") used to run the very same model again, which rarely changes the outcome. It now retries
  with the installed multilingual fallback model instead (the one smart transcription already uses
  as a second opinion), when one is installed and differs from the main model; otherwise it falls
  back to the previous behaviour unchanged. The result is still only ever a suggestion to accept or
  reject — nothing is written automatically.
- **v2.34.2 collapsible settings and model groups**: the Settings screen's seven sections (model,
  quality, silence, speakers, auto-correct, background, privacy) used to all sit open at once; they
  now fold closed and open on tap, like the burn panel already does, with only "النموذج واللغة"
  open by default. The Models screen's groups (Multilingual, Parakeet, Modern, …) fold the same
  way, opening by themselves the first time a group holds the model in use. Nothing about what a
  section does changed, only whether it is shown by default.
- **v2.34.3 pick the model for «فرّغ الكل» by hand, and a steadier Watch screen**: the missed-speech
  retry picked its fallback model automatically with no way to override it; a model chip next to
  "فرّغ الكل" now lets the user choose any installed model instead (default stays "تلقائي", the same
  automatic pick as before — nothing changes unless it is touched). Also: the "مراجعة سريعة" and
  "كلام ممكن ضايع" action rows on the Watch screen used to sit inside the same small scrolling box as
  the playback tools and status text, so as those came and went the action rows shifted position or
  scrolled out of reach, looking like the screen "jumped" and the buttons vanished. They now sit in a
  fixed spot right below that box, always in the same place.
- **v2.34.4 Watch screen can't overflow the bottom bar anymore**: 2.34.3's fix moved two action rows
  to a fixed spot, but that spot still had no scroll of its own — with a busy project (many doubtful
  lines, many possibly-missed stretches, the model-choice row) the combined height of the player,
  cards and tools could still exceed the screen, pushing the last row under the bottom navigation bar
  where it couldn't be reached or tapped. Everything above the cue list (player, region bar, the
  missed-speech/quick-review cards, the tools panel and its action rows) is now one scrollable section
  capped at 70% of the screen height; the cue list below it always keeps real, guaranteed room,
  whatever is shown above.
- **v2.35 quiet lines under film music, and a real second reader**. Default settings, 2.34.4 -> 2.35,
  wrong words, measured twice on material not used for tuning:
  - Project lab (4 sets, about 55 min): whispers under music 94.6 -> 42.4 %, whispers in a room
    22.9 -> 14.8 %, clear talk 4.5 % before and after, everything else the same, no words written
    over wordless sounds.
  - Real music and everyday sounds (32 min): whispers and quiet lines 44.0 -> 28.1 %, normal speech
    2.4 -> 2.3 %; whispers under music 20 dB louder stay mostly lost (96 -> 68 %). The price: one
    invented phrase over music.
  - The whispers are made from normal voices, and speed and accuracy on the phone itself are not
    measured yet. Details in VALIDATION.md.
  - *Why lines were lost*: the speech detector does not hear a whisper under music at any
    sensitivity, and lines Parakeet had read correctly were thrown away because the detector heard
    nothing and they were no louder than the music. Words the model is sure of are now kept.
  - *Extra look (Parakeet, automatic)*: stretches that still have no words and move like talk are
    read once more on their own, at most a quarter of the speech in the file (at least a minute), so
    runs with much music take longer. A lone word found this way is dropped, and the strong boost
    goes without it (nothing gained there).
  - *Smart transcription uses the model it names*: the screen said Turbo while the run used Small.
    One choice now serves both: the chosen model, else Cohere, else the best Whisper (Turbo first).
    Its time follows the length of the run (a fifth of it, half at maximum accuracy) instead of
    a fixed few seconds, loading the model is not counted, and it hears the same dialogue mix as
    the main model.
  - *Cohere Transcribe 2 Nano* (optional, 516 MB, Apache-2.0, 14 languages, no Russian): the second
    reader for doubtful lines and for stretches with no words, where Whisper writes a sentence over
    almost everything and Cohere stays silent. It gives no word times, so it is not the main model.
  - *A missing word is written by itself only when both models heard it* (one undo step takes it
    back); if the second reader hears nothing the suggestion is dropped; anything else stays a
    suggestion.
  - 5.1 files always use the dialogue mix. Speech detection runs on one thread: twice as fast on
    the test machine, and two threads could stall when the processor was busy.
  - sherpa-onnx is built from a pinned commit (`sherpa-android.yml`), since no release reads the
    Cohere model yet.
  - Measured and left out: Spleeter (whispers under music got far worse, 2 -> 35 % and 8 -> 72 %)
    loudnorm (whispers under music with the strong boost 25 -> 41 % and 17 -> 19 %), and
    TheWhisper Turbo (a little better than Turbo on overlapping voices, but it runs on inventing
    text over whispers: 252 % wrong words on one set). The phone's NPU is not tried yet.
- **v2.35.1 accepting a correction no longer joins lines**: the second model returns one block of
  text for a stretch, without word times. Accepting it replaced the short lines there by a few long
  ones (one user's 650 lines became 460), and lines the second model had not heard went with them.
  Corrections are now put word by word into the lines that are there, which keep their times; a line
  the second model has no words for stays; words said in a pause get a line of their own; a reading
  with less than half the words is not offered. Gap-fill suggestions work the same way, and
  suggestions saved by older versions are treated so when accepted.
- **v2.36 two people talking at once**. *الأصوات المتداخلة · Ultra* (optional, 1.07 GB, European
  languages, no Arabic) runs after a transcription, only where voices overlap: one small network
  finds who talks when, and a version of Parakeet Ultra that follows a chosen voice reads each on its
  own. The two are written as one cue, a line and a dash each. A new reading is taken only when it
  keeps most of what was written and adds words; it is one undo step. Also in the export menu, for a
  transcript that is already there.
  - Twelve recordings with overlapping voices (770 s, not used while tuning): words lost where voices
    overlap 36.0 -> 13.9 %, words lost elsewhere 3.9 -> 2.8 %, extra words 118 -> 145 of 2351, about
    7-8 % more time on a computer. In 54 minutes without overlapping voices it was mistaken once.
  - A reading without word times (Cohere) is placed where the voice is heard: a line's start was off
    by 1.7 s (median) and is now off by 0.14 s; the voice is found by FireRedVAD, 2.4 MB, built in.
  - Measured and left out: the same detector choosing where the engine looks again. Under a tight time
    limit whispers under music got worse (39.6 -> 44.3 %), and nothing else changed much.
  - The phone's NPU cannot be measured without the phone; it is not part of this version.
- **v2.37 Parakeet Ultra on the phone's NPU** (Snapdragon 8 Gen 2 only: Galaxy S23 Ultra). *تسريع
  Ultra · شريحة NPU* (optional, 1.25 GB) does the model's sound encoder on the Hexagon chip through
  LiteRT; the words are still written by the app's own engine, with every pass it has. If the chip
  does not load or stops answering, the CPU does that window and the ones after it, and the report
  says so. Not used for less than a minute of sound (loading takes 2 s). On by default once installed;
  the switch is in *الجودة والسرعة*.
  - Measured on the user's S23 Ultra with the test app: 331-334 ms for a window of up to 30 s, 60
    times real time with full 30 s windows, steady for two minutes at thermal status 0, 4.27 % WER
    on 468 words, the same as on a computer.
  - The app reads windows of at most 14 s because whispers need it, and a window costs the NPU the
    same whatever its length, so the app is slower than that test. Fast mode reads up to 20 s: 16
    windows instead of 27 for the 183 s clip.
  - The whole app has not been timed on the phone yet.
  - 2.37.1 leaves out LiteRT's Google Play delivery, which had brought WorkManager and a
    start-at-boot permission along (2.37.0 was published with them for a few minutes).
- **v2.37.2 the overlapping voices pass does not stall in the background**. On the user's phone it
  took 8 minutes for 17 minutes of speech. ONNX Runtime's threads wait by spinning, and with fewer
  cores than threads (an app in the background) they take the core from each other. Now they do not
  spin, there are no more threads than fast cores at that moment, sound without lines is not
  searched, and a place with one voice is not read. The other ONNX models get no more threads than
  cores either. The speed test's old results can be cleared (*مسح نتائج الاختبار*).

## Use

1. Open **Models**. Download a model or import a whisper.cpp GGML `.bin` model.
   GGUF and OpenAI `.pt` models are not supported. Downloads are cancellable,
   saved atomically, and checked against Hugging Face LFS SHA-256 hashes.
2. Tap **Use model**, then **Studio → Open media**. The storage picker grants access
   to only your selected file. Keep that source file available while editing.
3. Choose language, silence skipping, sensitivity, whisper boost, GPU, and accuracy.
   Use a multilingual model for Arabic; `.en` models are English-only.
4. Tap **Transcribe**. Processing runs in a foreground service with a notification,
   Cancel action, and partial wake lock. Cue results appear as windows complete.
5. Play the media to see synchronized subtitles and the active highlighted row.
   Tap a cue to seek. **Edit** changes text and timestamps, nudges by 100 ms,
   deletes a cue, or merges it with the next cue. Editing is enabled after the run.
6. **Save .srt** exports the current edits as UTF-8 to
   `Downloads/WhisperStudio/`. **Copy text** copies the transcript.

The current source, model choice, controls, and cues are saved locally and restored
on relaunch. Starting another run/file prompts before replacing existing cues.
Interrupted runs retain completed cues; restarting transcribes from the beginning.

## Timestamp contract

The audio decoder preserves decoded presentation timestamps on an absolute media
sample timeline. Stereo is downmixed and resampled to 16 kHz mono float PCM on disk;
timestamp discontinuities create silence at their original position. This avoids
holding an hour-long recording in the Java heap.

Inference receives **contiguous, non-overlapping source windows** of at most 28 seconds.
With speech detection on, Silero runs over the whole file in 120 s blocks and produces a padded
speech map (for windows) and a tight one (for cue trimming). Windows start 300 ms (fast) or 600 ms
(accurate) before speech, keep pauses up to 3 s, and a long utterance is cut at the quietest 20 ms
frame of its last six seconds. Without Silero, an RMS gate trims fixed windows. With detection off,
fixed windows are cut at a quiet point. Whisper boost applies bounded gain after window selection.

The JNI bridge carries each window's exact `startSample` origin. Whisper timestamps
(10 ms ticks) are converted back with `(startSample + tick * 160) * 1000 / 16000`.
`whisper_full_params.offset_ms` is **zero for the sliced contiguous window**. Setting
it to the original media offset on a slice would incorrectly skip that much audio
a second time. Absolute origins are added exactly once to output cues.

This removes drift caused by silence deletion or cumulative window rounding.
It does **not** promise frame-accurate speech alignment: Whisper estimates timings,
window boundaries can split words, and energy VAD can miss extremely quiet speech
or retain noise/music. Turn VAD off for difficult quiet recordings and inspect cues.
`no_context=true` and `n_max_text_ctx=0` disable previous-window prompt context;
these reduce repetition but cannot guarantee hallucination-free transcription.

## Native backend

- whisper.cpp commit `a8d002cfd879315632a579e73f0148d06959de36` (v1.7.6).
- Vulkan headers v1.3.296; CMake downloads source dependencies on first build.
- `patch-upstream.cmake` applies two idempotent build-system fixes to the pinned
  source: forward Ninja to the host shader build, and supply the Android target
  to the ARM feature diagnostic. Inference source is unchanged.
- `WHISPER_VULKAN=ON` maps to upstream `GGML_VULKAN=ON`.
- ARM64 NEON, FP16, dotprod and i8mm kernels; threads follow the available fast cores.
- GPU-off chooses CPU explicitly. Unavailable GPU / recoverable initialization or
  inference failure falls back to CPU. A failed GPU window is discarded before
  retrying, so callbacks do not duplicate cues.
- Vulkan driver crashes, fatal upstream assertions, or Android's low-memory killer
  cannot be caught as recoverable inference errors. Validate the CPU mode on your
  particular model/device if a GPU driver is unstable.
- Vulkan can schedule unsupported operations on the CPU. After an interrupted
  run the restored session defaults to the CPU, while keeping its saved cues.

## Build an APK

Install JDK 17 and Android SDK command-line tools. The pinned toolchain is:

```sh
sdkmanager 'platforms;android-35' 'build-tools;35.0.0' \
  'ndk;27.2.12479018' 'cmake;3.22.1'
chmod +x gradlew
./gradlew testDebugUnitTest lintDebug assembleDebug
# Optional side-by-side APK when an earlier signing key is unavailable:
./gradlew -PstudioParallelInstall=true assembleDebug
```

Set `ANDROID_HOME` or `sdk.dir` in your own untracked `local.properties`.
The NDK's host `glslc` compiles Vulkan shaders. An explicit host CMake toolchain supplies the host compiler and Ninja path
for the upstream shader-generator sub-build. Linux and macOS hosts are supported.
16 KB page-size support is enabled for native Android builds.

Output: `app/build/outputs/apk/debug/app-debug.apk`.

`.github/workflows/build-apk.yml` runs on every push, pull request, or manual dispatch
using Ubuntu, JDK 17, and pinned SDK/NDK/CMake. It runs unit tests and lint, builds
an APK, and uploads `WhisperStudio-debug-arm64` with `actions/upload-artifact@v4`.
The first build downloads dependencies and compiles Vulkan shaders; it is not
instantaneous. The artifact appears after the workflow succeeds.

This debug APK is installable and debug-signed. Store distribution requires your own
release signing key and release process; no private signing key is checked in.

## Background limits and privacy

Android 15 limits data-sync foreground services to a cumulative six hours per day
when the app is in the background. The app handles the timeout and saves cues.
Android/OEM force-stop, reboot, process death, battery restrictions, or exhausted
storage/RAM can still interrupt work. Do not assume a foreground service can bypass
OS limits. Models are under the app's private `filesDir/models/`. Uninstalling the
app removes models/session data; exported SRT files remain in Downloads.
No analytics, ads, telemetry, or cloud audio processing are included. Backup is disabled.

## Validation and release gate

See `VALIDATION.md` for build evidence and the remaining device acceptance checks.
Compilation and host unit tests alone do not certify production readiness or
Snapdragon GPU stability. Validate an hour-long real recording with the screen off,
Arabic and English models, VAD on/off, quiet speech, cancellation, editing/export,
and Android 15 timeout behavior before shipping to other users.

## Licensing

Application source: MIT (`LICENSE`). whisper.cpp/ggml: MIT; Vulkan-Headers: Apache-2.0
and MIT as specified upstream; AndroidX/Material/Media3: Apache-2.0. Model licenses
and upstream notices remain applicable. See `THIRD_PARTY_NOTICES.md`.
