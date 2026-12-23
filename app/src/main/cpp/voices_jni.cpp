// Two voices at once (voices.h) for Kotlin: Overlap.kt / OverlapModels.
#include "voices.h"
#include <jni.h>
#include <memory>

using namespace studio::voices;
namespace {
struct Handle { std::unique_ptr<Detector> detector; std::unique_ptr<Reader> reader; };
void fail(JNIEnv *env, const char *what) { if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), what); }
std::vector<float> floats(JNIEnv *env, jfloatArray a) {
    std::vector<float> x(static_cast<std::size_t>(env->GetArrayLength(a)));
    env->GetFloatArrayRegion(a, 0, static_cast<jsize>(x.size()), x.data());
    return x;
}
}

extern "C" JNIEXPORT jlong JNICALL Java_com_whisperstudio_OverlapNative_open(JNIEnv *env, jobject, jstring folder, jint threads, jboolean reader) {
    const char *path = env->GetStringUTFChars(folder, nullptr);
    jlong result = 0;
    try {
        init("libonnxruntime.so");
        auto h = std::make_unique<Handle>();
        if (reader) h->reader = std::make_unique<Reader>(path, threads); else h->detector = std::make_unique<Detector>(path, threads);
        result = reinterpret_cast<jlong>(h.release());
    } catch (const std::exception &e) { fail(env, e.what()); }
    env->ReleaseStringUTFChars(folder, path);
    return result;
}

extern "C" JNIEXPORT jbyteArray JNICALL Java_com_whisperstudio_OverlapNative_voices(JNIEnv *env, jobject, jlong handle, jfloatArray samples) {
    try {
        const auto x = floats(env, samples);
        const auto mask = reinterpret_cast<Handle *>(handle)->detector->run(x.data(), x.size());
        jbyteArray out = env->NewByteArray(static_cast<jsize>(mask.size()));
        if (out && !mask.empty()) env->SetByteArrayRegion(out, 0, static_cast<jsize>(mask.size()), reinterpret_cast<const jbyte *>(mask.data()));
        return out;
    } catch (const std::exception &e) { fail(env, e.what()); return nullptr; }
}

// One line per word, UTF-8: voice, start ms, end ms, how sure, the word (tab-separated).
extern "C" JNIEXPORT jbyteArray JNICALL Java_com_whisperstudio_OverlapNative_read(JNIEnv *env, jobject, jlong handle, jfloatArray samples, jbyteArray voices) {
    try {
        const auto x = floats(env, samples);
        std::vector<std::uint8_t> mask(static_cast<std::size_t>(env->GetArrayLength(voices)));
        env->GetByteArrayRegion(voices, 0, static_cast<jsize>(mask.size()), reinterpret_cast<jbyte *>(mask.data()));
        std::string text;
        for (const auto &w : reinterpret_cast<Handle *>(handle)->reader->run(x.data(), x.size(), mask.data(), mask.size())) {
            text += std::to_string(w.voice) + '\t' + std::to_string(w.start) + '\t' + std::to_string(w.end) + '\t' + std::to_string(static_cast<int>(w.sure * 1000)) + '\t' + w.text + '\n';
        }
        jbyteArray out = env->NewByteArray(static_cast<jsize>(text.size()));
        if (out && !text.empty()) env->SetByteArrayRegion(out, 0, static_cast<jsize>(text.size()), reinterpret_cast<const jbyte *>(text.data()));
        return out;
    } catch (const std::exception &e) { fail(env, e.what()); return nullptr; }
}

extern "C" JNIEXPORT void JNICALL Java_com_whisperstudio_OverlapNative_close(JNIEnv *, jobject, jlong handle) { delete reinterpret_cast<Handle *>(handle); }
