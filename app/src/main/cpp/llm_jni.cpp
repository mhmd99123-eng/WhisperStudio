// On-device language model (llama.cpp) for the context assistant: proofreading
// subtitles with the whole conversation in view, and notes for translators.
// Built as its own library (libstudiollm.so) with every llama/ggml symbol kept
// local, so it never meets the ggml copy inside whisper.cpp.
#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <atomic>
#include <string>
#include <vector>
#include "llama.h"

#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "studiollm", __VA_ARGS__)

namespace {
std::atomic<bool> stopped{false};

struct Engine {
    llama_model *model = nullptr;
    llama_context *ctx = nullptr;
    const llama_vocab *vocab = nullptr;
    std::string chatTemplate;
    int contextSize = 0;
    int batch = 512;
    // Tokens whose keys/values are in the model's memory, in order. A new request that
    // starts the same way (the same instructions) reuses them instead of reading again.
    std::vector<llama_token> cached;
};

bool abortRequested(void *) { return stopped.load(); }

std::string text(JNIEnv *env, jbyteArray bytes) {
    const jsize n = env->GetArrayLength(bytes);
    std::string s(static_cast<size_t>(n), '\0');
    env->GetByteArrayRegion(bytes, 0, n, reinterpret_cast<jbyte *>(s.data()));
    return s;
}

void fail(JNIEnv *env, const std::string &message) {
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), message.c_str());
}

// Chat prompt from the model's own template (ChatML for Qwen), with a ChatML fallback.
std::string chatPrompt(const Engine &e, const std::string &system, const std::string &user) {
    llama_chat_message messages[2] = {{"system", system.c_str()}, {"user", user.c_str()}};
    const char *tmpl = e.chatTemplate.empty() ? nullptr : e.chatTemplate.c_str();
    std::vector<char> buffer(system.size() + user.size() + 512);
    int n = llama_chat_apply_template(tmpl, messages, 2, true, buffer.data(), static_cast<int32_t>(buffer.size()));
    if (n > static_cast<int>(buffer.size())) {
        buffer.resize(static_cast<size_t>(n));
        n = llama_chat_apply_template(tmpl, messages, 2, true, buffer.data(), static_cast<int32_t>(buffer.size()));
    }
    if (n > 0) return {buffer.data(), static_cast<size_t>(n)};
    return "<|im_start|>system\n" + system + "<|im_end|>\n<|im_start|>user\n" + user + "<|im_end|>\n<|im_start|>assistant\n";
}

// Whole UTF-8 characters only (a token may end inside one).
size_t completeUtf8(const std::string &s) {
    size_t end = s.size(), i = end;
    while (i > 0 && i + 4 > end) {
        const auto c = static_cast<unsigned char>(s[i - 1]);
        if ((c & 0xC0) != 0x80) {
            const size_t need = c >= 0xF0 ? 4 : c >= 0xE0 ? 3 : c >= 0xC0 ? 2 : 1;
            return end - (i - 1) >= need ? end : i - 1;
        }
        --i;
    }
    return end;
}
}  // namespace

extern "C" JNIEXPORT jlong JNICALL Java_com_whisperstudio_Llm_load(JNIEnv *env, jobject, jstring path, jint threads, jint contextSize) {
    const char *p = env->GetStringUTFChars(path, nullptr);
    const std::string file(p);
    env->ReleaseStringUTFChars(path, p);
    llama_backend_init();
    auto modelParams = llama_model_default_params();
    modelParams.n_gpu_layers = 0;
    llama_model *model = llama_model_load_from_file(file.c_str(), modelParams);
    if (!model) { fail(env, "Cannot load the language model"); return 0; }
    auto contextParams = llama_context_default_params();
    contextParams.n_ctx = static_cast<uint32_t>(contextSize);
    contextParams.n_batch = 512;
    contextParams.n_ubatch = 512;
    contextParams.n_threads = threads;
    contextParams.n_threads_batch = threads;
    llama_context *ctx = llama_init_from_model(model, contextParams);
    if (!ctx) { llama_model_free(model); fail(env, "Not enough memory for the language model"); return 0; }
    llama_set_abort_callback(ctx, abortRequested, nullptr);
    auto *e = new Engine();
    e->model = model; e->ctx = ctx; e->vocab = llama_model_get_vocab(model);
    e->contextSize = static_cast<int>(llama_n_ctx(ctx));
    if (const char *t = llama_model_chat_template(model, nullptr)) e->chatTemplate = t;
    LOG("loaded %s, context %d, %d threads", file.c_str(), e->contextSize, threads);
    return reinterpret_cast<jlong>(e);
}

extern "C" JNIEXPORT void JNICALL Java_com_whisperstudio_Llm_free(JNIEnv *, jobject, jlong handle) {
    auto *e = reinterpret_cast<Engine *>(handle);
    if (!e) return;
    llama_free(e->ctx);
    llama_model_free(e->model);
    delete e;
}

extern "C" JNIEXPORT void JNICALL Java_com_whisperstudio_Llm_cancel(JNIEnv *, jobject) { stopped = true; }
extern "C" JNIEXPORT void JNICALL Java_com_whisperstudio_Llm_reset(JNIEnv *, jobject) { stopped = false; }

/** Number of tokens [utf8] takes (to size requests to the context). */
extern "C" JNIEXPORT jint JNICALL Java_com_whisperstudio_Llm_count(JNIEnv *env, jobject, jlong handle, jbyteArray utf8) {
    auto *e = reinterpret_cast<Engine *>(handle);
    const std::string s = text(env, utf8);
    return -llama_tokenize(e->vocab, s.c_str(), static_cast<int32_t>(s.size()), nullptr, 0, false, true);
}

/** One chat turn, greedy decoding. Returns the answer as UTF-8. The callback gets
 * (phase 0 = reading / 1 = writing, done, total) and returns false to stop. */
extern "C" JNIEXPORT jbyteArray JNICALL Java_com_whisperstudio_Llm_chat(JNIEnv *env, jobject, jlong handle, jbyteArray system, jbyteArray user, jint maxTokens, jobject callback) {
    auto *e = reinterpret_cast<Engine *>(handle);
    jclass cls = env->GetObjectClass(callback);
    jmethodID progress = env->GetMethodID(cls, "onProgress", "(III)Z");
    env->DeleteLocalRef(cls);
    auto report = [&](int phase, int done, int total) {
        const bool go = env->CallBooleanMethod(callback, progress, phase, done, total);
        if (env->ExceptionCheck()) { env->ExceptionClear(); stopped = true; }
        if (!go) stopped = true;
    };

    const std::string prompt = chatPrompt(*e, text(env, system), text(env, user));
    const int needed = -llama_tokenize(e->vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()), nullptr, 0, true, true);
    std::vector<llama_token> tokens(static_cast<size_t>(std::max(needed, 1)));
    const int n = llama_tokenize(e->vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()), tokens.data(), static_cast<int32_t>(tokens.size()), true, true);
    if (n <= 0) { fail(env, "Cannot read the request"); return nullptr; }
    tokens.resize(static_cast<size_t>(n));
    if (n + maxTokens > e->contextSize) { fail(env, "Request too long for the model's context"); return nullptr; }

    // Shared beginning with the previous request (system prompt, names): kept.
    llama_memory_t memory = llama_get_memory(e->ctx);
    int common = 0;
    while (common < static_cast<int>(e->cached.size()) && common < n && e->cached[static_cast<size_t>(common)] == tokens[static_cast<size_t>(common)]) ++common;
    if (common >= n) common = n - 1; // at least one token is read again, for fresh logits
    if (common <= 0 || !llama_memory_seq_rm(memory, 0, common, -1)) { llama_memory_clear(memory, true); common = 0; }
    e->cached.assign(tokens.begin(), tokens.begin() + common);
    for (int i = common; i < n && !stopped; i += e->batch) {
        const int count = std::min(e->batch, n - i);
        if (llama_decode(e->ctx, llama_batch_get_one(tokens.data() + i, count)) != 0) {
            e->cached.clear(); llama_memory_clear(memory, true);
            if (!stopped) fail(env, "The model failed while reading");
            return nullptr;
        }
        e->cached.insert(e->cached.end(), tokens.begin() + i, tokens.begin() + i + count);
        report(0, i + count - common, n - common);
    }
    if (stopped) { e->cached.clear(); llama_memory_clear(memory, true); }

    auto chain = llama_sampler_chain_default_params();
    llama_sampler *sampler = llama_sampler_chain_init(chain);
    llama_sampler_chain_add(sampler, llama_sampler_init_greedy());
    std::string out;
    for (int i = 0; i < maxTokens && !stopped; ++i) {
        llama_token token = llama_sampler_sample(sampler, e->ctx, -1);
        if (llama_vocab_is_eog(e->vocab, token)) break;
        char piece[256];
        const int m = llama_token_to_piece(e->vocab, token, piece, sizeof(piece), 0, false);
        if (m > 0) out.append(piece, static_cast<size_t>(m));
        if ((i & 7) == 0) report(1, i, maxTokens);
        if (llama_decode(e->ctx, llama_batch_get_one(&token, 1)) != 0) { e->cached.clear(); llama_memory_clear(memory, true); break; }
        e->cached.push_back(token);
    }
    if (stopped) { e->cached.clear(); llama_memory_clear(memory, true); }
    llama_sampler_free(sampler);
    out.resize(completeUtf8(out));
    jbyteArray result = env->NewByteArray(static_cast<jsize>(out.size()));
    env->SetByteArrayRegion(result, 0, static_cast<jsize>(out.size()), reinterpret_cast<const jbyte *>(out.data()));
    return result;
}
