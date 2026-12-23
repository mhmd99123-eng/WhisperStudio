#pragma once
// Two people talking at once: each voice is read on its own.
//
// 1) Detector: NVIDIA Nemotron 3 Diarization says who talks in every 10 ms (up to 8 voices, more
//    than one at a time). A stretch of up to 30 s is one window without history, so voices are
//    numbered within the stretch only.
// 2) Reader: Parakeet Ultra with speaker kernels ("multitalker", by altunenes) runs once per
//    voice, told when that voice talks and when the others do. With one voice it is plain Ultra.
//
// ONNX Runtime comes from the library sherpa-onnx already ships in the app (opened by name, so
// nothing is linked twice); the headers are of the same version.
#include "dsp.h"
#include "cpu_cores.h"
#define ORT_API_MANUAL_INIT
#include <onnxruntime_cxx_api.h>
#include <dlfcn.h>
#include <algorithm>
#include <array>
#include <cmath>
#include <complex>
#include <cstdint>
#include <cstring>
#include <fstream>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

namespace studio::voices {
constexpr std::size_t kMels = 128, kWindow = 400, kStep = 160, kSubsampling = 8;
constexpr int kVoices = 8;

inline void init(const char *library) {
    static const bool ready = [library] {
        void *lib = dlopen(library, RTLD_NOW | RTLD_LOCAL);
        if (!lib) throw std::runtime_error(std::string("ONNX Runtime: ") + dlerror());
        using Base = const OrtApiBase *(*)();
        const auto base = reinterpret_cast<Base>(dlsym(lib, "OrtGetApiBase"));
        const OrtApi *api = base ? base()->GetApi(ORT_API_VERSION) : nullptr;
        if (!api) throw std::runtime_error("ONNX Runtime: another version");
        Ort::InitApi(api);
        return true;
    }();
    (void)ready;
}
inline Ort::Env &environment() { static Ort::Env env(ORT_LOGGING_LEVEL_ERROR, "voices"); return env; }

// NeMo's log-mel features: pre-emphasis 0.97, 25 ms Hann, 10 ms step, 128 Slaney mels, ln(x + 2^-24).
class Mel {
public:
    // [rounded]: the filters as bfloat16, as the detector was trained.
    explicit Mel(bool rounded) {
        const auto toMel = [](double hz) { return hz < 1000 ? hz * 3 / 200 : 15 + std::log(hz / 1000) / 0.06875177742094912; };
        const auto toHz = [](double mel) { return mel < 15 ? mel * 200 / 3 : 1000 * std::exp((mel - 15) * 0.06875177742094912); };
        std::array<double, kMels + 2> edge{};
        for (std::size_t i = 0; i < edge.size(); ++i) edge[i] = toHz(toMel(8000) * static_cast<double>(i) / (kMels + 1));
        for (std::size_t m = 0; m < kMels; ++m) for (std::size_t k = 0; k <= 256; ++k) {
            const double hz = static_cast<double>(k) * 16000 / 512;
            const double v = std::max(0.0, std::min((hz - edge[m]) / (edge[m + 1] - edge[m]), (edge[m + 2] - hz) / (edge[m + 2] - edge[m + 1]))) * 2 / (edge[m + 2] - edge[m]);
            if (v <= 0) { if (!bins_[m].weight.empty()) break; continue; }
            if (bins_[m].weight.empty()) bins_[m].first = k;
            float w = static_cast<float>(v);
            if (rounded) { std::uint32_t b; std::memcpy(&b, &w, 4); b = (b + 0x7FFFu + ((b >> 16) & 1u)) & 0xFFFF0000u; std::memcpy(&w, &b, 4); }
            bins_[m].weight.push_back(w);
        }
        for (std::size_t i = 0; i < kWindow; ++i) hann_[i] = static_cast<float>(0.5 - 0.5 * std::cos(2 * 3.14159265358979 * static_cast<double>(i) / (kWindow - 1)));
    }
    // frames × mels
    std::vector<float> operator()(const float *x, std::size_t n) const {
        const std::size_t frames = n / kStep;
        std::vector<float> out(frames * kMels);
        std::vector<std::complex<float>> s(512);
        std::array<float, 257> power{};
        for (std::size_t f = 0; f < frames; ++f) {
            std::fill(s.begin(), s.end(), std::complex<float>());
            for (std::size_t i = 0; i < kWindow; ++i) {
                const long long at = static_cast<long long>(f * kStep + i) - 200; // the frame is centred
                if (at < 0 || at >= static_cast<long long>(n)) continue;
                s[56 + i] = (x[at] - (at ? 0.97f * x[at - 1] : 0.f)) * hann_[i];
            }
            fft(s, false);
            for (std::size_t k = 0; k <= 256; ++k) power[k] = std::norm(s[k]);
            for (std::size_t m = 0; m < kMels; ++m) {
                float e = 0;
                for (std::size_t k = 0; k < bins_[m].weight.size(); ++k) e += bins_[m].weight[k] * power[bins_[m].first + k];
                out[f * kMels + m] = std::log(e + 5.9604645e-8f);
            }
        }
        return out;
    }
private:
    struct Bin { std::size_t first = 0; std::vector<float> weight; };
    std::array<Bin, kMels> bins_;
    std::array<float, kWindow> hann_{};
};

// Android gives an app in the background fewer cores. ONNX Runtime's threads wait for each other by
// spinning: with more threads than cores that takes the core from the thread they wait for, and the
// pass was measured 4 to 9 times slower. So no spinning, and no more threads than fast cores now.
inline Ort::Session session(const std::string &path, int threads) {
    Ort::SessionOptions o;
    o.SetIntraOpNumThreads(std::max(1, threads));
    o.AddConfigEntry("session.intra_op.allow_spinning", "0");
    o.SetGraphOptimizationLevel(ORT_ENABLE_ALL);
    return Ort::Session(environment(), path.c_str(), o);
}
template <typename T> Ort::Value tensor(T *data, std::size_t count, const std::vector<std::int64_t> &shape) {
    static const auto memory = Ort::MemoryInfo::CreateCpu(OrtArenaAllocator, OrtMemTypeDefault);
    static T none{};
    return Ort::Value::CreateTensor<T>(memory, count ? data : &none, count, shape.data(), shape.size());
}

class Detector {
public:
    Detector(const std::string &folder, int threads) : path_(folder + "/voices.int8.onnx"), most_(threads), threads_(std::min(threads, fast_cores())), session_(session(path_, threads_)), mel_(true) {}
    // One bit per voice for every 10 ms of [x, x+n) (at most 30 s).
    std::vector<std::uint8_t> run(const float *x, std::size_t n) {
        const std::size_t frames = n / kStep;
        if (!frames) return {};
        // The app may have gone to the background, or come back, since the session was made.
        if (++runs_ % 8 == 0) if (const int now = std::min(most_, fast_cores()); now != threads_) { session_ = session(path_, now); threads_ = now; }
        auto mel = mel_(x, n);
        const std::size_t padded = (frames + kSubsampling - 1) / kSubsampling * kSubsampling;
        mel.resize(padded * kMels, 0.f);
        std::int64_t length = static_cast<std::int64_t>(frames), zero = 0; float none = 0;
        std::array<Ort::Value, 6> in{tensor(mel.data(), mel.size(), {1, static_cast<std::int64_t>(padded), kMels}), tensor(&length, 1, {1}),
            tensor(&none, 0, {1, 0, 512}), tensor(&zero, 1, {1}), tensor(&none, 0, {1, 0, 512}), tensor(&zero, 1, {1})};
        const char *names[] = {"chunk", "chunk_lengths", "spkcache", "spkcache_lengths", "fifo", "fifo_lengths"}, *outs[] = {"preds_hires"};
        const auto out = session_.Run(Ort::RunOptions{nullptr}, names, in.data(), in.size(), outs, 1);
        const float *p = out[0].GetTensorData<float>();
        std::vector<std::uint8_t> mask(frames);
        for (std::size_t f = 0; f < frames; ++f) for (int v = 0; v < kVoices; ++v) if (p[f * kVoices + v] > 0.5f) mask[f] |= static_cast<std::uint8_t>(1u << v);
        return mask;
    }
private:
    std::string path_;
    int most_, threads_, runs_ = 0;
    Ort::Session session_;
    Mel mel_;
};

struct Word { int voice; long long start, end; float sure; std::string text; }; // ms from the start of the stretch

class Reader {
public:
    Reader(const std::string &folder, int threads)
        : encoder_(session(folder + "/encoder.int8.onnx", std::min(threads, fast_cores()))), decoder_(session(folder + "/decoder_joint.onnx", 1)), mel_(false) {
        std::ifstream in(folder + "/vocab.txt");
        for (std::string line; std::getline(in, line);) { const auto cut = line.rfind(' '); if (cut != std::string::npos) vocabulary_.push_back(line.substr(0, cut)); }
        if (vocabulary_.size() < 2) throw std::runtime_error("vocab.txt");
    }
    // The words of every voice in [mask] (one byte per 10 ms, from Detector) with at least half a
    // second of speech. At most 30 s.
    std::vector<Word> run(const float *x, std::size_t n, const std::uint8_t *mask, std::size_t marks) {
        std::vector<Word> words;
        const std::size_t frames = n / kStep, blocks = (n + 1279) / 1280;
        if (frames < 8) return words;
        // Normalised per mel over the stretch, laid out mels × frames.
        const auto raw = mel_(x, n);
        std::vector<float> features(raw.size());
        for (std::size_t m = 0; m < kMels; ++m) {
            double mean = 0; for (std::size_t f = 0; f < frames; ++f) mean += raw[f * kMels + m]; mean /= static_cast<double>(frames);
            double spread = 0; for (std::size_t f = 0; f < frames; ++f) { const double d = raw[f * kMels + m] - mean; spread += d * d; }
            const float scale = static_cast<float>(1.0 / (std::sqrt(spread / static_cast<double>(frames - 1)) + 1e-5));
            for (std::size_t f = 0; f < frames; ++f) features[m * frames + f] = (raw[f * kMels + m] - static_cast<float>(mean)) * scale;
        }
        std::vector<std::pair<int, std::vector<float>>> voices;
        for (int v = 0; v < kVoices; ++v) {
            std::vector<float> on(blocks, 0.f); std::size_t count = 0;
            for (std::size_t b = 0; b < blocks; ++b) {
                for (std::size_t f = b * 8; f < std::min(marks, b * 8 + 8); ++f) if (mask[f] >> v & 1) { on[b] = 1.f; break; }
                count += on[b] > 0;
            }
            if (count * 80 >= 500) voices.push_back({v, std::move(on)});
        }
        std::vector<float> others(blocks);
        for (const auto &[voice, on] : voices) {
            const bool several = voices.size() > 1;
            std::fill(others.begin(), others.end(), 0.f);
            for (const auto &[other, theirs] : voices) if (other != voice) for (std::size_t b = 0; b < blocks; ++b) others[b] = std::max(others[b], theirs[b]);
            decode(features, frames, on, others, several ? 1.f : 0.f, voice, words);
        }
        return words;
    }
private:
    Ort::Session encoder_, decoder_;
    Mel mel_;
    std::vector<std::string> vocabulary_;

    void decode(std::vector<float> &features, std::size_t frames, const std::vector<float> &on, const std::vector<float> &others, float gate, int voice, std::vector<Word> &words) {
        std::int64_t length = static_cast<std::int64_t>(frames); const std::int64_t blocks = static_cast<std::int64_t>(on.size());
        std::array<Ort::Value, 5> in{tensor(features.data(), features.size(), {1, kMels, length}), tensor(&length, 1, {1}),
            tensor(const_cast<float *>(on.data()), on.size(), {1, blocks}), tensor(const_cast<float *>(others.data()), others.size(), {1, blocks}), tensor(&gate, 1, {1})};
        const char *names[] = {"audio_signal", "length", "spk_targets", "bg_spk_targets", "speaker_gate"}, *outs[] = {"outputs"};
        const auto encoded = encoder_.Run(Ort::RunOptions{nullptr}, names, in.data(), in.size(), outs, 1);
        const auto shape = encoded[0].GetTensorTypeAndShapeInfo().GetShape();
        const float *e = encoded[0].GetTensorData<float>();
        const std::size_t width = static_cast<std::size_t>(shape[1]), steps = static_cast<std::size_t>(shape[2]);
        const std::int32_t blank = static_cast<std::int32_t>(vocabulary_.size()) - 1;
        std::vector<float> h(1280, 0.f), c(1280, 0.f), frame(width);
        std::int32_t last = blank, one = 1;
        int emitted = 0; bool open = false; int pieces = 0;
        const char *inputs[] = {"encoder_outputs", "targets", "target_length", "input_states_1", "input_states_2"}, *results[] = {"outputs", "output_states_1", "output_states_2"};
        for (std::size_t t = 0; t < steps;) {
            for (std::size_t i = 0; i < width; ++i) frame[i] = e[i * steps + t];
            std::array<Ort::Value, 5> step{tensor(frame.data(), width, {1, static_cast<std::int64_t>(width), 1}), tensor(&last, 1, {1, 1}), tensor(&one, 1, {1}),
                tensor(h.data(), h.size(), {2, 1, 640}), tensor(c.data(), c.size(), {2, 1, 640})};
            const auto r = decoder_.Run(Ort::RunOptions{nullptr}, inputs, step.data(), step.size(), results, 3);
            const float *logits = r[0].GetTensorData<float>();
            const std::size_t all = r[0].GetTensorTypeAndShapeInfo().GetElementCount(), tokens = vocabulary_.size();
            const auto token = static_cast<std::int32_t>(std::max_element(logits, logits + tokens) - logits);
            const auto skip = static_cast<std::size_t>(std::max_element(logits + tokens, logits + all) - (logits + tokens));
            if (token != blank) {
                double sum = 0; for (std::size_t i = 0; i < tokens; ++i) sum += std::exp(static_cast<double>(logits[i] - logits[token]));
                append(vocabulary_[static_cast<std::size_t>(token)], voice, static_cast<long long>(t) * 80, static_cast<long long>(t + skip) * 80, static_cast<float>(1 / sum), words, open, pieces);
                last = token;
                std::copy_n(r[1].GetTensorData<float>(), h.size(), h.begin()); std::copy_n(r[2].GetTensorData<float>(), c.size(), c.begin());
                ++emitted;
            }
            if (skip > 0) { t += skip; emitted = 0; }
            else if (token == blank || emitted >= 10) { ++t; emitted = 0; }
        }
    }
    // Pieces into words: "▁" opens a word, punctuation does not move its end.
    static void append(std::string piece, int voice, long long start, long long end, float sure, std::vector<Word> &words, bool &open, int &pieces) {
        if (piece.size() > 1 && piece.front() == '<' && piece.back() == '>') return;
        static const std::string mark = "\xE2\x96\x81";
        const bool fresh = piece.rfind(mark, 0) == 0;
        for (auto at = piece.find(mark); at != std::string::npos; at = piece.find(mark)) piece.erase(at, mark.size());
        if (fresh || !open) { words.push_back({voice, start, end, sure, piece}); open = true; pieces = 1; return; }
        Word &w = words.back();
        w.text += piece;
        const bool letters = std::any_of(piece.begin(), piece.end(), [](unsigned char ch) { return ch >= 0x80 || std::isalnum(ch); });
        if (letters || w.text.size() == piece.size()) { w.end = end; w.sure = (w.sure * static_cast<float>(pieces) + sure) / static_cast<float>(pieces + 1); ++pieces; }
    }
};
}
