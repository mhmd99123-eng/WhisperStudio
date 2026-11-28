#include <jni.h>
#include "media_core.h"

namespace {
std::atomic<bool> mediaCancelled{false};

media::Progress progressFor(JNIEnv *env, jobject callback) {
    media::Progress p;
    p.cancelled = &mediaCancelled;
    jclass cls = env->GetObjectClass(callback);
    jmethodID method = env->GetMethodID(cls, "onProgress", "(I)V");
    env->DeleteLocalRef(cls);
    p.report = [env, callback, method](int percent) {
        env->CallVoidMethod(callback, method, percent);
        if (env->ExceptionCheck()) { env->ExceptionClear(); mediaCancelled = true; }
    };
    return p;
}

std::string text(JNIEnv *env, jstring s) {
    if (!s) return {};
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string out(c);
    env->ReleaseStringUTFChars(s, c);
    return out;
}

media::SubTrack track(JNIEnv *env, jlongArray starts, jlongArray ends, jobjectArray texts, jstring language) {
    media::SubTrack t;
    if (!starts || !ends || !texts) return t;
    const jsize n = env->GetArrayLength(starts);
    t.start.resize(static_cast<size_t>(n)); t.end.resize(static_cast<size_t>(n));
    env->GetLongArrayRegion(starts, 0, n, reinterpret_cast<jlong *>(t.start.data()));
    env->GetLongArrayRegion(ends, 0, n, reinterpret_cast<jlong *>(t.end.data()));
    for (jsize i = 0; i < n; ++i) {
        // UTF-8 bytes, not modified UTF-8 (emoji and other non-BMP text survive).
        auto bytes = static_cast<jbyteArray>(env->GetObjectArrayElement(texts, i));
        const jsize len = env->GetArrayLength(bytes);
        std::string s(static_cast<size_t>(len), '\0');
        env->GetByteArrayRegion(bytes, 0, len, reinterpret_cast<jbyte *>(s.data()));
        env->DeleteLocalRef(bytes);
        t.text.push_back(std::move(s));
    }
    t.language = text(env, language);
    return t;
}

jstring result(JNIEnv *env, const std::string &error) { return error.empty() ? nullptr : env->NewStringUTF(error.c_str()); }
}

extern "C" JNIEXPORT void JNICALL Java_com_whisperstudio_NativeMedia_cancel(JNIEnv *, jobject) { mediaCancelled = true; }
extern "C" JNIEXPORT void JNICALL Java_com_whisperstudio_NativeMedia_reset(JNIEnv *, jobject) { mediaCancelled = false; }

extern "C" JNIEXPORT jstring JNICALL Java_com_whisperstudio_NativeMedia_decode(JNIEnv *env, jobject, jint fd, jstring out, jobject callback) {
    av_log_set_level(AV_LOG_QUIET);
    return result(env, media::decode_pcm16k(fd, text(env, out), progressFor(env, callback)));
}

extern "C" JNIEXPORT jstring JNICALL Java_com_whisperstudio_NativeMedia_decodeTrack(JNIEnv *env,jobject,jint fd,jstring out,jint ordinal,jboolean dialogue,jobject callback) {
    return result(env, media::decode_pcm(fd,text(env,out),16000,progressFor(env,callback),dialogue,ordinal));
}

// The dialogue mix (centre channel first); returns media::kNoCentre for a file without one.
extern "C" JNIEXPORT jstring JNICALL Java_com_whisperstudio_NativeMedia_decodeDialogue(JNIEnv *env, jobject, jint fd, jstring out, jobject callback) {
    av_log_set_level(AV_LOG_QUIET);
    return result(env, media::decode_pcm(fd, text(env, out), 16000, progressFor(env, callback), true));
}

extern "C" JNIEXPORT jstring JNICALL Java_com_whisperstudio_NativeMedia_decodeAt(JNIEnv *env, jobject, jint fd, jstring out, jint rate, jobject callback) {
    av_log_set_level(AV_LOG_QUIET);
    return result(env, media::decode_pcm(fd, text(env, out), rate, progressFor(env, callback)));
}

extern "C" JNIEXPORT jstring JNICALL Java_com_whisperstudio_NativeMedia_mux(JNIEnv *env, jobject, jint fd, jstring out,
    jlongArray s1, jlongArray e1, jobjectArray t1, jstring l1, jlongArray s2, jlongArray e2, jobjectArray t2, jstring l2, jobject callback) {
    av_log_set_level(AV_LOG_QUIET);
    std::vector<media::SubTrack> tracks;
    tracks.push_back(track(env, s1, e1, t1, l1));
    if (s2 && env->GetArrayLength(s2) > 0) tracks.push_back(track(env, s2, e2, t2, l2));
    return result(env, media::mux_subtitles(fd, text(env, out), tracks, progressFor(env, callback)));
}

extern "C" JNIEXPORT jstring JNICALL Java_com_whisperstudio_NativeMedia_exportAudio(JNIEnv *env, jobject, jint fd, jstring out, jint preset, jobject callback) {
    av_log_set_level(AV_LOG_QUIET);
    return result(env, media::export_audio(fd, text(env, out), preset, progressFor(env, callback)));
}
