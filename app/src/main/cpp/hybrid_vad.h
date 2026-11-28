#pragma once
#include "speech_window.h"
#include <atomic>
#include <cmath>

namespace studio {
// Candidate regions only. Measure short-time energy in three bands and changes of their
// envelopes. A sustained tone or stationary background alone is weak evidence of speech.
inline std::vector<SpeechWindow> hybrid_activity(const float *pcm, size_t count,
        const std::vector<float> &probabilities, const std::atomic<bool> &cancelled) {
    std::vector<SpeechWindow> result;
    constexpr size_t frame = 320;
    float bass = 0, lowpass = 0, floor = 0.0002f, previous = 0, previousRatio = 0;
    float modulation = 0;
    size_t start = 0, last = 0, hits = 0;
    auto finish = [&] {
        if (hits >= 3) result.push_back({start, last, true});
        hits = 0;
    };
    for (size_t i = 0; i < count && !cancelled; i += frame) {
        const size_t end = std::min(count, i + frame);
        double energy = 0, band = 0, high = 0;
        for (size_t j = i; j < end; ++j) {
            const float x = pcm[j];
            bass += 0.07f * (x - bass);       // ~185 Hz at 16 kHz
            lowpass += 0.70f * (x - lowpass); // ~3.5 kHz
            energy += x*x;
            band += (lowpass-bass)*(lowpass-bass);
            high += (x-lowpass)*(x-lowpass);
        }
        const float level = std::sqrt(energy / (end - i));
        const float ratio = static_cast<float>(band / (energy + 1e-12));
        const float change = std::abs(level - previous) / (level + previous + 1e-6f);
        modulation = 0.78f * modulation + 0.22f * (change + std::abs(ratio - previousRatio));
        previous = level; previousRatio = ratio;
        floor += (level < floor ? 0.12f : 0.0015f) * (level - floor);
        const float p = i / 512 < probabilities.size() ? probabilities[i / 512] : 0;
        const bool spectral = ratio > 0.13f && high < 0.45 * energy && modulation > 0.035f;
        if (level > std::max(0.00006f, floor * 1.25f) && (spectral || p >= 0.13f)) {
            if (!hits) start = i;
            ++hits; last = end;
        } else if (hits && i >= last + 5 * frame) finish();
    }
    finish();
    return result;
}
}
