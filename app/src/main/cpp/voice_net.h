#pragma once
// FireRedVAD (Xiaohongshu, Apache-2.0): a small DFSMN that hears whispers and quiet voices under
// music, where Silero's posterior stays near zero. Plain C++, no runtime: 80-bin Kaldi filter
// bank, 8 memory blocks, one probability per 10 ms. The weights (tools/voice_net.py makes the
// file from the published checkpoint) are linked into the library.
#include "dsp.h"
#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <complex>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <thread>
#include <vector>

#if defined(__GNUC__) || defined(__clang__)
#define STUDIO_RESTRICT __restrict__
#else
#define STUDIO_RESTRICT
#endif

namespace studio {
class VoiceNet {
public:
    static constexpr std::size_t kHop = 160, kFrame = 400;
    // [data]: "VNET", version, then the arrays in the order read below, little-endian floats.
    VoiceNet(const unsigned char *data, std::size_t bytes) {
        if (!data || bytes < 8 || std::memcmp(data, "VNET", 4) != 0) return;
        cursor_ = data + 8; end_ = data + bytes;
        take(mean_, kMel); take(scale_, kMel);
        take(in1_, kHidden * kMel); take(in1b_, kHidden); take(in2_, kProj * kHidden); take(in2b_, kProj);
        for (auto &b : blocks_) {
            if (&b != &blocks_[0]) { take(b.up, kHidden * kProj); take(b.upb, kHidden); take(b.down, kProj * kHidden); }
            take(b.back, kProj * kOrder); take(b.ahead, kProj * kOrder);
        }
        take(last_, kHidden * kProj); take(lastb_, kHidden); take(out_, kHidden); take(outb_, 1);
        ready_ = ok_ && cursor_ == end_;
        makeMel();
    }
    explicit operator bool() const { return ready_; }

    // One speech probability per 10 ms frame of [x, x+n) (16 kHz, -1..1). Long audio is cut into
    // pieces that overlap by the network's whole reach, so the result does not depend on the cut.
    std::vector<float> run(const float *x, std::size_t n, int threads, const std::atomic<bool> &cancelled) const {
        if (!ready_ || n < kFrame) return {};
        const std::size_t frames = 1 + (n - kFrame) / kHop;
        std::vector<float> result(frames, 0.f);
        constexpr std::size_t piece = 2000, reach = kBlocks * kOrder;
        const std::size_t pieces = (frames + piece - 1) / piece;
        std::atomic<std::size_t> next{0};
        auto work = [&] {
            for (std::size_t k; !cancelled && (k = next++) < pieces;) {
                const std::size_t a = k * piece, z = std::min(frames, a + piece);
                const std::size_t from = a > reach ? a - reach : 0, to = std::min(frames, z + reach);
                std::vector<float> p = forward(features(x + from * kHop, to - from), to - from);
                std::copy(p.begin() + static_cast<std::ptrdiff_t>(a - from), p.begin() + static_cast<std::ptrdiff_t>(z - from), result.begin() + static_cast<std::ptrdiff_t>(a));
            }
        };
        std::vector<std::thread> pool;
        for (int t = 1; t < threads && static_cast<std::size_t>(t) < pieces; ++t) pool.emplace_back(work);
        work();
        for (auto &t : pool) t.join();
        return result;
    }

private:
    static constexpr std::size_t kMel = 80, kHidden = 256, kProj = 128, kOrder = 20, kBlocks = 8, kFft = 512;
    struct Block { std::vector<float> up, upb, down, back, ahead; };
    std::vector<float> mean_, scale_, in1_, in1b_, in2_, in2b_, last_, lastb_, out_, outb_;
    std::array<Block, kBlocks> blocks_;
    struct Bin { std::size_t first = 0; std::vector<float> weight; };
    std::array<Bin, kMel> mel_;
    std::array<float, kFrame> window_{};
    const unsigned char *cursor_ = nullptr, *end_ = nullptr;
    bool ok_ = true, ready_ = false;

    void take(std::vector<float> &to, std::size_t count) {
        if (!ok_ || static_cast<std::size_t>(end_ - cursor_) < count * sizeof(float)) { ok_ = false; return; }
        to.resize(count); std::memcpy(to.data(), cursor_, count * sizeof(float)); cursor_ += count * sizeof(float);
    }
    static float toMel(float hz) { return 1127.f * std::log(1.f + hz / 700.f); }
    void makeMel() {
        for (std::size_t i = 0; i < kFrame; ++i)
            window_[i] = std::pow(0.5f - 0.5f * std::cos(2.f * 3.14159265358979f * static_cast<float>(i) / (kFrame - 1)), 0.85f);
        const float low = toMel(20.f), step = (toMel(8000.f) - low) / (kMel + 1);
        for (std::size_t m = 0; m < kMel; ++m) {
            const float left = low + step * static_cast<float>(m), centre = left + step, right = centre + step;
            for (std::size_t k = 0; k < kFft / 2; ++k) {
                const float v = toMel(16000.f / kFft * static_cast<float>(k));
                if (v <= left || v >= right) continue;
                if (mel_[m].weight.empty()) mel_[m].first = k;
                mel_[m].weight.push_back(v <= centre ? (v - left) / step : (right - v) / step);
            }
        }
    }
    std::vector<float> features(const float *x, std::size_t frames) const {
        std::vector<float> result(frames * kMel);
        std::vector<std::complex<float>> spectrum(kFft);
        std::array<float, kFrame> s{};
        for (std::size_t f = 0; f < frames; ++f) {
            const float *p = x + f * kHop;
            float mean = 0; for (std::size_t i = 0; i < kFrame; ++i) { s[i] = p[i] * 32768.f; mean += s[i]; }
            mean /= kFrame; for (float &v : s) v -= mean;
            for (std::size_t i = kFrame - 1; i > 0; --i) s[i] -= 0.97f * s[i - 1];
            s[0] -= 0.97f * s[0];
            for (std::size_t i = 0; i < kFft; ++i) spectrum[i] = i < kFrame ? std::complex<float>(s[i] * window_[i], 0.f) : std::complex<float>();
            fft(spectrum, false);
            float *to = &result[f * kMel];
            for (std::size_t m = 0; m < kMel; ++m) {
                float e = 0; const Bin &b = mel_[m];
                for (std::size_t k = 0; k < b.weight.size(); ++k) e += b.weight[k] * std::norm(spectrum[b.first + k]);
                to[m] = (std::log(std::max(e, 1.1920929e-07f)) - mean_[m]) * scale_[m];
            }
        }
        return result;
    }
    // y = x * w' + b for every frame ([w]: in × out, so the inner loop runs over the outputs).
    static std::vector<float> dense(const std::vector<float> &x, std::size_t frames, std::size_t in, const std::vector<float> &w, const float *bias, std::size_t out, bool relu) {
        std::vector<float> y(frames * out);
        for (std::size_t f = 0; f < frames; ++f) {
            float *STUDIO_RESTRICT to = &y[f * out]; const float *from = &x[f * in];
            if (bias) std::copy(bias, bias + out, to);
            for (std::size_t i = 0; i + 4 <= in; i += 4) {
                const float a = from[i], b = from[i + 1], c = from[i + 2], d = from[i + 3];
                if (a == 0.f && b == 0.f && c == 0.f && d == 0.f) continue;
                const float *STUDIO_RESTRICT p = &w[i * out], *STUDIO_RESTRICT q = p + out, *STUDIO_RESTRICT r = q + out, *STUDIO_RESTRICT s = r + out;
                for (std::size_t o = 0; o < out; ++o) to[o] += a * p[o] + b * q[o] + c * r[o] + d * s[o];
            }
            if (relu) for (std::size_t o = 0; o < out; ++o) to[o] = std::max(0.f, to[o]);
        }
        return y;
    }
    // Memory: the frame itself, the 19 before it and itself again ([back]), the 20 after it.
    static std::vector<float> memory(const std::vector<float> &x, std::size_t frames, const Block &b) {
        std::vector<float> y = x;
        for (std::size_t f = 0; f < frames; ++f) {
            float *STUDIO_RESTRICT to = &y[f * kProj];
            for (std::size_t k = 0; k < kOrder; ++k) {
                if (f + k >= kOrder - 1) {
                    const float *STUDIO_RESTRICT s = &x[(f + k - (kOrder - 1)) * kProj], *STUDIO_RESTRICT w = &b.back[k * kProj];
                    for (std::size_t c = 0; c < kProj; ++c) to[c] += s[c] * w[c];
                }
                if (f + 1 + k < frames) {
                    const float *STUDIO_RESTRICT s = &x[(f + 1 + k) * kProj], *STUDIO_RESTRICT w = &b.ahead[k * kProj];
                    for (std::size_t c = 0; c < kProj; ++c) to[c] += s[c] * w[c];
                }
            }
        }
        return y;
    }
    std::vector<float> forward(std::vector<float> x, std::size_t frames) const {
        x = dense(x, frames, kMel, in1_, in1b_.data(), kHidden, true);
        x = memory(dense(x, frames, kHidden, in2_, in2b_.data(), kProj, true), frames, blocks_[0]);
        for (std::size_t k = 1; k < kBlocks; ++k) {
            const Block &b = blocks_[k];
            auto y = memory(dense(dense(x, frames, kProj, b.up, b.upb.data(), kHidden, true), frames, kHidden, b.down, nullptr, kProj, false), frames, b);
            for (std::size_t i = 0; i < x.size(); ++i) x[i] += y[i];
        }
        x = dense(x, frames, kProj, last_, lastb_.data(), kHidden, true);
        std::vector<float> p(frames);
        for (std::size_t f = 0; f < frames; ++f) {
            float v = outb_[0]; for (std::size_t i = 0; i < kHidden; ++i) v += x[f * kHidden + i] * out_[i];
            p[f] = 1.f / (1.f + std::exp(-v));
        }
        return p;
    }
};

// First and last ms of talk in what [VoiceNet::run] gave; false when nobody talks for 0.2 s.
inline bool voice_span(const std::vector<float> &voice, long &first, long &last) {
    constexpr std::size_t smooth = 15; // 150 ms, centred
    float sum = 0; long count = 0; bool any = false;
    for (std::size_t i = 0; i < voice.size(); ++i) {
        sum += voice[i];
        if (i >= smooth) sum -= voice[i - smooth];
        if (i + 1 < smooth || sum / smooth <= 0.4f) continue;
        const long middle = static_cast<long>(i - smooth / 2);
        if (!any) first = middle * 10;
        any = true; last = (middle + 1) * 10; ++count;
    }
    return count >= 20;
}

}
