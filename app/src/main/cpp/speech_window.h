#pragma once
#include <algorithm>
#include <cstddef>

namespace studio {
struct SpeechWindow {
    std::size_t start;
    std::size_t end;
    bool has_voice;
};

// Trim only quiet edges. Keep pauses inside the speech and preserve the
// source-relative sample indices so the caller can emit absolute SRT times.
inline SpeechWindow find_speech_window(const float *pcm, std::size_t count, float threshold) {
    constexpr std::size_t frame = 320;    // 20 ms at 16 kHz
    constexpr std::size_t padding = 12800; // 800 ms on each side of speech
    std::size_t first = count;
    std::size_t last = 0;
    const double floor = static_cast<double>(threshold) * threshold;
    for (std::size_t offset = 0; offset < count; offset += frame) {
        const std::size_t end = std::min(count, offset + frame);
        double energy = 0;
        for (std::size_t i = offset; i < end; ++i) {
            energy += static_cast<double>(pcm[i]) * pcm[i];
        }
        if (energy >= floor * (end - offset)) {
            first = std::min(first, offset);
            last = end;
        }
    }
    if (last == 0) return {0, 0, false};
    return {first > padding ? first - padding : 0, std::min(count, last + padding), true};
}

inline int fast_audio_context(std::size_t sample_count, int model_context) {
    constexpr std::size_t samples_per_position = 320; // Whisper encoder: 20 ms per position
    constexpr int margin = 100;                      // 2 seconds beyond the last sample
    constexpr int increment = 50;
    const int positions = static_cast<int>((sample_count + samples_per_position - 1) / samples_per_position);
    const int padded = ((positions + margin + increment - 1) / increment) * increment;
    return std::min(model_context, std::max(300, padded));
}
}
