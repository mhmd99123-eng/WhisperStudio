#pragma once
// Speech enhancement applied before recognition. Everything runs on 16 kHz
// mono float and keeps sample positions unchanged, so timestamps stay exact.
#include "speech_window.h"
#include <algorithm>
#include <cmath>
#include <complex>
#include <functional>
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <utility>
#include <vector>

namespace studio {

// 2nd-order Butterworth high-pass: removes hum, wind and handling rumble that
// carry no speech information below ~80 Hz.
inline void highpass(float *x, std::size_t n, float cutoff = 80.f, float rate = 16000.f) {
    const double w = 2 * M_PI * cutoff / rate, c = std::cos(w), s = std::sin(w), alpha = s / std::sqrt(2.0);
    const double a0 = 1 + alpha;
    const double b0 = (1 + c) / 2 / a0, b1 = -(1 + c) / a0, b2 = (1 + c) / 2 / a0, a1 = -2 * c / a0, a2 = (1 - alpha) / a0;
    double x1 = 0, x2 = 0, y1 = 0, y2 = 0;
    for (std::size_t i = 0; i < n; ++i) {
        const double y = b0 * x[i] + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2;
        x2 = x1; x1 = x[i]; y2 = y1; y1 = y;
        x[i] = static_cast<float>(y);
    }
}

// Upward compressor (AGC): 20 ms RMS, fast attack, slow release, bounded gain,
// hard limiter. Raises quiet and whispered passages towards normal speech.
inline void compress(float *x, std::size_t n, float target = 0.09f, float max_gain = 12.f, int rate = 16000) {
    std::vector<double> sum(n + 1, 0);
    for (std::size_t i = 0; i < n; ++i) sum[i + 1] = sum[i] + double(x[i]) * x[i];
    float gain = 1;
    const std::size_t half = static_cast<std::size_t>(rate / 100);           // 10 ms each side
    const float attack = 0.02f * 16000.f / rate, release = 0.001f * 16000.f / rate;
    for (std::size_t i = 0; i < n; ++i) {
        const std::size_t a = i > half ? i - half : 0, z = std::min(n, i + half + 1);
        const float rms = static_cast<float>(std::sqrt((sum[z] - sum[a]) / double(z - a)));
        const float desired = rms < 0.00005f ? 1.f : std::clamp(target / rms, 1.f, max_gain);
        gain += (desired - gain) * (desired < gain ? attack : release);
        x[i] = std::clamp(x[i] * gain, -0.98f, 0.98f);
    }
}

// Whisper boost for recognition. The upward compressor above follows the level every 20 ms:
// inside normal speech it lifts each gap between syllables, and the music or the other voice
// there, up to the voice, which flattens what the model listens for (a diagnosis on a film:
// 7 words heard plainly, 2 boosted). Here the window is first levelled as a whole (like
// normalize), and only stretches clearly quieter than its loud speech (by 12 dB, judged over
// 400 ms) are raised, towards 6 dB under it, and only where they stand above the background
// (6 dB over the quietest 5% of frames). Loud speech, and pauses that hold only background, keep the
// window's single gain. Gain changes glide (30 ms up, 250 ms down) so words are not chopped.
// A tuning value: fixed in the app; the Linux engine harness may set it from the environment
// so a measurement can compare several values without rebuilding.
inline float tuned(const char *name, float fallback) {
#ifdef WS_HARNESS
    if (const char *v = std::getenv(name)) return std::strtof(v, nullptr);
#else
    (void)name;
#endif
    return fallback;
}

inline void smart_boost(float *x, std::size_t n, float target = 0.1f, float max_extra = 10.f, int rate = 16000) {
    static const float quiet = tuned("WS_SB_QUIET", 0.25f), above = tuned("WS_SB_ABOVE", 2.f), reach = tuned("WS_SB_REACH", 0.5f), fast = tuned("WS_SB_FAST", 0.f);
    constexpr std::size_t frame = 320;
    std::vector<float> levels;
    for (std::size_t o = 0; o + frame <= n; o += frame) {
        double e = 0; for (std::size_t k = 0; k < frame; ++k) e += double(x[o + k]) * x[o + k];
        levels.push_back(static_cast<float>(std::sqrt(e / frame)));
    }
    if (levels.empty()) return;
    std::vector<float> sorted = levels;
    std::sort(sorted.begin(), sorted.end());
    const float loud = sorted[sorted.size() * 9 / 10], background = sorted[sorted.size() / 20];
    if (loud < 1e-5f) return;
    const float base = std::clamp(target / loud, 0.5f, 8.f);
    // Slow level: 400 ms around each frame.
    const std::size_t span = static_cast<std::size_t>(rate) * 2 / 10 / frame;  // 200 ms each side, in frames
    std::vector<double> sum(levels.size() + 1, 0);
    for (std::size_t i = 0; i < levels.size(); ++i) sum[i + 1] = sum[i] + double(levels[i]) * levels[i];
    std::vector<float> extra(levels.size(), 1.f);
    for (std::size_t i = 0; i < levels.size(); ++i) {
        const std::size_t a = i > span ? i - span : 0, z = std::min(levels.size(), i + span + 1);
        const float slow = static_cast<float>(std::sqrt((sum[z] - sum[a]) / double(z - a)));
        if (slow < loud * quiet && slow > background * above && slow > 1e-6f) extra[i] = std::clamp(loud * reach / slow, 1.f, max_extra);
    }
    // Glide per sample in dB: up quickly, down slowly.
    const float up = 1.f - std::exp(-1.f / (0.03f * rate)), down = 1.f - std::exp(-1.f / (0.25f * rate));
    float g = 0.f; // dB of extra gain
    for (std::size_t i = 0; i < n; ++i) {
        const std::size_t f = std::min(levels.size() - 1, i / frame);
        const float want = 20.f * std::log10(extra[f]);
        g += (want - g) * (want > g ? up : down);
        x[i] = std::clamp(x[i] * base * std::pow(10.f, g / 20.f), -0.98f, 0.98f);
    }
    if (fast > 1.f) compress(x, n, 0.09f, fast, rate);
}

// One gain for the whole window so the loudest speech sits near -20 dBFS RMS.
inline void normalize(float *x, std::size_t n, float target = 0.1f, float max_gain = 8.f) {
    constexpr std::size_t frame = 320;
    std::vector<float> levels;
    for (std::size_t o = 0; o + frame <= n; o += frame) {
        double e = 0; for (std::size_t k = 0; k < frame; ++k) e += double(x[o + k]) * x[o + k];
        levels.push_back(static_cast<float>(std::sqrt(e / frame)));
    }
    if (levels.empty()) return;
    std::sort(levels.begin(), levels.end());
    const float loud = levels[levels.size() * 9 / 10];
    if (loud < 1e-5f) return;
    const float g = std::clamp(target / loud, 0.5f, max_gain);
    for (std::size_t i = 0; i < n; ++i) x[i] = std::clamp(x[i] * g, -0.98f, 0.98f);
}

// RMS of [from, to).
inline float rms(const float *x, std::size_t from, std::size_t to) {
    if (to <= from) return 0;
    double e = 0; for (std::size_t i = from; i < to; ++i) e += double(x[i]) * x[i];
    return static_cast<float>(std::sqrt(e / double(to - from)));
}

// Background level: a low percentile (default 30th) of 20 ms frame RMS outside detected speech.
inline float noise_floor(const float *x, std::size_t total, const std::vector<SpeechWindow> &speech, int percent = 30) {
    constexpr std::size_t frame = 320;
    std::vector<float> levels;
    std::size_t next = 0;
    // Sample at most ~20k frames spread over the file.
    const std::size_t step = std::max<std::size_t>(frame, (total / 20000) / frame * frame);
    for (std::size_t o = 0; o + frame <= total; o += step) {
        while (next < speech.size() && speech[next].end <= o) ++next;
        if (next < speech.size() && speech[next].start < o + frame) continue;
        levels.push_back(rms(x, o, o + frame));
    }
    if (levels.size() < 10) return 0.0005f;
    std::sort(levels.begin(), levels.end());
    return std::max(0.00005f, levels[levels.size() * static_cast<std::size_t>(std::clamp(percent, 0, 99)) / 100]);
}

// Stretches clearly louder than the background: 30 ms frames with hum filtered out, RMS at
// least factor x the background (10th percentile of the frames, digital silence ignored), gaps
// under 300 ms joined, pieces under 250 ms dropped. Catches a voice the speech model rejects
// (whispers, speech under noise) and times cues where it found none.
inline std::vector<SpeechWindow> loud_regions(const float *x, std::size_t total, float factor) {
    constexpr std::size_t frame = 480, joinGap = 4800, minimum = 4000;
    std::vector<float> level(total / frame);
    // One-pole high-pass (~100 Hz) carried across frames.
    float prevIn = 0.f, prevOut = 0.f;
    constexpr float a = 0.96f;
    for (std::size_t f = 0; f < level.size(); ++f) {
        double e = 0;
        for (std::size_t i = f * frame, z = i + frame; i < z; ++i) {
            const float y = a * (prevOut + x[i] - prevIn);
            prevIn = x[i]; prevOut = y; e += double(y) * y;
        }
        level[f] = static_cast<float>(std::sqrt(e / frame));
    }
    std::vector<float> sorted;
    for (float v : level) if (v > 1e-6f) sorted.push_back(v);
    std::vector<SpeechWindow> out;
    if (sorted.size() < 20) return out;
    std::nth_element(sorted.begin(), sorted.begin() + static_cast<long>(sorted.size() / 10), sorted.end());
    const float limit = std::max(sorted[sorted.size() / 10], 1e-5f) * factor;
    std::size_t runStart = total, lastLoud = 0;
    for (std::size_t f = 0; f < level.size(); ++f) {
        const std::size_t o = f * frame;
        if (level[f] >= limit) { if (runStart == total) runStart = o; lastLoud = o + frame; }
        else if (runStart != total && o >= lastLoud + joinGap) {
            if (lastLoud - runStart >= minimum) out.push_back({runStart, lastLoud, true});
            runStart = total;
        }
    }
    if (runStart != total && lastLoud - runStart >= minimum) out.push_back({runStart, lastLoud, true});
    return out;
}

// --- STFT noise reduction (Wiener-style spectral gating) ---------------------
constexpr int kFft = 512, kHop = 256, kBins = kFft / 2 + 1;

inline void fft(std::vector<std::complex<float>> &a, bool inverse) {
    const int n = static_cast<int>(a.size());
    for (int i = 1, j = 0; i < n; ++i) {
        int bit = n >> 1;
        for (; j & bit; bit >>= 1) j ^= bit;
        j ^= bit;
        if (i < j) std::swap(a[i], a[j]);
    }
    for (int len = 2; len <= n; len <<= 1) {
        const float angle = 2 * static_cast<float>(M_PI) / len * (inverse ? 1 : -1);
        const std::complex<float> wl(std::cos(angle), std::sin(angle));
        for (int i = 0; i < n; i += len) {
            std::complex<float> w(1);
            for (int j = 0; j < len / 2; ++j) {
                const auto u = a[i + j], v = a[i + j + len / 2] * w;
                a[i + j] = u + v; a[i + j + len / 2] = u - v; w *= wl;
            }
        }
    }
    if (inverse) for (auto &v : a) v /= static_cast<float>(n);
}

inline const std::vector<float> &sqrt_hann() {
    static const std::vector<float> w = [] {
        std::vector<float> v(kFft);
        for (int i = 0; i < kFft; ++i) v[i] = static_cast<float>(std::sqrt(0.5 - 0.5 * std::cos(2 * M_PI * i / kFft)));
        return v;
    }();
    return w;
}

// Dialogue from a stereo mix: dialogue sits in the middle (the same in both channels), music
// and effects are spread across them. Per STFT bin, the similarity of left and right (smoothed
// over a few frames) decides how much of the middle (L+R)/2 is kept: all of it where the two
// channels agree, down to [floor] where they differ. Centred sound comes out exactly like the
// plain average, so a whisper in the middle is never lowered. Streams: push() as audio comes,
// finish() at the end (or at a gap); exactly as many samples come out as went in.
class CentreExtractor {
public:
    using Emit = std::function<void(const float *, int)>;
    explicit CentreExtractor(float floor = 0.3f) : floor_(floor) { reset(); }
    void reset() {
        l_.clear(); r_.clear(); ola_.assign(kFft, 0.f);
        pll_.assign(kBins, 0.f); prr_.assign(kBins, 0.f); plr_.assign(kBins, {0.f, 0.f});
        l_.resize(kHop, 0.f); r_.resize(kHop, 0.f); // one hop of silence first: every sample gets two frames
        skip_ = kHop; pushed_ = 0; emitted_ = 0;
    }
    // [lr]: interleaved left/right, [frames] pairs.
    void push(const float *lr, int frames, const Emit &emit) {
        for (int i = 0; i < frames; ++i) { l_.push_back(lr[2 * i]); r_.push_back(lr[2 * i + 1]); }
        pushed_ += frames;
        run(emit);
    }
    void finish(const Emit &emit) {
        l_.resize(l_.size() + kFft, 0.f); r_.resize(r_.size() + kFft, 0.f);
        run(emit);
        reset();
    }
private:
    void run(const Emit &emit) {
        const auto &win = sqrt_hann();
        std::vector<std::complex<float>> a(kFft), b(kFft);
        while (l_.size() >= static_cast<std::size_t>(kFft) && emitted_ < pushed_) {
            for (int i = 0; i < kFft; ++i) { a[i] = l_[i] * win[i]; b[i] = r_[i] * win[i]; }
            fft(a, false); fft(b, false);
            for (int k = 0; k < kBins; ++k) {
                const float al = 0.5f;
                pll_[k] = al * pll_[k] + (1 - al) * std::norm(a[k]);
                prr_[k] = al * prr_[k] + (1 - al) * std::norm(b[k]);
                plr_[k] = al * plr_[k] + (1 - al) * a[k] * std::conj(b[k]);
                // 1 where left and right agree in level and phase (the middle); 0 or less
                // where they differ (one side only, out of phase, spread by reverb).
                const float sim = std::max(0.f, 2 * plr_[k].real() / (pll_[k] + prr_[k] + 1e-12f));
                const float g = floor_ + (1 - floor_) * std::min(1.f, sim * sim);
                a[k] = 0.5f * (a[k] + b[k]) * g;
            }
            for (int k = kBins; k < kFft; ++k) a[k] = std::conj(a[kFft - k]);
            fft(a, true);
            for (int i = 0; i < kFft; ++i) ola_[i] += a[i].real() * win[i];
            // The first hop is now complete.
            int from = std::min(skip_, kHop); skip_ -= from;
            const int64_t room = pushed_ - emitted_;
            const int count = static_cast<int>(std::min<int64_t>(kHop - from, room));
            if (count > 0) { emit(ola_.data() + from, count); emitted_ += count; }
            std::copy(ola_.begin() + kHop, ola_.end(), ola_.begin());
            std::fill(ola_.end() - kHop, ola_.end(), 0.f);
            l_.erase(l_.begin(), l_.begin() + kHop); r_.erase(r_.begin(), r_.begin() + kHop);
        }
    }
    float floor_;
    std::vector<float> l_, r_, ola_, pll_, prr_;
    std::vector<std::complex<float>> plr_;
    int skip_ = 0;
    int64_t pushed_ = 0, emitted_ = 0;
};

// Average noise power spectrum from non-speech parts of the file.
inline std::vector<float> noise_profile(const float *x, std::size_t total, const std::vector<SpeechWindow> &speech) {
    std::vector<float> psd(kBins, 0.f);
    const auto &win = sqrt_hann();
    std::vector<std::complex<float>> buf(kFft);
    int frames = 0;
    std::size_t next = 0;
    const std::size_t step = std::max<std::size_t>(kFft, (total / 3000) / kHop * kHop);
    for (std::size_t o = 0; o + kFft <= total; o += step) {
        while (next < speech.size() && speech[next].end <= o) ++next;
        if (next < speech.size() && speech[next].start < o + kFft) continue;
        for (int i = 0; i < kFft; ++i) buf[i] = x[o + i] * win[i];
        fft(buf, false);
        for (int k = 0; k < kBins; ++k) psd[k] += std::norm(buf[k]);
        ++frames;
    }
    if (frames < 8) return {};
    for (auto &p : psd) p /= static_cast<float>(frames);
    return psd;
}

// Suppresses stationary background noise. Gains are smoothed over time and
// floored so speech is never gated hard, which keeps artefacts (that can hurt
// recognition more than the noise itself) low.
inline void denoise(float *x, std::size_t n, const std::vector<float> &noise, float strength = 1.5f, float floor = 0.15f) {
    if (noise.size() != static_cast<std::size_t>(kBins) || n < static_cast<std::size_t>(kFft)) return;
    const auto &win = sqrt_hann();
    std::vector<float> out(n + kFft, 0.f), gain(kBins, 1.f);
    std::vector<std::complex<float>> buf(kFft);
    for (std::size_t o = 0; o < n; o += kHop) {
        for (int i = 0; i < kFft; ++i) buf[i] = (o + i < n ? x[o + i] : 0.f) * win[i];
        fft(buf, false);
        for (int k = 0; k < kBins; ++k) {
            const float power = std::norm(buf[k]) + 1e-12f;
            const float g = std::max(floor, 1.f - strength * noise[k] / power);
            gain[k] = 0.6f * gain[k] + 0.4f * g;
            buf[k] *= gain[k];
            if (k > 0 && k < kFft / 2) buf[kFft - k] = std::conj(buf[k]);
        }
        fft(buf, true);
        for (int i = 0; i < kFft; ++i) out[o + i] += buf[i].real() * win[i];
    }
    for (std::size_t i = 0; i < n; ++i) x[i] = std::clamp(out[i], -0.98f, 0.98f);
}

// Noise print without a speech map: the quietest fifth of frames sampled over the
// file (digital silence skipped), e.g. when only a chosen stretch is transcribed.
inline std::vector<float> quiet_noise_profile(const float *x, std::size_t total) {
    std::vector<std::pair<float, std::size_t>> frames;
    const std::size_t step = std::max<std::size_t>(kFft, (total / 4000) / kHop * kHop);
    for (std::size_t o = 0; o + kFft <= total; o += step) {
        const float level = rms(x, o, o + kFft);
        if (level > 1e-6f) frames.push_back({level, o});
    }
    if (frames.size() < 20) return {};
    std::sort(frames.begin(), frames.end());
    const std::size_t take = std::max<std::size_t>(8, frames.size() / 5);
    const auto &win = sqrt_hann();
    std::vector<float> psd(kBins, 0.f);
    std::vector<std::complex<float>> buf(kFft);
    for (std::size_t f = 0; f < take; ++f) {
        for (int i = 0; i < kFft; ++i) buf[i] = x[frames[f].second + i] * win[i];
        fft(buf, false);
        for (int k = 0; k < kBins; ++k) psd[k] += std::norm(buf[k]) / static_cast<float>(take);
    }
    return psd;
}

// Audio preparation, combinable: any non-zero value removes hum and evens out the
// level; Boost raises whispers and distant speech hard; Denoise removes steady
// background noise (fan, AC, traffic) using the noise print.
// EnhanceStrong (with EnhanceBoost): the old strong boost (20 ms compressor) instead of the
// smart one. Kept out of EnhanceMask: it only changes how EnhanceBoost raises.
enum Enhance { EnhanceNone = 0, EnhanceOn = 1, EnhanceBoost = 2, EnhanceDenoise = 4, EnhanceMask = 7, EnhanceStrong = 8 };

// The chain applied to one transcription window (in place).
inline void enhance(std::vector<float> &x, int flags, const std::vector<float> &noise) {
    if ((flags & EnhanceMask) == EnhanceNone || x.empty()) return;
    highpass(x.data(), x.size());
    if ((flags & EnhanceDenoise) && !noise.empty()) denoise(x.data(), x.size(), noise);
    if ((flags & EnhanceBoost) && (flags & EnhanceStrong)) compress(x.data(), x.size(), 0.09f, 12.f);
    else if (flags & EnhanceBoost) smart_boost(x.data(), x.size());
    else if (flags & EnhanceDenoise) compress(x.data(), x.size(), 0.08f, 4.f);
    else normalize(x.data(), x.size());
}

// How much a stretch sounds like someone talking, whatever else plays (0..1): the 1-5 kHz band,
// where whispers and consonants live and music is thinner, is followed in 10 ms frames; talk
// moves there at syllable speed (2-9 changes a second). The share of that movement.
inline float voice_score(const float *x, std::size_t n) {
    constexpr std::size_t hop = 160;
    const std::size_t frames = n / hop;
    if (frames < 40) return 0.f;
    std::vector<float> env(frames);
    // Two one-pole high-passes at ~1 kHz and a low-pass at ~5 kHz.
    float l1 = 0, l2 = 0, lp = 0;
    const float ah = 1.f - std::exp(-2.f * 3.14159265f * 1000.f / 16000.f), al = 1.f - std::exp(-2.f * 3.14159265f * 5000.f / 16000.f);
    for (std::size_t f = 0; f < frames; ++f) {
        double e = 0;
        for (std::size_t i = f * hop; i < (f + 1) * hop; ++i) {
            l1 += ah * (x[i] - l1); const float h1 = x[i] - l1;
            l2 += ah * (h1 - l2); const float h2 = h1 - l2;
            lp += al * (h2 - lp);
            e += static_cast<double>(lp) * lp;
        }
        env[f] = 10.f * std::log10(static_cast<float>(e / hop) + 1e-10f);
    }
    double mean = 0; for (float v : env) mean += v; mean /= frames;
    double all = 0; for (float &v : env) { v -= static_cast<float>(mean); all += static_cast<double>(v) * v; }
    if (all < 1e-6) return 0.f;
    // Energy of the envelope between 2 and 9 Hz against its whole (DFT bins, Hann-weighted).
    double band = 0, whole = 1e-9;
    const double seconds = frames * 0.01;
    for (int k = 1; k / seconds <= 25.0; ++k) {
        double re = 0, im = 0;
        for (std::size_t f = 0; f < frames; ++f) {
            const double w = 0.5 - 0.5 * std::cos(2 * 3.14159265358979 * f / frames), a = 2 * 3.14159265358979 * k * f / frames;
            re += w * env[f] * std::cos(a); im -= w * env[f] * std::sin(a);
        }
        const double p = re * re + im * im, hz = k / seconds;
        whole += p; if (hz >= 2.0 && hz <= 9.0) band += p;
    }
    return static_cast<float>(band / whole);
}
}
