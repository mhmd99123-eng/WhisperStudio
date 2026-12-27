#include <jni.h>
#include "voice_activity.h"
#include "hybrid_vad.h"
#include "diagnostic_trace.h"
#ifndef WS_HARNESS
#include "media_core.h"
#endif
#include <chrono>
#include <utility>
#include "cue_split.h"
#include "cpu_cores.h"
#include "cue_layout.h"
#include "second_opinion.h"
#include "dsp.h"
#include "voice_net.h"
#include <whisper.h>
#include <parakeet.h>
#include <ggml-backend.h>
#include <algorithm>
#include <atomic>
#include <cctype>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <string>
#include <vector>
#include <set>
#include <map>

// The voice network's weights (voice_net.h), linked in as they are.
#ifdef STUDIO_VOICE_NET
__asm__(".section .rodata\n.balign 16\n.global studio_voice_net\n.hidden studio_voice_net\nstudio_voice_net:\n.incbin \"" STUDIO_VOICE_NET "\"\n.global studio_voice_net_end\n.hidden studio_voice_net_end\nstudio_voice_net_end:\n.byte 0\n.text\n");
extern "C" __attribute__((visibility("hidden"))) const unsigned char studio_voice_net[], studio_voice_net_end[];
static const unsigned char *const kVoiceNet = studio_voice_net, *const kVoiceNetEnd = studio_voice_net_end;
#else
static const unsigned char *const kVoiceNet = nullptr, *const kVoiceNetEnd = nullptr;
#endif
#include <stdexcept>

namespace {
std::atomic<bool> cancelled{false};
using Clock = std::chrono::steady_clock;
thread_local std::string nextTrace, sourcePcm;
thread_local int64_t nextLimit=0;
thread_local int sourceFd=-1, sourceTrack=-1;
struct Mapping {
 int fd = -1; float *data = nullptr; size_t bytes = 0;
 explicit Mapping(const char *path) {
  fd = open(path, O_RDONLY);
  if (fd < 0) throw std::runtime_error("Cannot open decoded audio");
  struct stat st{};
  if (fstat(fd, &st) || st.st_size <= 0 || st.st_size % sizeof(float)) { close(fd); fd=-1; throw std::runtime_error("Invalid PCM file"); }
  bytes = static_cast<size_t>(st.st_size);
  auto p = mmap(nullptr, bytes, PROT_READ, MAP_PRIVATE, fd, 0);
  if (p == MAP_FAILED) { close(fd); fd=-1; throw std::runtime_error("Cannot map PCM"); }
  data = static_cast<float *>(p);
  madvise(p, bytes, MADV_SEQUENTIAL);
 }
 ~Mapping() { if (data) munmap(data, bytes); if (fd >= 0) close(fd); }
};
// Everything a pass needs to turn Whisper output into finished cues.
struct Bridge {
 JNIEnv *env; jobject callback; jmethodID segment;
 const float *audio = nullptr;
 float floor = 0.0005f;                                    // background level (RMS)
 const std::vector<studio::SpeechWindow> *tight = nullptr; // speech close to the words
 const std::vector<studio::SpeechWindow> *loose = nullptr; // anything that may be speech
 const std::vector<studio::SpeechWindow> *loud = nullptr;  // louder than the background (timing fallback)
 DiagnosticTrace *trace = nullptr;
 bool snap = false;
 int max_chars = 0, max_lines = 2;
 std::string last_text; int repeats = 0;
 std::vector<studio::SpeechWindow> covered;               // source ranges that produced text
 std::vector<studio::SpeechWindow> mainCovered;           // sorted snapshot, used by the second pass
 bool rescue = false;
 bool lookingHard = false;                                // the extra look: stretches where talk is only likely
 std::string language;                                    // language of the current window
 std::string rescueLabel;                                 // "3/12" during the second pass
 std::vector<studio::SpeechWindow> *words = nullptr;      // gap fill only: where each written word is
 std::vector<studio::Word> *kept = nullptr;               // full track: every written word, to compare with the other readings
};

// [method]: the callback to call (default: onSegment, a finished cue).
void emit(Bridge &b, long long start, long long end, const std::string &text, const std::vector<float> &conf, const std::vector<int64_t> &times, jmethodID method = nullptr) {
 if (end <= start || text.empty()) return;
 jbyteArray bytes=b.env->NewByteArray(static_cast<jsize>(text.size()));
 b.env->SetByteArrayRegion(bytes,0,static_cast<jsize>(text.size()),reinterpret_cast<const jbyte *>(text.data()));
 // One confidence per word (0-100), in the order of the words in `text`.
 std::vector<jbyte> percent(conf.size());
 for (size_t i = 0; i < conf.size(); ++i) percent[i] = static_cast<jbyte>(std::clamp(static_cast<int>(conf[i] * 100.f + 0.5f), 0, 100));
 jbyteArray confidence=b.env->NewByteArray(static_cast<jsize>(percent.size()));
 if (!percent.empty()) b.env->SetByteArrayRegion(confidence,0,static_cast<jsize>(percent.size()),percent.data());
 // Word timing (absolute ms, start/end per word) for speaker turns and word-level work.
 std::vector<jint> ms(times.size());
 for (size_t i = 0; i < times.size(); ++i) ms[i] = static_cast<jint>(times[i] * 1000 / 16000);
 jintArray wordTimes=b.env->NewIntArray(static_cast<jsize>(ms.size()));
 if (!ms.empty()) b.env->SetIntArrayRegion(wordTimes,0,static_cast<jsize>(ms.size()),ms.data());
 jstring language=b.env->NewStringUTF(b.language.c_str());
 b.env->CallVoidMethod(b.callback,method ? method : b.segment,static_cast<jlong>(start*1000/16000),static_cast<jlong>(end*1000/16000),bytes,confidence,wordTimes,language);
 b.env->DeleteLocalRef(bytes); b.env->DeleteLocalRef(confidence); b.env->DeleteLocalRef(wordTimes); b.env->DeleteLocalRef(language);
 if (b.env->ExceptionCheck()) cancelled=true;
}

// Parakeet stays silent over music and noise, so words it is this sure of are kept even where
// the speech detector heard nothing and they are no louder than what plays around them.
constexpr float kKeepSure = 0.5f;

// Is this Whisper segment real speech, or text invented over silence/music?
const char *rejectionReason(Bridge &b, long long start, long long end, const std::string &text, float sure = 0.f) {
 if (end <= start) return "توقيت خارج النافذة";
 if (studio::trim(text).empty()) return "نص فارغ";
 // Second pass: anything the main pass already transcribed is not repeated.
 if (b.rescue && studio::speech_coverage(b.mainCovered, start, end) > 0.5) return "يتداخل مع تفريغ موجود";
 if (b.loose && b.audio) {
  const double maybe = studio::speech_coverage(*b.loose, start, end);
  // No speech-like sound at all and only background level: invented. (Film music counts as
  // background: this rule used to throw away quiet lines Parakeet had read correctly under it.)
  if (maybe <= 0.0 && !(b.words && sure >= kKeepSure) && studio::rms(b.audio, static_cast<size_t>(start), static_cast<size_t>(end)) < b.floor * 2.5f) return "نشاط تحت مستوى الخلفية";
  // Known subtitle-credit phrases need solid speech underneath to be kept.
  if (b.tight && studio::is_boilerplate(text) && studio::speech_coverage(*b.tight, start, end) < 0.35) return "عبارة متكررة من النموذج مع دليل صوتي ضعيف";
 }
 // Decoding loops repeat a long line again and again; real short replies
 // ("yes… yes") are kept.
 const std::string t = studio::trim(text);
 if (t == b.last_text && studio::utf8_length(t) >= 12) { if (++b.repeats >= 2) return "تكرار من مفكك الترميز"; }
 else { b.last_text = t; b.repeats = 0; }
 return nullptr;
}

// One recognized segment on the source timeline, with its tokens (word timing, confidence).
struct Segment { long long start = 0, end = 0; std::string text; std::vector<studio::Piece> pieces; };

// Cues trimmed to the speech they cover, kept readable, and handed to the app.
void emitCues(Bridge &b, std::vector<studio::LaidCue> cues, int64_t window_end) {
 for (auto &c : cues) {
  long long s = c.start, e = c.end;
  // Models open a cue early and close it late across pauses; trim it to the speech it covers
  // (never past detected speech). Where the speech map found nothing (or there is none), loudness.
  if (b.snap) {
   const long long minimum = 16000 * 3 / 10;
   const bool done = b.tight && studio::snap_to_speech(*b.tight, s, e, minimum);
   if (!done && b.loud) studio::snap_to_speech(*b.loud, s, e, minimum);
  }
  c.start = s; c.end = e;
 }
 studio::ensure_readable(cues, window_end);
 for (const auto &c : cues) { if (cancelled) return; emit(b, c.start, c.end, c.text, c.conf, c.times); }
}

// Turns the segments of one window into laid-out, trimmed, readable cues.
void layoutAndEmit(Bridge &b, const std::vector<Segment> &segments, int64_t window_end) {
 std::vector<studio::Word> words;
 std::vector<studio::LaidCue> plain;
 for (const auto &s : segments) {
  if (cancelled) return;
  const long long start = s.start, end = s.end;
  float sure = 0.f;
  for (const auto &piece : s.pieces) sure += piece.p / static_cast<float>(s.pieces.size());
  const char *reason = rejectionReason(b, start, end, s.text, sure);
  if (b.trace && b.trace->active()) {
   b.trace->notes << (reason ? reason : "نص النموذج") << " @" << start/16 << "–" << end/16 << " ms " << s.text;
   if (!b.language.empty()) b.trace->notes << " [" << b.language << "]";
   b.trace->notes << "\n";
  }
  if (reason) continue;
  b.covered.push_back({static_cast<size_t>(start), static_cast<size_t>(end), true});
  auto segment = studio::words_of_segment(s.pieces, start, end);
  if (segment.empty()) segment = studio::words_of_segment({{" " + s.text, start, end}}, start, end);
  if (b.kept) b.kept->insert(b.kept->end(), segment.begin(), segment.end());
  if (b.words) for (const auto &w : segment) b.words->push_back({static_cast<size_t>(std::max<int64_t>(0, w.start)), static_cast<size_t>(std::max<int64_t>(w.end, w.start + 1)), true});
  if (b.max_chars <= 0) {
   // The model's own segments, unchanged (one cue each).
   studio::LaidCue cue{s.text, start, end};
   for (const auto &w : segment) { cue.conf.push_back(w.p); cue.times.push_back(w.start); cue.times.push_back(w.end); }
   plain.push_back(cue);
   continue;
  }
  words.insert(words.end(), segment.begin(), segment.end());
 }
 emitCues(b, b.max_chars > 0 ? studio::layout_cues(words, b.max_chars, b.max_lines) : plain, window_end);
}

// One whisper_full result as segments.
std::vector<Segment> whisperSegments(whisper_context *ctx, int64_t origin, int64_t window_end) {
 std::vector<Segment> out;
 const int n = whisper_full_n_segments(ctx);
 const whisper_token eot = whisper_token_eot(ctx);
 for (int i = 0; i < n && !cancelled; ++i) {
  // Whisper timestamps are 10 ms ticks relative to this contiguous window.
  // The source sample origin is added exactly once.
  Segment s;
  s.start = std::max<long long>(origin, origin + whisper_full_get_segment_t0(ctx,i)*160);
  s.end = std::min<long long>(window_end, origin + whisper_full_get_segment_t1(ctx,i)*160);
  s.text = studio::collapse_repeats(studio::trim(whisper_full_get_segment_text(ctx,i)));
  for (int k = 0, tokens = whisper_full_n_tokens(ctx, i); k < tokens; ++k) {
   const auto data = whisper_full_get_token_data(ctx, i, k);
   if (data.id >= eot) continue;
   s.pieces.push_back({whisper_full_get_token_text(ctx, i, k), origin + data.t0 * 160, origin + data.t1 * 160, data.p});
  }
  out.push_back(std::move(s));
 }
 return out;
}

// One parakeet_full result as segments. Parakeet (TDT) predicts each token's frame and
// duration, so word timing comes from the model itself (10 ms ticks from the window start).
std::vector<Segment> parakeetSegments(parakeet_context *pk, int64_t origin, int64_t window_end) {
 std::vector<Segment> out;
 const int n = parakeet_full_n_segments(pk);
 char text[256];
 for (int i = 0; i < n && !cancelled; ++i) {
  Segment s;
  s.start = window_end; s.end = origin;
  for (int k = 0, tokens = parakeet_full_n_tokens(pk, i); k < tokens; ++k) {
   const auto data = parakeet_full_get_token_data(pk, i, k);
   const char *piece = parakeet_token_to_str(pk, data.id);
   if (!piece) continue;
   // Not "first": a word-start piece keeps its leading space, which marks the word boundary.
   parakeet_token_to_text(piece, false, text, sizeof(text));
   const long long t0 = std::clamp<long long>(origin + data.t0 * 160, origin, window_end);
   const long long t1 = std::clamp<long long>(origin + data.t1 * 160, t0, window_end);
   s.pieces.push_back({text, t0, t1, data.p});
   s.start = std::min(s.start, t0); s.end = std::max(s.end, t1);
  }
  if (s.pieces.empty()) continue;
  s.end = std::min<long long>(window_end, std::max(s.end, s.start + 1600));
  s.text = studio::collapse_repeats(studio::trim(parakeet_full_get_segment_text(pk, i)));
  out.push_back(std::move(s));
 }
 return out;
}

// Second pass with Parakeet: its window also covers words the main pass already wrote (the
// window has context around the gap). Whole words whose middle lies on written words are
// dropped, so only what was missed remains; so are words the model is unsure of (raised
// background, music), which measured as more wrong than right.
std::vector<Segment> newWordsOnly(const std::vector<Segment> &segments, const std::vector<studio::SpeechWindow> &written) {
 std::vector<Segment> out;
 for (const auto &s : segments) {
  Segment kept;
  kept.start = s.end; kept.end = s.start;
  for (size_t i = 0; i < s.pieces.size();) {
   size_t j = i + 1;
   while (j < s.pieces.size() && !(s.pieces[j].text.size() && s.pieces[j].text[0] == ' ')) ++j;
   const long long middle = (s.pieces[i].t0 + s.pieces[j - 1].t1) / 2;
   float sure = 1.f;
   for (size_t k = i; k < j; ++k) sure = std::min(sure, s.pieces[k].p);
   // A filler sound ("eh", "uh") heard only by the second pass is mostly a breath before a
   // sentence: kept only when the model is sure of it.
   std::string word;
   for (size_t k = i; k < j; ++k) for (char ch : s.pieces[k].text) if (std::isalpha(static_cast<unsigned char>(ch))) word += static_cast<char>(std::tolower(static_cast<unsigned char>(ch)));
   static const std::set<std::string> fillers = {"eh", "uh", "um", "umm", "uhm", "ah", "er", "erm", "hmm", "mm", "mmm"};
   const float needed = fillers.count(word) ? 0.8f : 0.5f;
   if (sure >= needed && studio::speech_coverage(written, middle - 1600, middle + 1600) <= 0.5) {
    for (size_t k = i; k < j; ++k) {
     kept.pieces.push_back(s.pieces[k]);
     kept.text += s.pieces[k].text;
     kept.start = std::min<long long>(kept.start, s.pieces[k].t0);
     kept.end = std::max<long long>(kept.end, s.pieces[k].t1);
    }
   }
   i = j;
  }
  if (kept.pieces.empty()) continue;
  kept.text = studio::collapse_repeats(studio::trim(kept.text));
  kept.end = std::max(kept.end, kept.start + 1600);
  if (!kept.text.empty()) out.push_back(std::move(kept));
 }
 return out;
}

bool abortRun(void *deadline) {
 return cancelled.load() || (deadline && Clock::now() >= *static_cast<Clock::time_point *>(deadline));
}

// Regions that sound like speech but produced no text in the main pass.
std::vector<studio::SpeechWindow> missed(const std::vector<studio::SpeechWindow> &loose, std::vector<studio::SpeechWindow> covered,
                                         const float *audio, float floor, size_t from) {
 std::sort(covered.begin(), covered.end(), [](auto &a, auto &c) { return a.start < c.start; });
 const size_t margin = 16000 / 4;
 std::vector<studio::SpeechWindow> out;
 size_t k = 0;
 for (auto r : loose) {
  if (r.end <= from) continue;
  r.start = std::max(r.start, from);
  size_t cursor = r.start;
  while (k < covered.size() && covered[k].end + margin <= r.start) ++k;
  for (size_t j = k; j < covered.size() && covered[j].start < r.end + margin && cursor < r.end; ++j) {
   const size_t cs = covered[j].start > margin ? covered[j].start - margin : 0;
   if (cs > cursor) out.push_back({cursor, std::min(cs, r.end), true});
   cursor = std::max(cursor, covered[j].end + margin);
  }
  if (cursor < r.end) out.push_back({cursor, r.end, true});
 }
 // Keep pieces long enough to hold a syllable and louder than the background.
 out.erase(std::remove_if(out.begin(), out.end(), [&](const studio::SpeechWindow &w) {
  return w.end - w.start < 1600 || studio::rms(audio, w.start, w.end) < floor * 2.0f; }), out.end());
 return out;
}

// Fixed 30 s windows (speech detection off): cut at a quiet point near the end.
std::vector<studio::SpeechWindow> fixedWindows(const float *pcm, size_t total) {
 std::vector<studio::SpeechWindow> out;
 size_t origin=0;
 while(origin<total) {
  size_t end=std::min(total,origin+size_t(29*16000));
  if(end<total) {
   const size_t cut=studio::quietest_point(pcm,end-5*16000,end);
   if(cut>origin+16000) end=cut;
  }
  out.push_back({origin,end,true});
  origin=end;
 }
 return out;
}
}
extern "C" JNIEXPORT void JNICALL Java_com_whisperstudio_NativeEngine_limitNext(JNIEnv *,jobject,jlong ms) {
 nextLimit=std::max<jlong>(0,ms);
}
extern "C" JNIEXPORT void JNICALL Java_com_whisperstudio_NativeEngine_recoverySource(JNIEnv *env,jobject,jstring path,jint fd,jint ordinal) {
 const char *value=env->GetStringUTFChars(path,nullptr);
 if (value) { sourcePcm=value; env->ReleaseStringUTFChars(path,value); }
 sourceFd=fd; sourceTrack=ordinal;
}
extern "C" JNIEXPORT void JNICALL Java_com_whisperstudio_NativeEngine_captureNext(JNIEnv *env, jobject, jstring path) {
 const char *value = env->GetStringUTFChars(path, nullptr);
 if (value) { nextTrace = value; env->ReleaseStringUTFChars(path, value); }
}
// Parakeet's encoder done elsewhere (studio-encoder.cmake): the app's NpuEncoder. Set for one run and
// called on that run's thread; null from Java means "not this time", and the CPU does the window.
extern bool (*studio_encoder)(const float *mel, int n_mel, int n_len, float *out, int n_frames, int n_joint);
namespace {
JavaVM *encoderVm = nullptr;
jobject encoderObject = nullptr;
jmethodID encoderMethod = nullptr;
constexpr int kEncoderMel = 3000, kEncoderFrames = 375; // a 30 s window
bool encodeInJava(const float *mel, int n_mel, int n_len, float *out, int n_frames, int n_joint) {
 JNIEnv *env = nullptr;
 if (n_mel != 128 || n_len > kEncoderMel || n_frames > kEncoderFrames || n_joint != 640) return false;
 if (encoderVm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) return false;
 std::vector<float> x(static_cast<size_t>(n_mel) * kEncoderMel, 0.f); // [mel][time], as the model takes it
 for (int t = 0; t < n_len; ++t) for (int k = 0; k < n_mel; ++k) x[static_cast<size_t>(k) * kEncoderMel + t] = mel[static_cast<size_t>(t) * n_mel + k];
 jfloatArray input = env->NewFloatArray(static_cast<jsize>(x.size()));
 if (!input) { env->ExceptionClear(); return false; }
 env->SetFloatArrayRegion(input, 0, static_cast<jsize>(x.size()), x.data());
 auto result = static_cast<jfloatArray>(env->CallObjectMethod(encoderObject, encoderMethod, input, static_cast<jint>(n_len)));
 bool ok = !env->ExceptionCheck();
 if (!ok) env->ExceptionClear();
 const jsize need = n_frames * n_joint;
 ok = ok && result && env->GetArrayLength(result) >= need;
 if (ok) env->GetFloatArrayRegion(result, 0, need, out);
 if (result) env->DeleteLocalRef(result);
 env->DeleteLocalRef(input);
 return ok;
}
}
#ifndef WS_HARNESS
extern "C" JNIEXPORT void JNICALL Java_com_whisperstudio_NativeEngine_encoder(JNIEnv *env,jobject,jobject encoder) {
 studio_encoder = nullptr;
 if (encoderObject) { env->DeleteGlobalRef(encoderObject); encoderObject = nullptr; }
 if (!encoder) return;
 env->GetJavaVM(&encoderVm);
 encoderMethod = env->GetMethodID(env->GetObjectClass(encoder), "encode", "([FI)[F");
 if (!encoderMethod) return;
 encoderObject = env->NewGlobalRef(encoder);
 studio_encoder = encodeInJava;
}
#endif
extern "C" JNIEXPORT void JNICALL Java_com_whisperstudio_NativeEngine_cancel(JNIEnv *,jobject) { cancelled=true; }
extern "C" JNIEXPORT void JNICALL Java_com_whisperstudio_NativeEngine_reset(JNIEnv *,jobject) { cancelled=false; }
// Measurement knobs (Quality lab builds of the harness override them; the app uses these):
// the speech padding around windows (0: as chosen by the level) and the longest window. 14 s
// windows (were 28): fewer wrong words in both rounds of the Quality lab (Nov 2026, 32
// recordings: mean WER 14.60 -> 14.13 % with the default settings, the same with the whisper
// settings; 10 s worse, 20 s like 14 s, 60 s worse).
#ifndef STUDIO_PAD_MS
#define STUDIO_PAD_MS 0
#endif
#ifndef STUDIO_WINDOW_MAX_S
#define STUDIO_WINDOW_MAX_S 14
#endif
// With the encoder on the NPU a window costs the same whatever its length (it is always 30 s
// inside), so longer windows mean fewer of them: in fast mode only, because they cost a
// little accuracy, whispers first (VALIDATION.md, 2.37.0).
#ifndef STUDIO_WINDOW_NPU_S
#define STUDIO_WINDOW_NPU_S 20
#endif

extern "C" JNIEXPORT void JNICALL Java_com_whisperstudio_NativeEngine_transcribe(JNIEnv *env,jobject,jstring model,jstring pcm,jstring vad_model,jboolean gpu,jboolean vad,jint sensitivity,jint enhance,jint quality,jstring language,jint threads,jint max_chars,jint max_lines,jboolean snap,jboolean second_pass,jlong resume_ms,jboolean translate,jstring prompt,jstring allowed_languages,jlongArray ranges,jobject cb) {
 const char *m=env->GetStringUTFChars(model,nullptr), *p=env->GetStringUTFChars(pcm,nullptr), *lang=env->GetStringUTFChars(language,nullptr);
 const char *vad_path = env->GetStringUTFChars(vad_model, nullptr);
 const char *prompt_text = env->GetStringUTFChars(prompt, nullptr);
 const char *allowed_text = env->GetStringUTFChars(allowed_languages, nullptr);
 whisper_context *ctx=nullptr;
 parakeet_context *pk=nullptr;
 try {
  const auto timeLimit=std::exchange(nextLimit,0);
  auto runDeadline=Clock::now()+std::chrono::milliseconds(timeLimit);
  const auto rawPath = std::exchange(sourcePcm, {});
  const auto traceStart = Clock::now();
  [[maybe_unused]] const int fd=std::exchange(sourceFd,-1), ordinal=std::exchange(sourceTrack,-1);
  DiagnosticTrace trace(std::exchange(nextTrace, {}));
  Mapping audio(p); const size_t total=audio.bytes/sizeof(float);
  jclass cls=env->GetObjectClass(cb);
  const jmethodID progressMethod=env->GetMethodID(cls,"onProgress","(ILjava/lang/String;)V");
  const jmethodID notice=env->GetMethodID(cls,"onNotice","(I)V");
  Bridge b{};
  b.env=env; b.callback=cb; b.segment=env->GetMethodID(cls,"onSegment","(JJ[B[B[ILjava/lang/String;)V");
  b.trace=&trace; b.audio=audio.data; b.snap=snap; b.max_chars=max_chars; b.max_lines=std::clamp<int>(max_lines,1,2);
  // Full track: the first reading and its passes are the first half of the bar, the comparison the second.
  bool firstHalf = false;
  auto status=[&](int progress,const std::string &text) { if (firstHalf) progress = progress / 2; auto s=env->NewStringUTF(text.c_str()); env->CallVoidMethod(cb,progressMethod,progress,s); env->DeleteLocalRef(s); if(env->ExceptionCheck()) cancelled=true; };
  // Library logging is formatted even though Android discards stderr.
  whisper_log_set([](enum ggml_log_level, const char *, void *) {}, nullptr);
  // 0 = automatic: fast cores currently available to this process (changes
  // when Android moves the app between foreground and background).
  auto threadCount=[&]() { return threads > 0 ? std::clamp<int>(threads,1,8) : studio::fast_cores(); };
  const int level=std::clamp<int>(quality,0,2); // 0 fast, 1 balanced, 2 accurate
  // Audio preparation flags (studio::Enhance*); ForceSpeech marks a stretch the user chose
  // by hand because speech there was missed: it is decoded as carefully as possible and
  // low-confidence speech is kept.
  constexpr int ForceSpeech = 8;
  // KeepAll: nothing is skipped. The speech map still places window edges on pauses and the
  // cues are timed by it and by loudness, but the stretches between speech are transcribed too.
  constexpr int KeepAll = 16;
  // GapFill (Parakeet): after the passes, speech with no words near it is read again on its
  // own and what is heard there goes to onGap (suggestions), never straight into the cues.
  constexpr int GapFill = 32;
  // ReportHoles: after the passes, the stretches that still have speech but no words go to
  // onHole with how sure Silero is of them: the app lists them for the user to listen to
  // ("كلام ممكن ضايع"); nothing is written there unless the user asks.
  constexpr int ReportHoles = 64;
  // StrongBoost (with the whisper boost): the old strong boost. Boost lab, Nov 2026: stronger
  // on whispers under music (18.5 against 22 % WER), but it lifts the music and the other
  // voice into every gap of loud speech (two film diagnoses: 7 -> 2 and 6 -> 0 words); the
  // smart boost keeps loud speech whole and is the default.
  constexpr int StrongBoost = 128;
  const int flags = (enhance & studio::EnhanceMask) | ((enhance & StrongBoost) ? studio::EnhanceStrong : 0);
  const bool forced = (enhance & ForceSpeech) != 0;
  const bool keepAll = (enhance & KeepAll) != 0;
  const size_t from = resume_ms > 0 ? static_cast<size_t>(resume_ms) * 16 : 0;
  // Refinement: only these source ranges (ms pairs) are transcribed, e.g. one
  // cue re-run with a larger model. No speech map or second pass is needed.
  std::vector<studio::SpeechWindow> only;
  if (ranges && env->GetArrayLength(ranges) >= 2) {
   std::vector<jlong> values(static_cast<size_t>(env->GetArrayLength(ranges)));
   env->GetLongArrayRegion(ranges, 0, static_cast<jsize>(values.size()), values.data());
   for (size_t i = 0; i + 1 < values.size(); i += 2) {
    const size_t a = static_cast<size_t>(std::max<jlong>(0, values[i])) * 16, z = std::min(total, static_cast<size_t>(std::max<jlong>(0, values[i + 1])) * 16);
    if (z > a + 1600) only.push_back({a, z, true});
   }
   only = studio::merge_ranges(only, 16000 / 2);
  }
  if (ranges && only.empty()) throw std::runtime_error("Selected range is outside the audio");
  const bool partial = !only.empty();
  const bool deepRecovery = (enhance & 512) != 0;
  const bool adaptive = (enhance & 256) != 0;
  const int budgetSeconds = std::clamp((enhance >> 12) & 255, 0, 180);
  std::vector<float> probabilities;

  // 1) Speech map of the whole file (Silero), before the model is loaded so
  //    only one large allocation is resident at a time.
  const int sensitivity_index = std::clamp<int>((flags & studio::EnhanceBoost) ? std::max<int>(sensitivity, 2) : sensitivity, 0, 3);
  std::vector<studio::SpeechWindow> tight, padded, loose;
  bool haveSpeechMap=false;
  if (vad && !partial) {
   studio::VadModel detector(nullptr, whisper_vad_free);
   try { detector = studio::load_vad(vad_path, 1); } catch (const std::exception &) {}
   if (detector) {
    status(0, "كشف الكلام · Silero");
    auto map = studio::map_speech(detector.get(), audio.data, total, sensitivity_index, cancelled,
      [&](int percent) { status(percent * 5 / 100, "كشف الكلام · " + std::to_string(percent) + "%"); });
    if (map) { probabilities = std::move(map->probabilities); tight = std::move(map->tight); padded = std::move(map->padded); loose = std::move(map->loose); haveSpeechMap = true; }
   }
  }
  if(cancelled) throw std::runtime_error("Cancelled");
  if(trace.active()) trace.notes << "تجهيز المقطع · " << std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now()-traceStart).count() << " ms\n";
  std::vector<float> noise;
  // Loudness above the background: a timing fallback (cues where the speech map found nothing,
  // fixed windows, a picked stretch), and in the second pass a voice the speech model rejected.
  std::vector<studio::SpeechWindow> loud, maybe;
  const auto hybrid = adaptive && !partial ? studio::hybrid_activity(audio.data, total, probabilities, cancelled) : std::vector<studio::SpeechWindow>{};
  if (haveSpeechMap) {
   b.floor = studio::noise_floor(audio.data, total, padded);
   b.tight = &tight;
   // High sensitivity (or the whisper boost): anything clearly louder than the background is
   // "maybe speech" too, so the second pass also checks what the speech model rejected
   // (very high: closer to the background).
   // Keep the main decoder and the proven second pass on the original speech
   // map. Spectral evidence widens the independent, budgeted review only.
   maybe = loose;
   if (sensitivity_index >= 2) {
    const auto l = studio::loud_regions(audio.data, total, sensitivity_index >= 3 ? 2.f : 2.5f);
    maybe.insert(maybe.end(), l.begin(), l.end());
    maybe = studio::merge_ranges(std::move(maybe), 0);
   }
   b.loose = &maybe;
  } else {
   b.floor = partial ? studio::noise_floor(audio.data + only.front().start, only.front().end - only.front().start, {}, 10) : studio::noise_floor(audio.data, total, {}, 10);
  }
  if (partial) {
   for (const auto &r : only) for (auto w : studio::loud_regions(audio.data+r.start, r.end-r.start, 2.f)) {
    w.start += r.start; w.end += r.start; loud.push_back(w);
   }
  } else loud = studio::loud_regions(audio.data, total, 2.f);
  b.loud = &loud;
  // Nothing skipped: cues are timed by speech or loudness, whichever is there.
  if (keepAll && haveSpeechMap) { auto both = tight; both.insert(both.end(), loud.begin(), loud.end()); tight = studio::merge_ranges(std::move(both), 0); }
  // Noise print: from the pauses of the speech map, or (no map, e.g. a chosen stretch)
  // from the quietest frames of the whole file.
  if (flags & studio::EnhanceDenoise) noise = haveSpeechMap ? studio::noise_profile(audio.data, total, tight) : partial ? studio::quiet_noise_profile(audio.data + only.front().start, only.front().end - only.front().start) : studio::quiet_noise_profile(audio.data, total);

  // 2) Windows on the absolute source timeline.
  std::vector<studio::SpeechWindow> windows;
  // "multi": the language is identified for every window. Shorter windows,
  // cut at pauses, make each window more likely to hold a single language.
  const bool multi = std::string(lang) == "multi";
  const bool parakeetModel = std::string(m).find("parakeet") != std::string::npos;
  const bool ultraTrack = (enhance & 1024) && !partial && std::string(m).find("parakeet-ultra") != std::string::npos;
  firstHalf = ultraTrack;
  if (partial) {
   // Each requested range as one window (split at quiet points if long).
   for (const auto &r : only) {
    size_t origin = r.start;
    while (origin < r.end) {
     size_t end = std::min(r.end, origin + size_t(28 * 16000));
     if (end < r.end) { const size_t cut = studio::quietest_point(audio.data, end - 5 * 16000, end); if (cut > origin + 16000) end = cut; }
     windows.push_back({origin, end, true});
     origin = end;
    }
   }
  } else if (haveSpeechMap || (adaptive && vad)) {
   if (padded.empty()) padded.insert(padded.end(), hybrid.begin(), hybrid.end());
   padded = studio::merge_ranges(std::move(padded), 0);
   const int pkWindow = parakeetModel && studio_encoder && level == 0 ? STUDIO_WINDOW_NPU_S : STUDIO_WINDOW_MAX_S;
   const size_t pad = STUDIO_PAD_MS > 0 ? size_t(STUDIO_PAD_MS) * 16 : (level == 2 ? 6 : 3) * 16000 / 10;   // 600 / 300 ms around speech
   windows = multi && !parakeetModel ? studio::pack_windows(audio.data, total, padded, pad, 16000, 14 * 16000)
                   : studio::pack_windows(audio.data, total, padded, pad, 3 * 16000, size_t(pkWindow) * 16000);
  } else if (vad) {
   // No Silero: energy gate per fixed window.
   const float thresholds[]={0.012f,0.004f,0.0005f,0.0003f};
   for (const auto &w : fixedWindows(audio.data, total)) {
    const auto e = studio::find_speech_window(audio.data + w.start, w.end - w.start, thresholds[sensitivity_index]);
    if (e.has_voice) windows.push_back({w.start + e.start, w.start + e.end, true});
   }
  } else {
   windows = fixedWindows(audio.data, total);
  }
  // Nothing skipped: the stretches between speech windows become windows too (cut at quiet
  // points, at most 28 s); a stretch with nothing above the background is left out.
  if (keepAll && haveSpeechMap && !partial) {
   std::vector<studio::SpeechWindow> all;
   size_t cursor = 0;
   auto fill = [&](size_t a, size_t z) {
    while (a + 8000 <= z) {
     size_t end = std::min(z, a + size_t(28 * 16000));
     if (end < z) { const size_t cut = studio::quietest_point(audio.data, end - 5 * 16000, end); if (cut > a + 16000) end = cut; }
     if (studio::speech_coverage(loud, static_cast<long long>(a), static_cast<long long>(end)) > 0.0) all.push_back({a, end, true});
     a = end;
    }
   };
   for (const auto &w : windows) { if (w.start > cursor) fill(cursor, w.start); all.push_back(w); cursor = std::max(cursor, w.end); }
   fill(cursor, total);
   windows = std::move(all);
  }
  // Continue an interrupted run: skip what is already transcribed. The cut is the
  // last saved cue's end, which is a pause, so no word is split.
  bool nothingLeft = false;
  if (from > 0) {
   std::vector<studio::SpeechWindow> rest;
   for (auto w : windows) {
    if (w.end <= from) continue;
    w.start = std::max(w.start, from);
    if (w.end > w.start + 1600) rest.push_back(w);
   }
   nothingLeft = rest.empty();
   windows = std::move(rest);
  }
  if (ultraTrack && windows.empty() && from<total) {
   windows=studio::pack_windows(audio.data,total,{{from,total,true}},0,0,14*16000);
   nothingLeft=false;
  }
  if (adaptive && !partial && windows.empty() && !nothingLeft && !loud.empty()) {
   windows = studio::pack_windows(audio.data, total, loud, 4800, 16000, 14*16000);
  }
  if (adaptive && windows.empty() && loud.empty()) nothingLeft = true;
  if (windows.empty() && !nothingLeft) {
   status(100, "لم يُعثر على كلام في الملف");
   env->DeleteLocalRef(cls);
   throw std::runtime_error("No speech found. Raise the sensitivity or turn off silence skipping.");
  }
  size_t speechSamples=0; for (const auto &w : windows) speechSamples += w.end - w.start;
  const bool rescue = second_pass && haveSpeechMap && !partial;
  // Progress share of the main pass. The second pass gets a share that matches the
  // "maybe speech" outside the main windows, so the bar does not sit at 95%.
  int mainShare = 95;
  if (rescue) {
   size_t uncovered = 0;
   for (const auto &r : *b.loose) uncovered += (r.end - r.start) - std::min(r.end - r.start, static_cast<size_t>(studio::speech_coverage(windows, r.start, r.end) * (r.end - r.start)));
   const double expected = static_cast<double>(speechSamples) / std::max<double>(1.0, static_cast<double>(speechSamples + uncovered / 2 + speechSamples / 10));
   mainShare = std::clamp(static_cast<int>(90 * expected), 60, 88);
  }
  // Gap fill runs last (95-99%); the app asks for it only with a Parakeet model.
  // The full track compares whole readings instead; with it, gap fill runs only when the recovery
  // of short words was asked for too, and offers only what another reading heard as well.
  const bool gapFill = (enhance & GapFill) != 0 && (!ultraTrack || deepRecovery) && !partial && std::string(m).find("parakeet") != std::string::npos;
  if (gapFill && !rescue) mainShare = 88;

  std::string detectedLanguage;
  std::map<std::string, size_t> languageSamples; // speech per language, for the summary
  do { // skipped entirely when a resumed run has nothing left
  if (nothingLeft) break;
  // 3) Model. Parakeet (NVIDIA TDT) files run on their own engine: no language detection,
  // prompt or translation, and greedy decoding with word timing from the model itself.
  bool hasGpu=false;
  if (gpu && !parakeetModel) {
   for (size_t i = 0; i < ggml_backend_dev_count(); ++i) {
    if (ggml_backend_dev_type(ggml_backend_dev_get(i)) == GGML_BACKEND_DEVICE_TYPE_GPU) { hasGpu = true; break; }
   }
  }
  auto gpuFailed=[&]() { if (notice) { env->CallVoidMethod(cb, notice, 1); if (env->ExceptionCheck()) env->ExceptionClear(); } };
  auto cp=whisper_context_default_params(); cp.use_gpu=gpu&&hasGpu;
  // Flash attention is a large CPU win; on Vulkan it may fall back to CPU ops.
  cp.flash_attn=!cp.use_gpu;
  status(5,cp.use_gpu?"تحميل النموذج · Vulkan":"تحميل النموذج");
  if(cancelled) throw std::runtime_error("Cancelled");
  const auto modelStart=Clock::now();
  if (parakeetModel) {
   auto pp = parakeet_context_default_params();
   pp.use_gpu = false;
   parakeet_log_set([](enum ggml_log_level, const char *, void *) {}, nullptr);
   pk = parakeet_init_from_file_with_params(m, pp);
   if (!pk) throw std::runtime_error("Parakeet model could not be loaded. Check the file and available RAM.");
  } else {
   try { ctx=whisper_init_from_file_with_params(m,cp); }
   catch(const std::exception &) { if(!cp.use_gpu) throw; }
   if(!ctx && cp.use_gpu) { cp.use_gpu=false; cp.flash_attn=true; gpuFailed(); status(5,"Vulkan غير متاح · المعالج"); ctx=whisper_init_from_file_with_params(m,cp); }
   if(!ctx) throw std::runtime_error("Model could not be loaded. Check GGML format and available RAM.");
  }
  if(trace.active()) trace.notes << "تحميل النموذج · " << std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now()-modelStart).count() << " ms\n";
  if (timeLimit) runDeadline = Clock::now() + std::chrono::milliseconds(timeLimit); // loading is not counted
  // Where each written word is (Parakeet): the second pass and gap fill look between words.
  // A Parakeet window comes back as one segment, so its span says nothing about gaps inside.
  std::vector<studio::SpeechWindow> wordSpans;
  const jmethodID gapMethod = gapFill && pk ? env->GetMethodID(cls, "onGap", "(JJ[B[B[ILjava/lang/String;)V") : nullptr;
  if (gapFill && pk && !gapMethod && env->ExceptionCheck()) env->ExceptionClear();
  if (pk) b.words = &wordSpans;
  std::vector<studio::Word> firstReading;
  if (pk && ultraTrack) b.kept = &firstReading;
  struct Offer { long long start, end; std::string text; std::vector<float> conf; std::vector<int64_t> times; };
  std::vector<Offer> offers; // full track: what gap fill heard, until the readings are compared
  const jmethodID holeMethod = (enhance & ReportHoles) && !partial ? env->GetMethodID(cls, "onHole", "(JJI)V") : nullptr;
  if ((enhance & ReportHoles) && !partial && !holeMethod && env->ExceptionCheck()) env->ExceptionClear();
  const bool auto_language = std::string(lang) == "auto" || multi;
  // Parakeet picks the language itself: a fixed choice is only a label for the cues.
  const char *selected_language = pk ? nullptr : whisper_is_multilingual(ctx) ? (auto_language ? nullptr : lang) : "en";
  if (selected_language) b.language = selected_language;
  // Optional set of languages the video may contain (e.g. "ar,en"): detection
  // picks the most likely of these, so a dialect is not mistaken for another language.
  std::vector<int> allowed;
  {
   std::string list = allowed_text ? allowed_text : "", item;
   for (size_t i = 0; i <= list.size(); ++i) {
    if (i == list.size() || list[i] == ',') { const int id = item.empty() || pk ? -1 : whisper_lang_id(item.c_str()); if (id >= 0) allowed.push_back(id); item.clear(); }
    else if (list[i] != ' ') item += list[i];
   }
  }
  std::vector<float> probs(static_cast<size_t>(whisper_lang_max_id()) + 1);
  // Identifies the language of one window, restricted to `allowed` when set.
  auto identify=[&](const float *input, int count, int n_threads) -> const char * {
   if (whisper_pcm_to_mel(ctx, input, count, n_threads) != 0) return nullptr;
   const int best = whisper_lang_auto_detect(ctx, 0, n_threads, probs.data());
   if (best < 0) return nullptr;
   if (allowed.empty()) return whisper_lang_str(best);
   int pick = allowed.front();
   for (int id : allowed) if (probs[static_cast<size_t>(id)] > probs[static_cast<size_t>(pick)]) pick = id;
   return whisper_lang_str(multi && probs[pick] + 0.05f < probs[best] ? best : pick);
  };
  std::string locked;
  const std::string promptString = prompt_text ? studio::trim(prompt_text) : std::string();

  // One window through Whisper; `rescue` raises quiet audio harder and is
  // more willing to accept low-confidence speech.
  auto run=[&](size_t start, size_t stop, int percent, bool second) {
   const int n_threads = threadCount();
   status(percent, std::string(second ? "مرور ثانٍ · الأصوات الخافتة " + b.rescueLabel : "التفريغ") + (pk ? studio_encoder ? " · Parakeet · NPU" : " · Parakeet" : "") + (cp.use_gpu && !pk ? " · Vulkan" : " · " + std::to_string(n_threads) + " أنوية"));
   // Whisper ignores input shorter than 1 s; pad short utterances with silence
   // at the END so the window origin (and timestamps) stay exact.
   const size_t minimum = 16000 * 12 / 10;
   std::vector<float> buffer;
   const float *input = audio.data + start;
   int sample_count = static_cast<int>(stop - start);
   // The second pass always raises quiet sound (and keeps the noise filter if chosen).
   const int chain = second ? (flags | studio::EnhanceOn | studio::EnhanceBoost) : flags;
   if (chain != studio::EnhanceNone || stop - start < minimum) {
    buffer.assign(input, input + (stop - start));
    studio::enhance(buffer, chain, noise);
    if (buffer.size() < minimum) buffer.resize(minimum, 0.f);
    input = buffer.data();
    sample_count = static_cast<int>(buffer.size());
   }
   trace.input(input, sample_count, start);
   if (pk) {
    auto pp = parakeet_full_default_params(PARAKEET_SAMPLING_GREEDY);
    pp.n_threads = n_threads; pp.no_context = true;
    pp.abort_callback = abortRun; pp.abort_callback_user_data = timeLimit ? &runDeadline : nullptr;
    const int result = parakeet_full(pk, pp, input, sample_count);
    if (timeLimit && Clock::now()>=runDeadline) return;
    if (result != 0 && !cancelled) throw std::runtime_error("Parakeet inference failed");
    if (cancelled) return;
    auto segments = parakeetSegments(pk, static_cast<int64_t>(start), static_cast<int64_t>(stop));
    if (second) segments = newWordsOnly(segments, b.mainCovered);
    // A lone short word ("oh", "you") is what the model writes when there is nothing to read.
    if (b.lookingHard) segments.erase(std::remove_if(segments.begin(), segments.end(), [](const Segment &s) { return s.text.find(' ') == std::string::npos; }), segments.end());
    if (!segments.empty() && !b.language.empty()) languageSamples[b.language] += stop - start;
    layoutAndEmit(b, segments, static_cast<int64_t>(stop));
    return;
   }
   // Language for this window: fixed, locked after the first detection, or
   // (multi / restricted auto) identified here.
   if (!selected_language) b.language.clear();
   const char *window_language = selected_language;
   if (!window_language && whisper_is_multilingual(ctx) && (multi || !allowed.empty())) {
    window_language = identify(input, sample_count, n_threads);
    if (trace.active() && window_language) trace.notes << "احتمال اللغة " << window_language << " · " << probs[whisper_lang_id(window_language)] << "\n";
    if (window_language && stop-start >= 24000 && probs[whisper_lang_id(window_language)] >= 0.55f) b.language = window_language;
   }
   // A hand-picked stretch is short: it gets the most careful decode (beam 5, fallback).
   const bool careful = (level==2 || forced) && !second;
   auto params=whisper_full_default_params(careful?WHISPER_SAMPLING_BEAM_SEARCH:WHISPER_SAMPLING_GREEDY);
   params.n_threads=n_threads; params.no_context=true;
   // Only the user's terms are used as a prompt: previous-window text is never
   // carried over (that is what makes Whisper repeat itself).
   params.n_max_text_ctx = promptString.empty() ? 0 : 224;
   params.initial_prompt = promptString.empty() ? nullptr : promptString.c_str();
   params.offset_ms=0; params.duration_ms=0; // the source sample offset is added in collect()
   // The second pass is a quick look at quiet sounds: one greedy decode, no beam.
   params.beam_search.beam_size = careful ? 5 : 1;
   params.greedy.best_of = forced ? 5 : (level==0 || second ? 1 : (level==1 ? 2 : 5));
   params.language = window_language;
   params.detect_language = false;
   params.translate = translate;
   params.token_timestamps = max_chars > 0;
   // Fast mode shortens the encoder for short windows once the language is known; so do
   // the second pass and refinement, whose windows are mostly a few seconds long (a 3 s
   // cue no longer costs a full 30 s encoder pass of a large model).
   // A hand-picked stretch keeps the full window: no risk of a repeated sentence.
   if (!forced && (level==0 || second || partial) && window_language) {
    // Refinement keeps more room after the speech (3 s, at least 8 s in all): with a very
    // tight window a large model sometimes repeats the sentence to fill it.
    params.audio_ctx = partial ? studio::fast_audio_context(static_cast<size_t>(sample_count), whisper_n_audio_ctx(ctx), 150, 400)
                               : studio::fast_audio_context(static_cast<size_t>(sample_count), whisper_n_audio_ctx(ctx));
   }
   params.print_progress=false; params.print_realtime=false; params.print_timestamps=false; params.print_special=false;
   params.suppress_nst=true;
   // Quiet speech has a high "no speech" probability; trust it less when the
   // user asked for whispers or on the rescue pass.
   params.no_speech_thold = forced ? 0.95f : (second || (flags & studio::EnhanceBoost)) ? 0.85f : 0.6f;
   // Balanced and accurate re-decode a window only when it looks wrong
   // (repetitive or low confidence); fast decodes once.
   // Re-decoding at higher temperature on non-speech (music, noise) is what made the
   // end of a run crawl: the second pass decodes once and moves on.
   params.temperature_inc = forced ? 0.2f : (level==0 || second || partial) ? 0.0f : 0.2f;
   params.abort_callback=abortRun; params.abort_callback_user_data=timeLimit ? &runDeadline : nullptr;
   int result=-1;
   try { result=whisper_full(ctx,params,input,sample_count); }
   catch(const std::exception &) { if(!cp.use_gpu) throw; }
   if(timeLimit && Clock::now()>=runDeadline) return;
   if(result!=0 && !cancelled && cp.use_gpu) {
    // A failed GPU window is discarded before the CPU retry, so no cue is duplicated.
    whisper_free(ctx); ctx=nullptr; cp.use_gpu=false; cp.flash_attn=true;
    gpuFailed();
    status(percent,"Vulkan لا يعمل على هذا الجهاز · أُطفئ ونكمل على المعالج");
    ctx=whisper_init_from_file_with_params(m,cp);
    if(!ctx) throw std::runtime_error("CPU fallback could not load model");
    result=whisper_full(ctx,params,input,sample_count);
   }
   if(result!=0 && !cancelled) throw std::runtime_error("Whisper inference failed");
   if (cancelled) return;
   if (!window_language && whisper_full_n_segments(ctx) > 0) {
    const int detected = whisper_full_lang_id(ctx);
    if (detected >= 0 && detected <= whisper_lang_max_id()) {
     b.language = whisper_lang_str(detected);
     // Single-language auto: lock after the first confident window, since
     // auto-detection costs an extra encoder pass on every window.
     if (!multi && stop - start >= 3 * 16000) { locked = b.language; selected_language = locked.c_str(); }
    }
   }
   if (whisper_full_n_segments(ctx) > 0 && !b.language.empty()) languageSamples[b.language] += stop - start;
   layoutAndEmit(b, whisperSegments(ctx, static_cast<int64_t>(start), static_cast<int64_t>(stop)), static_cast<int64_t>(stop));
  };

  // 4) Main pass.
  const auto mainStart = Clock::now();
  size_t done=0;
  for (const auto &range : windows) {
   if (cancelled || (timeLimit && Clock::now()>=runDeadline)) break;
   run(range.start, range.end, 5 + static_cast<int>(done * mainShare / std::max<size_t>(1, speechSamples)), false);
   done += range.end - range.start;
  }

  if(trace.active()) trace.notes << "التفريغ · " << std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now()-mainStart).count() << " ms\n";
  // 5) Second pass: sounds that look like speech but produced no text.
  if (rescue && !cancelled) {
   const auto gaps = missed(*b.loose, pk ? wordSpans : b.covered, audio.data, b.floor, from);
   auto rescueWindows = studio::pack_windows(audio.data, total, gaps, 16000 * 4 / 10, 16000, 20 * 16000);
   // Bounded: in a file full of music the "maybe speech" can be most of it. The
   // loudest candidates (relative to the background) are checked first.
   const size_t cap = std::max<size_t>(90 * 16000, speechSamples * 3 / 10);
   size_t rescueSamples = 0; for (const auto &w : rescueWindows) rescueSamples += w.end - w.start;
   if (rescueSamples > cap) {
    std::vector<std::pair<float, studio::SpeechWindow>> ranked;
    for (const auto &w : rescueWindows) ranked.push_back({studio::rms(audio.data, w.start, w.end), w});
    std::sort(ranked.begin(), ranked.end(), [](const auto &a, const auto &c) { return a.first > c.first; });
    rescueWindows.clear(); rescueSamples = 0;
    for (const auto &[_, w] : ranked) { if (rescueSamples >= cap) break; rescueWindows.push_back(w); rescueSamples += w.end - w.start; }
    std::sort(rescueWindows.begin(), rescueWindows.end(), [](const auto &a, const auto &c) { return a.start < c.start; });
   }
   const size_t rescueCount = rescueWindows.size(); size_t rescueIndex = 0;
   size_t rescued = 0;
   b.last_text.clear(); b.repeats = 0;
   b.mainCovered = studio::merge_ranges(pk ? wordSpans : b.covered, 0);
   b.rescue = true;
   for (const auto &w : rescueWindows) {
    if (cancelled) break;
    b.rescueLabel = std::to_string(++rescueIndex) + "/" + std::to_string(rescueCount);
    run(w.start, w.end, 5 + mainShare + static_cast<int>(rescued * (95 - mainShare) / std::max<size_t>(1, rescueSamples)), true);
    rescued += w.end - w.start;
   }
  }
  // 5b) The extra look (Parakeet). Silero does not hear a whisper or a quiet voice under film
  // music at all (posterior ~0.005 at any sensitivity), while the model reads it when handed the
  // stretch. So the stretches that still have no words are read too, the ones that move like
  // talk first (studio::voice_score), bounded by a quarter of the speech (at least a minute).
  // Only new words the model is sure of are kept, as in the second pass.
  // Not with the strong boost: it lifts them in the main pass already (four sets: nothing gained,
  // a few invented words).
  if (rescue && pk && !(flags & studio::EnhanceStrong) && !cancelled) {
   constexpr size_t margin = 4000, pad = 6400;
   auto read = wordSpans;
   for (auto &w : read) { w.start = w.start > margin ? w.start - margin : 0; w.end += margin; }
   read = studio::merge_ranges(std::move(read), 0);
   std::vector<std::pair<float, studio::SpeechWindow>> ranked;
   auto chunks = [&](size_t a, size_t z) {
    while (a + 9600 <= z && !cancelled) {
     size_t end = std::min(z, a + size_t(8 * 16000));
     if (end < z) { const size_t cut = studio::quietest_point(audio.data, end - 3 * 16000, end); if (cut > a + 16000) end = cut; }
     if (studio::rms(audio.data, a, end) > 0.0004f) {
      const float score = studio::voice_score(audio.data + a, end - a);
      if (score >= 0.10f) ranked.push_back({score, {a, end, true}}); // steady noise, wind, rain: below
     }
     a = end;
    }
   };
   size_t cursor = from;
   for (const auto &w : read) { if (w.start > cursor) chunks(cursor, std::min(w.start, total)); cursor = std::max(cursor, w.end); }
   chunks(cursor, total);
   std::sort(ranked.begin(), ranked.end(), [](const auto &a, const auto &c) { return a.first > c.first; });
   const size_t cap = std::max<size_t>(60 * 16000, speechSamples / 4);
   std::vector<studio::SpeechWindow> chosen; size_t planned = 0;
   for (const auto &[_, w] : ranked) { if (planned >= cap) break; chosen.push_back(w); planned += w.end - w.start; }
   std::sort(chosen.begin(), chosen.end(), [](const auto &a, const auto &c) { return a.start < c.start; });
   b.last_text.clear(); b.repeats = 0; b.rescue = b.lookingHard = true;
   b.mainCovered = studio::merge_ranges(wordSpans, 0);
   size_t index = 0;
   for (const auto &w : chosen) {
    if (cancelled) break;
    b.rescueLabel = "تحت الموسيقى " + std::to_string(++index) + "/" + std::to_string(chosen.size());
    run(w.start > pad ? w.start - pad : 0, std::min(total, w.end + pad), 95, true);
   }
   b.lookingHard = false;
  }
  // 6) Gap fill (Parakeet). Two things leave speech without words: in a window with two
  // languages the model tends to carry on in one and drop the words of the other, and a quiet
  // voice next to normal speech stays too faint for it. Stretches with no word near them are
  // read again on their own (half a second of context each side), where the model hears them
  // fresh: confident speech as it is first, then raised like the whisper boost; stretches that
  // only may be speech (or are just louder than the background) raised straight away. Only the
  // words inside each stretch are reported, to onGap; the cues above are not touched.
  // Speech with no written word near it: confident speech, maybe-speech and stretches louder
  // than the background, minus the written words; the likeliest voices first, bounded by
  // [cap], returned in time order.
  auto wordless = [&](const std::vector<studio::SpeechWindow> &written, size_t cap) {
   std::vector<studio::SpeechWindow> candidates = adaptive ? hybrid : loud;
   if (haveSpeechMap) {
    candidates.insert(candidates.end(), tight.begin(), tight.end());
    candidates.insert(candidates.end(), b.loose->begin(), b.loose->end());
   }
   auto holes = studio::wordless_speech(studio::merge_ranges(std::move(candidates), 0), written, deepRecovery ? 1280 : 2400, 3200, deepRecovery ? 3520 : 5600, from);
   holes.erase(std::remove_if(holes.begin(), holes.end(), [&](const studio::SpeechWindow &h) {
    return !adaptive && studio::rms(audio.data, h.start, h.end) < b.floor * 2.0f; }), holes.end());
   auto confidence = [&](const studio::SpeechWindow &h) {
    return haveSpeechMap ? 2 * studio::speech_coverage(tight, h.start, h.end) + studio::speech_coverage(*b.loose, h.start, h.end) : 0.0; };
   std::stable_sort(holes.begin(), holes.end(), [&](const auto &x, const auto &y) { return confidence(x) > confidence(y); });
   std::vector<studio::SpeechWindow> bounded;
   size_t planned = 0;
   for (const auto &h : holes) {
    for (size_t a = h.start; a < h.end && planned < cap;) {
     size_t len = std::min({h.end-a, cap-planned, size_t(8*16000)});
     if (len < 3200) break;
     bounded.push_back({a,a+len,true}); planned += len; a += len;
    }
    if (planned >= cap) break;
   }
   holes = std::move(bounded);
   std::sort(holes.begin(), holes.end(), [](const auto &x, const auto &y) { return x.start < y.start; });
   return holes;
  };
  std::vector<studio::SpeechWindow> heardGaps; // stretches where gap fill offered words
  if (gapMethod && !cancelled) {
   // Bounded like the second pass: at most a quarter of the speech (at least 60 s).
   const auto recoveryStart = Clock::now();
   const auto primaryMs = std::chrono::duration_cast<std::chrono::milliseconds>(recoveryStart-mainStart).count();
   const auto allowance = deepRecovery ? std::max<int64_t>(budgetSeconds*1000, primaryMs) : std::min<int64_t>(budgetSeconds*1000, std::max<int64_t>(350, primaryMs * (level == 2 ? 50 : 18) / 100));
   auto deadline = recoveryStart + std::chrono::milliseconds(allowance);
   size_t remaining = adaptive ? (total-from) * (level == 2 ? 45 : 25) / 100 : total;
   if (adaptive && total < 12*16000) remaining = std::min(total*2/3, size_t(4*16000));
   if (deepRecovery) remaining = std::max<size_t>(remaining, std::max<size_t>(16000*12, (total-from)*2));
   const size_t target = remaining > 16000 ? remaining-16000 : 0;
   std::unique_ptr<Mapping> original;
   if (!rawPath.empty() && rawPath != p) original=std::make_unique<Mapping>(rawPath.c_str());
   const auto holes = wordless(wordSpans, adaptive ? target : std::max<size_t>(60 * 16000, speechSamples / 4));
   const auto writtenForRecovery = studio::merge_ranges(wordSpans,0);
   // One reading of [h] with context; the words whose middle lies in the stretch.
   struct Heard { std::string text; std::vector<float> conf; std::vector<int64_t> times; long long first = -1, last = -1; float mean = 0; };
   auto hear = [&](const studio::SpeechWindow &h, int chain, int channel = -1) {
    Heard out;
    // Shift the boosted window so a second reading sees different word boundaries.
    const size_t pad = deepRecovery && chain != 0 ? 14400 : 8000;
    const size_t a = h.start > pad ? h.start - pad : 0, z = std::min(total, h.end + pad);
    const size_t cost = std::max<size_t>(z-a, 19200);
    if (adaptive && (cost > remaining || Clock::now() >= deadline)) return out;
    const float *base = original && original->bytes/4 >= z ? original->data : audio.data;
    std::vector<float> buffer;
    if (channel >= 0) {
#ifndef WS_HARNESS
     media::Progress progress; progress.cancelled=&cancelled;
     progress.timedOut=[&] { return adaptive && Clock::now()>=deadline; };
     if (!media::channel_clip(fd,ordinal,channel,a,z,progress,buffer)) return out;
#else
     return out;
#endif
    } else buffer.assign(base+a,base+z);
    if (adaptive) remaining -= cost;
    studio::enhance(buffer, chain, noise);
    if (buffer.size() < 16000 * 12 / 10) buffer.resize(16000 * 12 / 10, 0.f);
    auto pp = parakeet_full_default_params(PARAKEET_SAMPLING_GREEDY);
    pp.n_threads = threadCount(); pp.no_context = true;
    pp.abort_callback = abortRun; pp.abort_callback_user_data = timeLimit ? &runDeadline : nullptr;
    if (adaptive) pp.abort_callback_user_data = &deadline;
    if (parakeet_full(pk, pp, buffer.data(), static_cast<int>(buffer.size())) != 0 || cancelled) return out;
    for (const auto &s : parakeetSegments(pk, static_cast<int64_t>(a), static_cast<int64_t>(z))) {
     for (const auto &w : studio::words_of_segment(s.pieces, s.start, s.end)) {
      const long long middle = (w.start + w.end) / 2;
      if (middle < static_cast<long long>(h.start) - 1600 || middle > static_cast<long long>(h.end) + 1600) continue;
      const std::string word = studio::trim(w.text);
      // Unsure words are left out, as in the second pass (measured: more wrong than right).
      if (word.empty() || (!adaptive && w.p < 0.5f)) continue;
      if (adaptive && studio::speech_coverage(writtenForRecovery,middle-1600,middle+1600)>0.5) continue;
      if (!out.text.empty()) out.text += ' ';
      out.text += word; out.conf.push_back(w.p); out.times.push_back(w.start); out.times.push_back(w.end);
      if (out.first < 0) out.first = w.start;
      out.last = std::max<long long>(out.last, w.end);
     }
    }
    for (float p : out.conf) out.mean += p / static_cast<float>(out.conf.size());
    return out;
   };
   const int raised = flags | studio::EnhanceOn | studio::EnhanceBoost;
   size_t index = 0;
   for (const auto &h : holes) {
    if (cancelled || (adaptive && (remaining < 19200 || Clock::now() >= deadline))) break;
    const int percent = 95 + static_cast<int>(4 * index / std::max<size_t>(1, holes.size()));
    ++index;
    status(percent, "سد الثغرات " + std::to_string(index) + "/" + std::to_string(holes.size()) + " · Parakeet");
    const bool speech = haveSpeechMap && studio::speech_coverage(tight, h.start, h.end) >= 0.5;
    Heard heard = hear(h, adaptive ? 0 : speech ? flags : raised);
    if (adaptive && !cancelled && (heard.text.empty() || level == 2 || (!speech && heard.mean < 0.55f))) {
     Heard enhanced = hear(h, studio::EnhanceOn | studio::EnhanceBoost);
     if (!enhanced.text.empty() && (heard.text.empty() || enhanced.text == heard.text || enhanced.mean > heard.mean + 0.12f)) heard = std::move(enhanced);
    }
    if (adaptive && level == 2 && heard.text.empty() && fd >= 0) {
     for (int ch=0; ch<2 && heard.text.empty() && !cancelled; ++ch) heard=hear(h,0,ch);
    }
    if (!adaptive && heard.text.empty() && speech && flags != raised && !cancelled) heard = hear(h, raised);
    // Raised background (wind, music) can come out as a few unsure words: kept only when the
    // model is reasonably sure of them; anything kept is still only a suggestion.
    if (heard.text.empty() || (!speech && heard.mean < 0.45f && (!adaptive || studio::speech_coverage(hybrid,h.start,h.end) < 0.6))) continue;
    if (ultraTrack) { offers.push_back({heard.first, std::max(heard.last, heard.first + 1), heard.text, heard.conf, heard.times}); continue; }
    emit(b, heard.first, std::max(heard.last, heard.first + 1), heard.text, heard.conf, heard.times, gapMethod);
    heardGaps.push_back(h);
   }
  }

  // 6b) Full track (Parakeet Ultra): two more readings, compared with the first word by word
  // (second_opinion.h). The first ("around") covers the whole track in plain windows with a second
  // of context on each side; it is left out only where every written word is sure and nothing that
  // could be a voice went without words. The second ("raised") reads the speech windows again with
  // quiet voices raised, in windows of its own, only where the first two differ.
  if (pk && ultraTrack && !cancelled) {
   firstHalf = false;
   // The raised reading's windows: measured with each setting's first reading (VALIDATION.md, 2.41.0).
   static const float gridSeconds = studio::tuned("WS_FT_GRID", 13.f), sureEnough = studio::tuned("WS_FT_SURE", 0.85f), dropBelow = studio::tuned("WS_FT_DROP", 0.5f);
   const float otherPad = studio::tuned("WS_FT_PAD", level == 2 ? 0.3f : 0.6f), otherGap = studio::tuned("WS_FT_GAP", 1.f), otherLength = studio::tuned("WS_FT_LEN", level == 2 ? 9.f : 20.f);
   b.kept = nullptr;
   const jmethodID rewrite = env->GetMethodID(cls, "onRewrite", "(JI)V");
   if (!rewrite && env->ExceptionCheck()) env->ExceptionClear();
   const auto byStart = [](const studio::Word &l, const studio::Word &r) { return l.start < r.start; };
   std::stable_sort(firstReading.begin(), firstReading.end(), byStart);
   std::vector<studio::SpeechWindow> activity = hybrid;
   activity.insert(activity.end(), loud.begin(), loud.end());
   if (haveSpeechMap) { activity.insert(activity.end(), tight.begin(), tight.end()); activity.insert(activity.end(), b.loose->begin(), b.loose->end()); }
   const auto silentSpeech = studio::wordless_speech(studio::merge_ranges(std::move(activity), 0), studio::merge_ranges(wordSpans, 0), 2400, 3200, 4800, from);
   auto wordsIn = [](const std::vector<studio::Word> &all, size_t a, size_t z) {
    std::vector<studio::Word> out;
    for (auto it = std::lower_bound(all.begin(), all.end(), static_cast<int64_t>(a) - 480000, [](const studio::Word &w, int64_t t) { return w.start < t; }); it != all.end() && it->start < static_cast<int64_t>(z); ++it) {
     const int64_t middle = (it->start + it->end) / 2;
     if (middle >= static_cast<int64_t>(a) && middle < static_cast<int64_t>(z)) out.push_back(*it);
    }
    return out;
   };
   // One plain reading of [a, z) with [context] around it; only words whose middle lies inside.
   auto read = [&](size_t a, size_t z, size_t context, int chain, std::vector<studio::Word> &into) {
    const size_t s = a > context ? a - context : 0, e = std::min(total, z + context);
    std::vector<float> buffer(audio.data + s, audio.data + e);
    studio::enhance(buffer, chain, noise);
    if (buffer.size() < 19200) buffer.resize(19200, 0.f);
    auto pp = parakeet_full_default_params(PARAKEET_SAMPLING_GREEDY);
    pp.n_threads = threadCount(); pp.no_context = true;
    pp.abort_callback = abortRun; pp.abort_callback_user_data = nullptr;
    if (parakeet_full(pk, pp, buffer.data(), static_cast<int>(buffer.size())) != 0 || cancelled) return;
    for (const auto &segment : parakeetSegments(pk, static_cast<int64_t>(s), static_cast<int64_t>(e)))
     for (const auto &w : studio::words_of_segment(segment.pieces, segment.start, segment.end)) {
      const int64_t middle = (w.start + w.end) / 2;
      if (middle >= static_cast<int64_t>(a) && middle < static_cast<int64_t>(z)) into.push_back(w);
     }
   };
   std::vector<studio::SpeechWindow> grid;
   for (size_t a = from; a < total;) {
    size_t z = std::min(total, a + size_t(gridSeconds * 16000));
    if (z < total) { z = studio::quietest_point(audio.data, z - 2 * 16000, z); if (total - z < 16000) z = total; }
    const auto written = wordsIn(firstReading, a, z);
    const bool unsure = std::any_of(written.begin(), written.end(), [](const studio::Word &w) { return w.p < sureEnough; });
    if (unsure || studio::speech_coverage(silentSpeech, static_cast<long long>(a), static_cast<long long>(z)) > 0) grid.push_back({a, z, true});
    a = z;
   }
   std::vector<studio::Word> around, raised;
   size_t step = 0;
   const std::string npu = studio_encoder ? " · NPU" : "";
   for (const auto &w : grid) {
    if (cancelled) break;
    ++step;
    status(50 + static_cast<int>(28 * step / grid.size()), "قراءة المسار كاملًا " + std::to_string(step) + "/" + std::to_string(grid.size()) + npu);
    read(w.start, w.end, 16000, flags, around);
   }
   std::stable_sort(around.begin(), around.end(), byStart);
   // Where the two readings differ, and where the second heard words outside the speech windows.
   std::vector<studio::SpeechWindow> again;
   if (!cancelled) {
    auto differs = [&](size_t a, size_t z) {
     const auto one = wordsIn(firstReading, a, z), two = wordsIn(around, a, z);
     if (one.size() != two.size()) return true;
     for (size_t i = 0; i < one.size(); ++i) if (studio::opinion_key(one[i].text) != studio::opinion_key(two[i].text)) return true;
     return false;
    };
    // Its own windows, split at pauses of a second: read in the same ones it repeats the first
    // reading's mistakes (half the gain).
    const auto others = otherPad > 0 && !padded.empty() ? studio::pack_windows(audio.data, total, padded, size_t(otherPad * 16000), size_t(otherGap * 16000), size_t(otherLength * 16000)) : windows;
    for (const auto &w : others) if (w.end > from && studio::speech_coverage(grid, static_cast<long long>(w.start), static_cast<long long>(w.end)) > 0 && differs(w.start, w.end)) again.push_back(w);
    const auto already = studio::merge_ranges(wordSpans, 0);
    std::vector<studio::SpeechWindow> outside;
    for (const auto &w : around) if (studio::speech_coverage(windows, w.start, std::max(w.end, w.start + 1)) < 0.5 && studio::speech_coverage(already, w.start, std::max(w.end, w.start + 1)) < 0.5)
     outside.push_back({static_cast<size_t>(std::max<int64_t>(0, w.start)), static_cast<size_t>(std::max(w.end, w.start + 1)), true});
    auto extra = studio::pack_windows(audio.data, total, studio::merge_ranges(std::move(outside), 0), 16000, 16000, 14 * 16000);
    again.insert(again.end(), extra.begin(), extra.end());
   }
   step = 0;
   for (const auto &w : again) {
    if (cancelled) break;
    ++step;
    status(78 + static_cast<int>(20 * step / again.size()), "مقارنة القراءات " + std::to_string(step) + "/" + std::to_string(again.size()) + npu);
    read(w.start, w.end, 0, flags | studio::EnhanceOn | studio::EnhanceBoost, raised);
   }
   if (!cancelled) {
    std::stable_sort(raised.begin(), raised.end(), byStart);
    const auto opinion = studio::compare_readings(firstReading, around, raised, {0.6f, 0.8f, 0.8f, dropBelow});
    const int touched = opinion.added + opinion.changed + opinion.dropped;
    if(trace.active()) trace.notes << "المسار كامل · أضيف " << opinion.added << " · صُحح " << opinion.changed << " · حُذف " << opinion.dropped << "\n";
    if (rewrite && touched > 0 && !opinion.words.empty()) {
     env->CallVoidMethod(cb, rewrite, static_cast<jlong>(from * 1000 / 16000), static_cast<jint>(touched));
     if (env->ExceptionCheck()) cancelled = true;
     const auto &all = opinion.words;
     for (size_t i = 0; i < all.size() && !cancelled;) {
      size_t j = i + 1;
      while (j < all.size() && all[j].start - all[j - 1].end <= 24000 && !(j - i >= 60 && all[j - 1].sentence_end) && !(max_chars <= 0 && all[j - 1].segment_end)) ++j;
      const std::vector<studio::Word> group(all.begin() + static_cast<std::ptrdiff_t>(i), all.begin() + static_cast<std::ptrdiff_t>(j));
      emitCues(b, studio::layout_cues(group, max_chars > 0 ? max_chars : 1000, b.max_lines), j < all.size() ? all[j].start - 1280 : static_cast<int64_t>(total));
      i = j;
     }
     wordSpans.clear();
     for (const auto &w : all) wordSpans.push_back({static_cast<size_t>(std::max<int64_t>(0, w.start)), static_cast<size_t>(std::max<int64_t>(w.end, w.start + 1)), true});
    }
    // Gap fill's words that nobody else heard are nearly always wrong (16 of 296 right): not offered.
    const auto written = studio::merge_ranges(wordSpans, 0);
    for (const auto &o : offers) {
     if (cancelled) break;
     if (studio::speech_coverage(written, o.start, o.end) > 0.5) continue;
     size_t same = 0, count = 0, at = 0;
     for (size_t i = 0; i <= o.text.size(); ++i) if (i == o.text.size() || o.text[i] == ' ') {
      const std::string key = studio::opinion_key(o.text.substr(at, i - at)); at = i + 1;
      if (key.empty()) continue;
      ++count;
      const int64_t t = 2 * count - 2 < o.times.size() ? o.times[2 * count - 2] : o.start;
      for (const auto *other : {&around, &raised}) if (std::any_of(other->begin(), other->end(), [&](const studio::Word &w) { return std::llabs(w.start - t) < 9600 && studio::opinion_key(w.text) == key; })) { ++same; break; }
     }
     if (!count || 2 * same < count) continue;
     emit(b, o.start, o.end, o.text, o.conf, o.times, gapMethod);
     heardGaps.push_back({static_cast<size_t>(o.start), static_cast<size_t>(o.end), true});
    }
    heardGaps = studio::merge_ranges(std::move(heardGaps), 0);
   }
  }

  // 7) Missing stretches for smart transcription: speech still without words after the passes
  // (and without a gap-fill offer), at most an eighth of the speech (at least 60 s).
  if (holeMethod && !cancelled) {
   for (const auto &h : wordless(pk ? wordSpans : b.covered, deepRecovery ? total : std::max<size_t>(60 * 16000, speechSamples / 8))) {
    if (studio::speech_coverage(heardGaps, static_cast<long long>(h.start), static_cast<long long>(h.end)) > 0.5) continue;
    // How sure Silero is that someone speaks there (0-100): sure speech counts twice.
    const double sure = haveSpeechMap ? (2 * studio::speech_coverage(tight, static_cast<long long>(h.start), static_cast<long long>(h.end))
                                         + studio::speech_coverage(*b.loose, static_cast<long long>(h.start), static_cast<long long>(h.end))) / 3 : 0.0;
    env->CallVoidMethod(cb, holeMethod, static_cast<jlong>(h.start * 1000 / 16000), static_cast<jlong>(h.end * 1000 / 16000), static_cast<jint>(std::lround(100 * sure)));
    if (env->ExceptionCheck()) { cancelled = true; break; }
   }
  }
  } while (false);
  if(!cancelled) {
   size_t all = 0; for (const auto &[_, n] : languageSamples) all += n;
   std::vector<std::pair<size_t, std::string>> shares;
   for (const auto &[code, n] : languageSamples) shares.push_back({n, code});
   std::sort(shares.rbegin(), shares.rend());
   for (const auto &[n, code] : shares) {
    if (!detectedLanguage.empty()) detectedLanguage += " · ";
    detectedLanguage += code + " " + std::to_string(all ? (n * 100 + all / 2) / all : 0) + "%";
   }
   status(100, detectedLanguage.empty() ? "اكتمل التفريغ" : "اكتمل التفريغ · " + detectedLanguage);
  }
  env->DeleteLocalRef(cls);
 } catch(const std::exception &e) {
  if(!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),e.what());
 }
 if(ctx) whisper_free(ctx);
 if(pk) parakeet_free(pk);
 env->ReleaseStringUTFChars(model,m); env->ReleaseStringUTFChars(pcm,p); env->ReleaseStringUTFChars(language,lang);
 env->ReleaseStringUTFChars(vad_model, vad_path);
 env->ReleaseStringUTFChars(prompt, prompt_text);
 env->ReleaseStringUTFChars(allowed_languages, allowed_text);
}

// Diagnosis of one stretch [from_ms, to_ms] (numbers only, no text): how sure Silero is that
// someone speaks there (at medium and at the highest sensitivity), how loud it is against the
// background, and how much of it is clearly louder than the background. Silero runs on the
// stretch with 30 s of context each side, so a long file is not mapped again.
// Returns {speech@medium, maybe@medium, speech@highest, maybe@highest, level dBFS,
//          background dBFS, louder-than-background share}, shares 0..1; null on failure.
extern "C" JNIEXPORT jfloatArray JNICALL Java_com_whisperstudio_NativeEngine_speechStats(JNIEnv *env, jobject, jstring pcm, jstring vad_model, jlong from_ms, jlong to_ms) {
 const char *p = env->GetStringUTFChars(pcm, nullptr), *vad_path = env->GetStringUTFChars(vad_model, nullptr);
 jfloatArray result = nullptr;
 try {
  Mapping audio(p);
  const size_t total = audio.bytes / sizeof(float);
  const size_t a = std::min(total, static_cast<size_t>(std::max<jlong>(0, from_ms)) * 16);
  const size_t z = std::min(total, std::max(a + 1600, static_cast<size_t>(std::max<jlong>(0, to_ms)) * 16));
  const size_t w0 = a > 30 * 16000 ? a - 30 * 16000 : 0, w1 = std::min(total, z + 30 * 16000);
  if (z <= a) throw std::runtime_error("Empty diagnostic range");
  float out[10] = {-1, -1, -1, -1, 0, 0, 0, -1, -1, 0};
  studio::VadModel detector(nullptr, whisper_vad_free);
  try { detector = studio::load_vad(vad_path, 1); } catch (const std::exception &) {}
  std::vector<studio::SpeechWindow> padded;
  if (detector) {
   const int levels[2] = {1, 3};
   for (int k = 0; k < 2; ++k) {
    auto map = studio::map_speech(detector.get(), audio.data + w0, w1 - w0, levels[k], cancelled, [](int) {});
    if (!map) continue;
    out[2 * k] = static_cast<float>(studio::speech_coverage(map->tight, static_cast<long long>(a - w0), static_cast<long long>(z - w0)));
    out[2 * k + 1] = static_cast<float>(studio::speech_coverage(map->loose, static_cast<long long>(a - w0), static_cast<long long>(z - w0)));
    if (k == 0) {
     padded = map->padded;
     size_t i=(a-w0)/512, end=std::min(map->probabilities.size(),(z-w0+511)/512);
     if(i<end) {
      double sum=0; float peak=0; const auto n=end-i;
      for(;i<end;++i) { sum+=map->probabilities[i]; peak=std::max(peak,map->probabilities[i]); }
      out[7]=sum/n; out[8]=peak;
     }
    }
   }
  }
  auto db = [](float v) { return 20.f * std::log10(std::max(v, 1e-7f)); };
  out[4] = db(studio::rms(audio.data, a, z));
  out[5] = db(studio::noise_floor(audio.data + w0, w1 - w0, padded, padded.empty() ? 10 : 30));
  const auto loud = studio::loud_regions(audio.data + w0, w1 - w0, 2.f);
  out[6] = static_cast<float>(studio::speech_coverage(loud, static_cast<long long>(a - w0), static_cast<long long>(z - w0)));
  auto activity=studio::hybrid_activity(audio.data+w0, w1-w0, {}, cancelled);
  out[9]=studio::speech_coverage(activity,a-w0,z-w0);
  result = env->NewFloatArray(10);
  env->SetFloatArrayRegion(result, 0, 10, out);
 } catch (const std::exception &) {
  result = nullptr;
 }
 env->ReleaseStringUTFChars(pcm, p);
 env->ReleaseStringUTFChars(vad_model, vad_path);
 return result;
}

// Segmentation shared by the optional recognizers. It uses the same Silero input and
// media clock as the GGML engine and reads only the mapped PCM plus model windows.
extern "C" JNIEXPORT jlongArray JNICALL Java_com_whisperstudio_NativeEngine_modelWindows(
    JNIEnv *env,jobject,jstring pcm,jstring vad_path,jint sensitivity,jlong resume,jint max_seconds,jlongArray ranges) {
 const char *path=env->GetStringUTFChars(pcm,nullptr);
 const char *vad=env->GetStringUTFChars(vad_path,nullptr);
 jlongArray result=nullptr;
 try {
  Mapping audio(path);
  const size_t total=audio.bytes/4, maximum=static_cast<size_t>(std::clamp<int>(max_seconds,3,20))*16000;
  const auto from=std::min(total,static_cast<size_t>(std::max<jlong>(resume,0))*16);
  std::vector<studio::SpeechWindow> windows;
  if(ranges) {
   std::vector<jlong> times(static_cast<size_t>(env->GetArrayLength(ranges)));
   env->GetLongArrayRegion(ranges,0,static_cast<jsize>(times.size()),times.data());
   for(size_t i=0;i+1<times.size();i+=2) {
    const auto a=std::min(total,static_cast<size_t>(std::max<jlong>(times[i],0))*16);
    const auto z=std::min(total,static_cast<size_t>(std::max<jlong>(times[i+1],0))*16);
    if(z>a+1600) windows.push_back({a,z,true});
   }
   if(windows.empty()) throw std::runtime_error("Selected range is outside the audio");
  } else if(*vad) {
   auto detector=studio::load_vad(vad,1);
   auto map=studio::map_speech(detector.get(),audio.data,total,sensitivity,cancelled,[](int){});
   if(map) {
    auto regions=studio::hybrid_activity(audio.data,total,map->probabilities,cancelled);
    regions.insert(regions.end(),map->padded.begin(),map->padded.end());
    windows=studio::pack_windows(audio.data,total,studio::merge_ranges(std::move(regions),0),3200,8000,maximum);
   } else windows.push_back({from,total,true});
  } else windows.push_back({from,total,true});
  if(cancelled) throw std::runtime_error("Cancelled");
  std::vector<jlong> values;
  for(const auto &window:windows) {
   for(size_t a=std::max(from,window.start); a+1600<window.end;) {
    auto z=std::min(a+maximum,window.end);
    if(z<window.end) z=std::max(a+maximum/2,studio::quietest_point(audio.data,z-16000,z));
    values.push_back(static_cast<jlong>(a/16));values.push_back(static_cast<jlong>(z/16));a=z;
   }
  }
  result=env->NewLongArray(static_cast<jsize>(values.size()));
  if(result && !values.empty()) env->SetLongArrayRegion(result,0,static_cast<jsize>(values.size()),values.data());
 } catch(const std::exception &e) {
  if(!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),e.what());
 }
 env->ReleaseStringUTFChars(pcm,path);env->ReleaseStringUTFChars(vad_path,vad);
 return result;
}

// Where somebody talks in these samples (first and last ms), or null when the voice network hears
// nobody: the times of a text whose model gives none.
extern "C" JNIEXPORT jlongArray JNICALL Java_com_whisperstudio_NativeEngine_voiceSpan(JNIEnv *env,jobject,jfloatArray data) {
 std::vector<float> samples(static_cast<size_t>(env->GetArrayLength(data)));
 env->GetFloatArrayRegion(data,0,static_cast<jsize>(samples.size()),samples.data());
 const studio::VoiceNet net(kVoiceNet,static_cast<size_t>(kVoiceNetEnd-kVoiceNet));
 const std::atomic<bool> keep{false};
 const auto voice=net.run(samples.data(),samples.size(),1,keep);
 long first=0,last=0;
 if(!studio::voice_span(voice,first,last)) return nullptr;
 const jlong span[2]={first,last};
 jlongArray result=env->NewLongArray(2);
 if(result) env->SetLongArrayRegion(result,0,2,span);
 return result;
}

extern "C" JNIEXPORT void JNICALL Java_com_whisperstudio_NativeEngine_prepareModelWindow(JNIEnv *env,jobject,jfloatArray data,jint flags) {
 if(!(flags&studio::EnhanceMask)) return;
 std::vector<float> samples(static_cast<size_t>(env->GetArrayLength(data)));
 env->GetFloatArrayRegion(data,0,static_cast<jsize>(samples.size()),samples.data());
 const auto profile=(flags&studio::EnhanceDenoise) ? studio::quiet_noise_profile(samples.data(),samples.size()) : std::vector<float>{};
 studio::enhance(samples,(flags&studio::EnhanceMask) | ((flags&128) ? studio::EnhanceStrong:0),profile);
 env->SetFloatArrayRegion(data,0,static_cast<jsize>(samples.size()),samples.data());
}
