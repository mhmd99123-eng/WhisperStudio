#include <jni.h>
#include "voice_activity.h"
#include "cue_split.h"
#include "cpu_cores.h"
#include <whisper.h>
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
#include <stdexcept>

namespace {
std::atomic<bool> cancelled{false};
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
struct Bridge {
 JNIEnv *env; jobject callback; jmethodID segment; jmethodID progress;
 int64_t origin = 0, end = 0;
 const std::vector<studio::SpeechWindow> *speech = nullptr; // tight speech ranges, absolute samples
 bool snap = false;
 int max_chars = 0;
 std::string last_text;
 long long last_end = -1;
};
void emitCue(Bridge &b, long long start, long long end, std::string text) {
 text = studio::collapse_repeats(studio::trim(text));
 if (end <= start || text.empty()) return;
 if (b.speech) {
  // Hallucination guard: text over silence or music that matches known
  // invented credits, or any cue with no detected speech under it at all.
  const double covered = studio::speech_coverage(*b.speech, start, end);
  if (covered <= 0.0) return;
  if (covered < 0.35 && studio::is_boilerplate(text)) return;
  // Whisper opens a cue early and closes it late across pauses; trim the cue
  // to the speech it actually covers (never past detected speech).
  if (b.snap) studio::snap_to_speech(*b.speech, start, end, 16000 * 3 / 10);
 }
 // Decoding loops repeat the previous line verbatim; keep one.
 if (text == b.last_text && start - b.last_end < 16000 * 2) return;
 b.last_text = text; b.last_end = end;
 // UTF-8 -> Java String: NewStringUTF is modified UTF-8 and corrupts emoji/non-BMP.
 jbyteArray bytes=b.env->NewByteArray(static_cast<jsize>(text.size()));
 b.env->SetByteArrayRegion(bytes,0,static_cast<jsize>(text.size()),reinterpret_cast<const jbyte *>(text.data()));
 b.env->CallVoidMethod(b.callback,b.segment,static_cast<jlong>(start*1000/16000),static_cast<jlong>(end*1000/16000),bytes);
 b.env->DeleteLocalRef(bytes);
 if (b.env->ExceptionCheck()) cancelled=true;
}
void emitSegments(whisper_context *ctx, int count, Bridge &b) {
 const int n = whisper_full_n_segments(ctx);
 const whisper_token eot = whisper_token_eot(ctx);
 for (int i = n-count; i < n && !cancelled; ++i) {
  // Whisper timestamps are 10ms ticks relative to this contiguous window.
  // Add the source sample origin ONCE, never pass a source offset into a sliced buffer.
  long long start = b.origin + whisper_full_get_segment_t0(ctx,i)*160;
  long long end = std::min<long long>(b.end, b.origin + whisper_full_get_segment_t1(ctx,i)*160);
  start = std::max<long long>(b.origin, start);
  if (end <= start) continue;
  const std::string text = whisper_full_get_segment_text(ctx,i);
  if (b.max_chars <= 0 || studio::utf8_length(studio::trim(text)) <= b.max_chars) { emitCue(b, start, end, text); continue; }
  // Long sentence: split into subtitle-sized lines at word boundaries, timed by tokens.
  std::vector<studio::Piece> pieces;
  for (int k = 0, tokens = whisper_full_n_tokens(ctx, i); k < tokens; ++k) {
   const auto data = whisper_full_get_token_data(ctx, i, k);
   if (data.id >= eot) continue;
   pieces.push_back({whisper_full_get_token_text(ctx, i, k), b.origin + data.t0 * 160, b.origin + data.t1 * 160});
  }
  for (const auto &line : studio::split_cue(pieces, start, end, b.max_chars)) {
   if (cancelled) return;
   emitCue(b, line.start, line.end, line.text);
  }
 }
}
bool abortRun(void *) { return cancelled.load(); }
void agc(std::vector<float> &x) {
 // 20ms sliding RMS (prefix sums), 12x maximum gain, fast attack/slow release.
 std::vector<double> sum(x.size()+1,0);
 for(size_t i=0;i<x.size();++i) sum[i+1]=sum[i]+double(x[i])*x[i];
 float gain=1;
 for(size_t i=0;i<x.size();++i) {
  size_t a=i>160?i-160:0, z=std::min(x.size(),i+161);
  float rms=std::sqrt((sum[z]-sum[a])/(z-a));
  float desired=rms<0.00005f?1.f:std::clamp(0.09f/rms,1.f,12.f);
  gain+=(desired-gain)*(desired<gain?0.02f:0.001f);
  // Hard limiter prevents clipping even on transient peaks.
  x[i]=std::clamp(x[i]*gain,-0.98f,0.98f);
 }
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
extern "C" JNIEXPORT void JNICALL Java_com_whisperstudio_NativeEngine_cancel(JNIEnv *,jobject) { cancelled=true; }
extern "C" JNIEXPORT void JNICALL Java_com_whisperstudio_NativeEngine_reset(JNIEnv *,jobject) { cancelled=false; }
extern "C" JNIEXPORT void JNICALL Java_com_whisperstudio_NativeEngine_transcribe(JNIEnv *env,jobject,jstring model,jstring pcm,jstring vad_model,jboolean gpu,jboolean vad,jint sensitivity,jboolean boost,jint quality,jstring language,jint threads,jint max_chars,jboolean snap,jlong resume_ms,jboolean translate,jstring prompt,jobject cb) {
 const char *m=env->GetStringUTFChars(model,nullptr), *p=env->GetStringUTFChars(pcm,nullptr), *lang=env->GetStringUTFChars(language,nullptr);
 const char *vad_path = env->GetStringUTFChars(vad_model, nullptr);
 const char *prompt_text = env->GetStringUTFChars(prompt, nullptr);
 whisper_context *ctx=nullptr;
 try {
  Mapping audio(p); const size_t total=audio.bytes/sizeof(float);
  jclass cls=env->GetObjectClass(cb);
  Bridge b{env,cb,env->GetMethodID(cls,"onSegment","(JJ[B)V"),env->GetMethodID(cls,"onProgress","(ILjava/lang/String;)V")};
  const jmethodID notice=env->GetMethodID(cls,"onNotice","(I)V");
  auto status=[&](int progress,const std::string &text) { auto s=env->NewStringUTF(text.c_str()); env->CallVoidMethod(cb,b.progress,progress,s); env->DeleteLocalRef(s); if(env->ExceptionCheck()) cancelled=true; };
  // Library logging is formatted even though Android discards stderr.
  whisper_log_set([](enum ggml_log_level, const char *, void *) {}, nullptr);
  // 0 = automatic: fast cores currently available to this process (changes
  // when Android moves the app between foreground and background).
  auto threadCount=[&]() { return threads > 0 ? std::clamp<int>(threads,1,8) : studio::fast_cores(); };
  const int level=std::clamp<int>(quality,0,2); // 0 fast, 1 balanced, 2 accurate

  // 1) Speech map of the whole file (Silero), before the model is loaded so
  //    only one large allocation is resident at a time.
  const int sensitivity_index = std::clamp<int>(sensitivity, 0, 2);
  std::vector<studio::SpeechWindow> tight, padded;
  bool haveSpeechMap=false;
  if (vad) {
   studio::VadModel detector(nullptr, whisper_vad_free);
   try { detector = studio::load_vad(vad_path, 2); } catch (const std::exception &) {}
   if (detector) {
    status(0, "كشف الكلام · Silero");
    auto map = studio::map_speech(detector.get(), audio.data, total, sensitivity_index, cancelled,
      [&](int percent) { status(percent * 5 / 100, "كشف الكلام · " + std::to_string(percent) + "%"); });
    if (map) { tight = std::move(map->tight); padded = std::move(map->padded); haveSpeechMap = true; }
   }
  }
  if(cancelled) throw std::runtime_error("Cancelled");

  // 2) Windows on the absolute source timeline.
  std::vector<studio::SpeechWindow> windows;
  if (haveSpeechMap) {
   const size_t pad = (level == 2 ? 6 : 3) * 16000 / 10;   // 600 / 300 ms around speech
   windows = studio::pack_windows(audio.data, total, padded, pad, 3 * 16000, 28 * 16000);
  } else if (vad) {
   // No Silero: energy gate per fixed window.
   const float thresholds[]={0.012f,0.004f,0.0005f};
   for (const auto &w : fixedWindows(audio.data, total)) {
    const auto e = studio::find_speech_window(audio.data + w.start, w.end - w.start, thresholds[sensitivity_index]);
    if (e.has_voice) windows.push_back({w.start + e.start, w.start + e.end, true});
   }
  } else {
   windows = fixedWindows(audio.data, total);
  }
  // Continue an interrupted run: skip what is already transcribed. The cut is the
  // last saved cue's end, which is a pause, so no word is split.
  bool nothingLeft = false;
  if (resume_ms > 0) {
   const size_t from = static_cast<size_t>(resume_ms) * 16;
   std::vector<studio::SpeechWindow> rest;
   for (auto w : windows) {
    if (w.end <= from) continue;
    w.start = std::max(w.start, from);
    if (w.end > w.start + 1600) rest.push_back(w);
   }
   nothingLeft = rest.empty();
   windows = std::move(rest);
  }
  if (windows.empty() && !nothingLeft) {
   status(100, "لم يُعثر على كلام في الملف");
   env->DeleteLocalRef(cls);
   throw std::runtime_error("No speech found. Lower the sensitivity or turn off silence skipping.");
  }
  size_t speechSamples=0; for (const auto &w : windows) speechSamples += w.end - w.start;

  std::string detectedLanguage;
  do { // skipped entirely when a resumed run has nothing left
  if (nothingLeft) break;
  // 3) Model.
  bool hasGpu=false;
  if (gpu) {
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
  try { ctx=whisper_init_from_file_with_params(m,cp); }
  catch(const std::exception &) { if(!cp.use_gpu) throw; }
  if(!ctx && cp.use_gpu) { cp.use_gpu=false; cp.flash_attn=true; gpuFailed(); status(5,"Vulkan غير متاح · المعالج"); ctx=whisper_init_from_file_with_params(m,cp); }
  if(!ctx) throw std::runtime_error("Model could not be loaded. Check GGML format and available RAM.");
  const bool auto_language = std::string(lang) == "auto";
  const char *selected_language = whisper_is_multilingual(ctx) ? (auto_language ? nullptr : lang) : "en";
  std::string locked;
  const std::string promptString = prompt_text ? studio::trim(prompt_text) : std::string();

  // 4) Transcribe each window.
  size_t done=0;
  for (const auto &range : windows) {
   if (cancelled) break;
   const size_t start = range.start, stop = range.end;
   const int percent = 5 + static_cast<int>(done * 95 / std::max<size_t>(1, speechSamples));
   const int n_threads = threadCount();
   status(percent, cp.use_gpu ? "التفريغ · Vulkan" : "التفريغ · " + std::to_string(n_threads) + " أنوية");
   // Whisper ignores input shorter than 1 s; pad short utterances with silence
   // at the END so the window origin (and timestamps) stay exact.
   const size_t minimum = 16000 * 12 / 10;
   std::vector<float> buffer;
   const float *input = audio.data + start;
   int sample_count = static_cast<int>(stop - start);
   if (boost || stop - start < minimum) {
    buffer.assign(input, input + (stop - start));
    if (boost) agc(buffer);
    if (buffer.size() < minimum) buffer.resize(minimum, 0.f);
    input = buffer.data();
    sample_count = static_cast<int>(buffer.size());
   }
   auto params=whisper_full_default_params(level==2?WHISPER_SAMPLING_BEAM_SEARCH:WHISPER_SAMPLING_GREEDY);
   params.n_threads=n_threads; params.no_context=true;
   // Only the user's terms are used as a prompt: previous-window text is never
   // carried over (that is what makes Whisper repeat itself).
   params.n_max_text_ctx = promptString.empty() ? 0 : 224;
   params.initial_prompt = promptString.empty() ? nullptr : promptString.c_str();
   params.offset_ms=0; params.duration_ms=0; // Bridge carries the exact source sample offset.
   params.beam_search.beam_size = level==2 ? 5 : 1;
   params.greedy.best_of = level==0 ? 1 : (level==1 ? 2 : 5);
   params.language = selected_language;
   params.detect_language = false;
   params.translate = translate;
   // Token timestamps time the lines that split_cue cuts from long sentences.
   // Whisper's own max_len counts bytes (Arabic letters are 2), so it is not used.
   params.token_timestamps = max_chars > 0;
   // Fast mode shortens the encoder for short windows once the language is known.
   if (level==0 && selected_language) {
    params.audio_ctx = studio::fast_audio_context(static_cast<size_t>(sample_count), whisper_n_audio_ctx(ctx));
   }
   params.print_progress=false; params.print_realtime=false; params.print_timestamps=false; params.print_special=false;
   params.suppress_nst=true;
   // Balanced and accurate re-decode a window only when it looks wrong
   // (repetitive or low confidence); fast decodes once.
   params.temperature_inc = level==0 ? 0.0f : 0.2f;
   params.abort_callback=abortRun; params.abort_callback_user_data=nullptr;
   b.origin=static_cast<int64_t>(start); b.end=static_cast<int64_t>(stop);
   b.speech = haveSpeechMap ? &tight : nullptr;
   b.snap = snap;
   b.max_chars = max_chars;
   int result=-1;
   try { result=whisper_full(ctx,params,input,sample_count); }
   catch(const std::exception &) { if(!cp.use_gpu) throw; }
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
   if (!cancelled) {
    const int segments = whisper_full_n_segments(ctx);
    if (!selected_language && segments > 0 && stop - start >= 3 * 16000) {
     const int detected = whisper_full_lang_id(ctx);
     if (detected >= 0 && detected <= whisper_lang_max_id()) {
      // Lock the language after the first confident window: auto-detection
      // costs an extra encoder pass on every window.
      locked = whisper_lang_str(detected);
      selected_language = locked.c_str();
      detectedLanguage = locked;
     }
    }
    emitSegments(ctx, segments, b);
   }
   done += stop - start;
  }
  } while (false);
  if(!cancelled) status(100, detectedLanguage.empty() ? "اكتمل التفريغ" : "اكتمل التفريغ · اللغة: " + detectedLanguage);
  env->DeleteLocalRef(cls);
 } catch(const std::exception &e) {
  if(!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),e.what());
 }
 if(ctx) whisper_free(ctx);
 env->ReleaseStringUTFChars(model,m); env->ReleaseStringUTFChars(pcm,p); env->ReleaseStringUTFChars(language,lang);
 env->ReleaseStringUTFChars(vad_model, vad_path);
 env->ReleaseStringUTFChars(prompt, prompt_text);
}
