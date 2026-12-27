// Runs the app's native engine (app/src/main/cpp/engine.cpp, compiled unchanged) on a Linux
// machine. A minimal JNIEnv supplies the few JNI calls the engine makes; the engine's callbacks
// (onSegment, onGap, onProgress, onNotice) are written to stdout as JSON lines.
//
// Usage: engine-harness <model> <pcm f32 16 kHz> <vad model or ""> [key=value ...]
//   vad=1 sensitivity=1 enhance=1 quality=1 language=auto threads=4 maxchars=42 lines=2
//   snap=1 second=1 prompt= languages= ranges=startMs-endMs;startMs-endMs (a refinement run)
#include <jni.h>
#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <map>
#include <memory>
#include <string>
#include <vector>
#include <unistd.h>

extern "C" JNIEXPORT void JNICALL Java_com_whisperstudio_NativeEngine_transcribe(JNIEnv *, jobject, jstring, jstring, jstring, jboolean, jboolean, jint, jint, jint, jstring, jint, jint, jint, jboolean, jboolean, jlong, jboolean, jstring, jstring, jlongArray, jobject);

#if __has_include("diagnostic_trace.h")
extern "C" JNIEXPORT void JNICALL Java_com_whisperstudio_NativeEngine_captureNext(JNIEnv *, jobject, jstring);
#endif

// Another encoder than the engine's own (studio-encoder.cmake), as the app does with the phone's NPU:
// STUDIO_ENCODER=<command> runs a program that reads n_len (int32) and [128][3000] floats on its
// input and writes [375][640] floats (tools/encoder_pipe.py: the same encoder on this computer).
extern bool (*studio_encoder)(const float *, int, int, float *, int, int);

namespace {
FILE *encoderIn = nullptr, *encoderOut = nullptr;
bool pipeEncoder(const float *mel, int mels, int length, float *out, int frames, int joint) {
    // STUDIO_ENCODER_STOP=<n>: says no after n windows, as a chip that stops answering.
    static int left = std::getenv("STUDIO_ENCODER_STOP") ? std::atoi(std::getenv("STUDIO_ENCODER_STOP")) : 1 << 30;
    if (left-- <= 0) return false;
    if (mels != 128 || length > 3000 || frames > 375 || joint != 640) return false;
    static std::vector<float> x(128 * 3000), y(375 * 640);
    std::fill(x.begin(), x.end(), 0.f);
    for (int t = 0; t < length; ++t) for (int k = 0; k < 128; ++k) x[static_cast<size_t>(k) * 3000 + t] = mel[static_cast<size_t>(t) * 128 + k];
    const int32_t n = length;
    if (std::fwrite(&n, 4, 1, encoderIn) != 1 || std::fwrite(x.data(), 4, x.size(), encoderIn) != x.size() || std::fflush(encoderIn)) return false;
    if (std::fread(y.data(), 4, y.size(), encoderOut) != y.size()) { std::fprintf(stderr, "encoder program stopped\n"); std::exit(3); }
    std::memcpy(out, y.data(), sizeof(float) * static_cast<size_t>(frames) * 640);
    return true;
}
void startEncoder(const char *command) {
    int a[2], b[2];
    if (pipe(a) || pipe(b)) std::exit(3);
    if (fork() == 0) { dup2(a[0], 0); dup2(b[1], 1); close(a[0]); close(a[1]); close(b[0]); close(b[1]); execl("/bin/sh", "sh", "-c", command, nullptr); _exit(3); }
    close(a[0]); close(b[1]);
    encoderIn = fdopen(a[1], "wb"); encoderOut = fdopen(b[0], "rb");
    studio_encoder = pipeEncoder;
}
struct Str : _jobject { std::string s; };
template <typename T> struct Arr : _jobject { std::vector<T> v; };
_jobject callbackObject, classObject;
int segmentId, gapId, progressId, noticeId, holeId, rewriteId;
std::string pendingError;
std::vector<std::unique_ptr<_jobject>> objects; // freed at exit (a run makes a few thousand)

template <typename T> T *keep(T *o) { objects.emplace_back(o); return o; }

std::string json(const std::string &s) {
    std::string out = "\"";
    for (unsigned char c : s) {
        if (c == '"' || c == '\\') { out += '\\'; out += static_cast<char>(c); }
        else if (c == '\n') out += "\\n";
        else if (c < 0x20) { char b[8]; std::snprintf(b, sizeof b, "\\u%04x", c); out += b; }
        else out += static_cast<char>(c);
    }
    return out + "\"";
}

const char *JNICALL GetStringUTFChars(JNIEnv *, jstring s, jboolean *) { return reinterpret_cast<Str *>(s)->s.c_str(); }
void JNICALL ReleaseStringUTFChars(JNIEnv *, jstring, const char *) {}
jstring JNICALL NewStringUTF(JNIEnv *, const char *s) { auto *o = keep(new Str); o->s = s ? s : ""; return reinterpret_cast<jstring>(o); }
jclass JNICALL GetObjectClass(JNIEnv *, jobject) { return reinterpret_cast<jclass>(&classObject); }
jclass JNICALL FindClass(JNIEnv *, const char *) { return reinterpret_cast<jclass>(&classObject); }
jmethodID JNICALL GetMethodID(JNIEnv *, jclass, const char *name, const char *) {
    const std::string n = name;
    if (n == "onSegment") return reinterpret_cast<jmethodID>(&segmentId);
    if (n == "onGap") return reinterpret_cast<jmethodID>(&gapId);
    if (n == "onProgress") return reinterpret_cast<jmethodID>(&progressId);
    if (n == "onNotice") return reinterpret_cast<jmethodID>(&noticeId);
    if (n == "onHole") return reinterpret_cast<jmethodID>(&holeId);
    if (n == "onRewrite") return reinterpret_cast<jmethodID>(&rewriteId);
    return nullptr;
}
void JNICALL DeleteLocalRef(JNIEnv *, jobject) {}
jboolean JNICALL ExceptionCheck(JNIEnv *) { return pendingError.empty() ? JNI_FALSE : JNI_TRUE; }
void JNICALL ExceptionClear(JNIEnv *) { pendingError.clear(); }
jint JNICALL ThrowNew(JNIEnv *, jclass, const char *message) { pendingError = message ? message : "error"; return 0; }
jbyteArray JNICALL NewByteArray(JNIEnv *, jsize n) { auto *o = keep(new Arr<jbyte>); o->v.resize(static_cast<size_t>(n)); return reinterpret_cast<jbyteArray>(o); }
void JNICALL SetByteArrayRegion(JNIEnv *, jbyteArray a, jsize start, jsize n, const jbyte *data) { std::memcpy(reinterpret_cast<Arr<jbyte> *>(a)->v.data() + start, data, static_cast<size_t>(n)); }
jintArray JNICALL NewIntArray(JNIEnv *, jsize n) { auto *o = keep(new Arr<jint>); o->v.resize(static_cast<size_t>(n)); return reinterpret_cast<jintArray>(o); }
void JNICALL SetIntArrayRegion(JNIEnv *, jintArray a, jsize start, jsize n, const jint *data) { std::memcpy(reinterpret_cast<Arr<jint> *>(a)->v.data() + start, data, sizeof(jint) * static_cast<size_t>(n)); }
jsize JNICALL GetArrayLength(JNIEnv *, jarray a) { return static_cast<jsize>(reinterpret_cast<Arr<jlong> *>(a)->v.size()); }
void JNICALL GetLongArrayRegion(JNIEnv *, jlongArray a, jsize start, jsize n, jlong *out) { std::memcpy(out, reinterpret_cast<Arr<jlong> *>(a)->v.data() + start, sizeof(jlong) * static_cast<size_t>(n)); }

void JNICALL CallVoidMethodV(JNIEnv *, jobject, jmethodID id, va_list args) {
    if (id == reinterpret_cast<jmethodID>(&segmentId) || id == reinterpret_cast<jmethodID>(&gapId)) {
        const jlong start = va_arg(args, jlong), end = va_arg(args, jlong);
        auto *text = reinterpret_cast<Arr<jbyte> *>(va_arg(args, jbyteArray));
        auto *conf = reinterpret_cast<Arr<jbyte> *>(va_arg(args, jbyteArray));
        auto *times = reinterpret_cast<Arr<jint> *>(va_arg(args, jintArray));
        auto *language = reinterpret_cast<Str *>(va_arg(args, jstring));
        std::string line = std::string("{\"type\":") + (id == reinterpret_cast<jmethodID>(&gapId) ? "\"gap\"" : "\"cue\"") +
            ",\"start\":" + std::to_string(start) + ",\"end\":" + std::to_string(end) +
            ",\"text\":" + json(std::string(text->v.begin(), text->v.end())) + ",\"language\":" + json(language->s) + ",\"conf\":[";
        for (size_t i = 0; i < conf->v.size(); ++i) line += (i ? "," : "") + std::to_string(static_cast<int>(conf->v[i]));
        line += "],\"words\":[";
        for (size_t i = 0; i < times->v.size(); ++i) line += (i ? "," : "") + std::to_string(times->v[i]);
        std::printf("%s]}\n", line.c_str());
        std::fflush(stdout);
    } else if (id == reinterpret_cast<jmethodID>(&progressId)) {
        const jint percent = va_arg(args, jint);
        auto *message = reinterpret_cast<Str *>(va_arg(args, jstring));
        std::fprintf(stderr, "\r%3d%% %s\033[K", percent, message->s.c_str());
    } else if (id == reinterpret_cast<jmethodID>(&holeId)) {
        const jlong start = va_arg(args, jlong), end = va_arg(args, jlong);
        const jint sure = va_arg(args, jint);
        std::printf("{\"type\":\"hole\",\"start\":%lld,\"end\":%lld,\"sure\":%d}\n", static_cast<long long>(start), static_cast<long long>(end), static_cast<int>(sure));
        std::fflush(stdout);
    } else if (id == reinterpret_cast<jmethodID>(&rewriteId)) {
        const jlong from = va_arg(args, jlong); const jint touched = va_arg(args, jint);
        std::printf("{\"type\":\"rewrite\",\"start\":%lld,\"touched\":%d}\n", static_cast<long long>(from), static_cast<int>(touched));
        std::fflush(stdout);
    } else if (id == reinterpret_cast<jmethodID>(&noticeId)) {
        std::fprintf(stderr, "\nnotice %d\n", va_arg(args, jint));
    }
}
} // namespace

int main(int argc, char **argv) {
    if (const char *program = std::getenv("STUDIO_ENCODER"); program && *program) startEncoder(program);
    if (argc < 4) { std::fprintf(stderr, "usage: %s <model> <pcm> <vad model> [key=value ...]\n", argv[0]); return 2; }
    std::map<std::string, std::string> o = {{"vad", "1"}, {"sensitivity", "1"}, {"enhance", "1"}, {"quality", "1"}, {"language", "auto"},
        {"threads", "4"}, {"maxchars", "42"}, {"lines", "2"}, {"snap", "1"}, {"second", "1"}, {"prompt", ""}, {"languages", ""}};
    for (int i = 4; i < argc; ++i) { const std::string a = argv[i]; const auto eq = a.find('='); if (eq != std::string::npos) o[a.substr(0, eq)] = a.substr(eq + 1); }

    JNINativeInterface_ table{};
    table.GetStringUTFChars = GetStringUTFChars; table.ReleaseStringUTFChars = ReleaseStringUTFChars; table.NewStringUTF = NewStringUTF;
    table.GetObjectClass = GetObjectClass; table.FindClass = FindClass; table.GetMethodID = GetMethodID; table.DeleteLocalRef = DeleteLocalRef;
    table.ExceptionCheck = ExceptionCheck; table.ExceptionClear = ExceptionClear; table.ThrowNew = ThrowNew;
    table.NewByteArray = NewByteArray; table.SetByteArrayRegion = SetByteArrayRegion; table.NewIntArray = NewIntArray;
    table.SetIntArrayRegion = SetIntArrayRegion; table.GetArrayLength = GetArrayLength; table.GetLongArrayRegion = GetLongArrayRegion;
    table.CallVoidMethodV = CallVoidMethodV;
    JNIEnv env{}; env.functions = &table;

    auto str = [&](const std::string &s) { return NewStringUTF(&env, s.c_str()); };
    auto flag = [&](const char *k) { return static_cast<jboolean>(o[k] == "1" ? JNI_TRUE : JNI_FALSE); };
    auto num = [&](const char *k) { return static_cast<jint>(std::atoi(o[k].c_str())); };
    // Refinement: only these stretches (ms pairs), as the app re-transcribes doubtful cues.
    jlongArray ranges = nullptr;
    if (!o["ranges"].empty()) {
        auto *r = keep(new Arr<jlong>);
        std::string list = o["ranges"];
        for (size_t at = 0; at < list.size();) {
            const size_t end = list.find(';', at);
            const std::string item = list.substr(at, end == std::string::npos ? std::string::npos : end - at);
            const size_t dash = item.find('-');
            if (dash != std::string::npos) { r->v.push_back(std::atoll(item.substr(0, dash).c_str())); r->v.push_back(std::atoll(item.substr(dash + 1).c_str())); }
            if (end == std::string::npos) break;
            at = end + 1;
        }
        ranges = reinterpret_cast<jlongArray>(r);
    }
#if __has_include("diagnostic_trace.h")
    if (!o["capture"].empty()) Java_com_whisperstudio_NativeEngine_captureNext(&env, nullptr, str(o["capture"]));
#endif
    int enhance = num("enhance");
#if __has_include("hybrid_vad.h")
    if (flag("adaptive")) enhance |= 256 | 32 | 64 | (20 << 12);
#endif
    Java_com_whisperstudio_NativeEngine_transcribe(&env, nullptr, str(argv[1]), str(argv[2]), str(argv[3]), JNI_FALSE, flag("vad"),
        num("sensitivity"), enhance, num("quality"), str(o["language"]), num("threads"), num("maxchars"), num("lines"),
        flag("snap"), flag("second"), 0, JNI_FALSE, str(o["prompt"]), str(o["languages"]), ranges, &callbackObject);
    std::fprintf(stderr, "\n");
    if (!pendingError.empty()) { std::printf("{\"type\":\"error\",\"message\":%s}\n", json(pendingError).c_str()); return 1; }
    return 0;
}
