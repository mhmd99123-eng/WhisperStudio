#include <jni.h>
#include "voice_activity.h"
#include <whisper.h>
#include <ggml-backend.h>
#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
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
 }
 ~Mapping() { if (data) munmap(data, bytes); if (fd >= 0) close(fd); }
};
struct Bridge {
 JNIEnv *env; jobject callback; jmethodID segment; jmethodID progress;
 int64_t origin = 0, end = 0; size_t total = 0;
};
void emitSegments(whisper_context *ctx, whisper_state *, int count, void *opaque) {
 auto &b = *static_cast<Bridge *>(opaque);
 const int n = whisper_full_n_segments(ctx);
 for (int i = n-count; i < n && !cancelled; ++i) {
  // Whisper timestamps are 10ms ticks relative to this contiguous window.
  // Add the source sample origin ONCE, never pass a source offset into a sliced buffer.
  int64_t start = b.origin + whisper_full_get_segment_t0(ctx,i)*160;
  int64_t end = std::min(b.end, b.origin + whisper_full_get_segment_t1(ctx,i)*160);
  start = std::max(b.origin, start);
  if (end <= start) continue;
  // UTF-8 -> Java String: NewStringUTF is modified UTF-8 and corrupts emoji/non-BMP.
  const char *txt=whisper_full_get_segment_text(ctx,i);
  jbyteArray bytes=b.env->NewByteArray(static_cast<jsize>(std::char_traits<char>::length(txt)));
  b.env->SetByteArrayRegion(bytes,0,b.env->GetArrayLength(bytes),reinterpret_cast<const jbyte *>(txt));
  b.env->CallVoidMethod(b.callback,b.segment,static_cast<jlong>(start*1000/16000),static_cast<jlong>(end*1000/16000),bytes);
  b.env->DeleteLocalRef(bytes);
  if (b.env->ExceptionCheck()) { cancelled=true; return; }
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
}
extern "C" JNIEXPORT void JNICALL Java_com_whisperstudio_NativeEngine_cancel(JNIEnv *,jobject) { cancelled=true; }
extern "C" JNIEXPORT void JNICALL Java_com_whisperstudio_NativeEngine_reset(JNIEnv *,jobject) { cancelled=false; }
extern "C" JNIEXPORT void JNICALL Java_com_whisperstudio_NativeEngine_transcribe(JNIEnv *env,jobject,jstring model,jstring pcm,jstring vad_model,jboolean gpu,jboolean vad,jint sensitivity,jboolean boost,jboolean accurate,jstring language,jobject cb) {
 const char *m=env->GetStringUTFChars(model,nullptr), *p=env->GetStringUTFChars(pcm,nullptr), *lang=env->GetStringUTFChars(language,nullptr);
 const char *vad_path = env->GetStringUTFChars(vad_model, nullptr);
 whisper_context *ctx=nullptr;
 try {
  Mapping audio(p); size_t total=audio.bytes/sizeof(float);
  jclass cls=env->GetObjectClass(cb);
  Bridge b{env,cb,env->GetMethodID(cls,"onSegment","(JJ[B)V"),env->GetMethodID(cls,"onProgress","(ILjava/lang/String;)V")};
  auto status=[&](int progress,const char *text) { auto s=env->NewStringUTF(text); env->CallVoidMethod(cb,b.progress,progress,s); env->DeleteLocalRef(s); if(env->ExceptionCheck()) cancelled=true; };
  bool hasGpu=false;
  if (gpu) {
   for (size_t i = 0; i < ggml_backend_dev_count(); ++i) {
    if (ggml_backend_dev_type(ggml_backend_dev_get(i)) == GGML_BACKEND_DEVICE_TYPE_GPU) {
     hasGpu = true;
     break;
    }
   }
  }
  auto cp=whisper_context_default_params(); cp.use_gpu=gpu&&hasGpu;
  status(0,cp.use_gpu?"Loading Vulkan model":"Loading model · CPU (6 threads)");
  if(cancelled) throw std::runtime_error("Cancelled");
  try { ctx=whisper_init_from_file_with_params(m,cp); }
  catch(const std::exception &) { if(!cp.use_gpu) throw; }
  if(!ctx && cp.use_gpu) { cp.use_gpu=false; status(0,"Vulkan unavailable · CPU fallback (6 threads)"); ctx=whisper_init_from_file_with_params(m,cp); }
  if(!ctx) throw std::runtime_error("Model could not be loaded. Check GGML format and available RAM.");
  const bool auto_language = std::string(lang) == "auto";
  const char *selected_language = whisper_is_multilingual(ctx) ? (auto_language ? nullptr : lang) : "en";
  const float thresholds[]={0.012f,0.004f,0.0005f};
  const int sensitivity_index = std::clamp<int>(sensitivity, 0, 2);
  const float threshold = thresholds[sensitivity_index];
  studio::VadModel detector(nullptr, whisper_vad_free);
  if (vad) {
   try { detector = studio::load_vad(vad_path); }
   catch (const std::exception &) { /* The RMS gate remains available. */ }
   status(0, detector ? "Silero · detecting speech" : "Energy gate · detecting audio");
  }
  // Non-overlapping contiguous windows; choose a quiet boundary in the last 5s.
  size_t origin=0;
  while(origin<total && !cancelled) {
   size_t end=std::min(total,origin+size_t(30*16000));
   if(end<total) {
    double best=1e100; size_t cut=end;
    for(size_t t=end-5*16000;t+320<=end;t+=320) {
     double energy=0; for(size_t k=0;k<320;++k) energy+=double(audio.data[t+k])*audio.data[t+k];
     if(energy<best) { best=energy; cut=t+160; }
    }
    if(best/320 < 0.0001) end=cut;
   }
   const size_t count = end - origin;
   std::vector<studio::SpeechWindow> ranges;
   if (!vad) {
    ranges.push_back({0, count, true});
   } else {
    const auto energy = studio::find_speech_window(audio.data + origin, count, threshold);
    if (energy.has_voice) {
     if (accurate) {
      // Preserve context and quiet speech in the quality preset.
      ranges.push_back({0, count, true});
     } else {
      std::optional<std::vector<studio::SpeechWindow>> detected;
      try { detected = studio::detect_speech(detector.get(), audio.data + origin, count, sensitivity_index); }
      catch (const std::exception &) { detector.reset(); }
      if (!detected || (detected->empty() && (boost || sensitivity_index == 2))) {
       ranges.push_back(energy);
      } else {
       ranges = std::move(*detected);
      }
     }
    }
   }
   if (ranges.empty()) status(static_cast<int>(end * 100 / total), "Skipping silence");
   for (const auto &range : ranges) {
    if (cancelled) break;
    const size_t start = origin + range.start;
    const size_t stop = origin + range.end;
    const int percent = static_cast<int>(start * 100 / total);
    status(percent, cp.use_gpu ? "Transcribing · Vulkan" : "Transcribing · CPU");
    const float *input = audio.data + start;
    const int sample_count = static_cast<int>(stop - start);
    std::vector<float> boosted;
    if (boost) {
     boosted.assign(input, input + sample_count);
     agc(boosted);
     input = boosted.data();
    }
    auto params=whisper_full_default_params(accurate?WHISPER_SAMPLING_BEAM_SEARCH:WHISPER_SAMPLING_GREEDY);
    params.n_threads=6; params.no_context=true; params.n_max_text_ctx=0;
    params.offset_ms=0; params.duration_ms=0; // JNI callback carries exact source sample offset.
    params.greedy.best_of=1; params.beam_search.beam_size=accurate?5:1;
    params.language = selected_language;
    // Keep the full encoder context in accuracy mode and during auto-detection.
    // After language selection, short windows need less padding in fast mode.
    if (!accurate && selected_language) {
     params.audio_ctx = studio::fast_audio_context(sample_count, whisper_n_audio_ctx(ctx));
    }
    params.print_progress=false; params.print_realtime=false; params.print_timestamps=false;
    params.suppress_nst=true; params.temperature_inc=0;
    params.abort_callback=abortRun; params.abort_callback_user_data=nullptr;
    // Buffer callbacks until success: a failed GPU window is discarded before CPU retry.
    b.origin=static_cast<int64_t>(start); b.end=static_cast<int64_t>(stop);
    int result=-1;
    try { result=whisper_full(ctx,params,input,sample_count); }
    catch(const std::exception &) { if(!cp.use_gpu) throw; }
    if(result!=0 && !cancelled && cp.use_gpu) {
     whisper_free(ctx); ctx=nullptr; cp.use_gpu=false;
     status(static_cast<int>(origin*100/total),"Vulkan inference failed · retrying on CPU (6 threads)");
     ctx=whisper_init_from_file_with_params(m,cp);
     if(!ctx) throw std::runtime_error("CPU fallback could not load model");
     result=whisper_full(ctx,params,input,sample_count);
    }
    if(result!=0 && !cancelled) throw std::runtime_error("Whisper inference failed");
    if (!cancelled) {
     const int segments = whisper_full_n_segments(ctx);
     if (!accurate && !selected_language && segments > 0 && sample_count >= 3 * 16000) {
      const int detected = whisper_full_lang_id(ctx);
      if (detected >= 0 && detected <= whisper_lang_max_id()) {
       selected_language = whisper_lang_str(detected);
      }
     }
     emitSegments(ctx, nullptr, segments, &b);
    }
   }
   origin=end;
  }
  if(!cancelled) status(100,"Transcription complete");
  env->DeleteLocalRef(cls);
 } catch(const std::exception &e) {
  if(!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),e.what());
 }
 if(ctx) whisper_free(ctx);
 env->ReleaseStringUTFChars(model,m); env->ReleaseStringUTFChars(pcm,p); env->ReleaseStringUTFChars(language,lang);
 env->ReleaseStringUTFChars(vad_model, vad_path);
}
