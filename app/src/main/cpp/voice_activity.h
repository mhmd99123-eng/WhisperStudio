#pragma once

#include "speech_window.h"
#include <whisper.h>
#include <cmath>
#include <memory>
#include <optional>
#include <vector>

namespace studio {
using VadModel = std::unique_ptr<whisper_vad_context, decltype(&whisper_vad_free)>;

inline VadModel load_vad(const char *path) {
    auto settings = whisper_vad_default_context_params();
    settings.n_threads = 1;
    settings.use_gpu = false;
    return VadModel(path && *path ? whisper_vad_init_from_file_with_params(path, settings) : nullptr,
                    whisper_vad_free);
}

inline std::optional<std::vector<SpeechWindow>> detect_speech(
    whisper_vad_context *model, const float *pcm, std::size_t count, int sensitivity) {
    if (!model) return std::nullopt;

    constexpr float thresholds[] = {0.65f, 0.45f, 0.25f};
    auto options = whisper_vad_default_params();
    options.threshold = thresholds[sensitivity];
    options.min_speech_duration_ms = 130;
    options.min_silence_duration_ms = 300;
    options.speech_pad_ms = 500;
    auto segments = std::unique_ptr<whisper_vad_segments, decltype(&whisper_vad_free_segments)>(
        whisper_vad_segments_from_samples(model, options, pcm, static_cast<int>(count)),
        whisper_vad_free_segments);
    if (!segments) return std::nullopt;

    std::vector<SpeechWindow> ranges;
    // Keep short gaps between phrases for context; only avoid long pauses.
    constexpr std::size_t join_gap = 3 * WHISPER_SAMPLE_RATE;
    const auto sample = [count](float centiseconds) {
        return static_cast<std::size_t>(std::clamp(
            std::llround(centiseconds * (WHISPER_SAMPLE_RATE / 100.0)),
            0LL, static_cast<long long>(count)));
    };
    for (int i = 0, n = whisper_vad_segments_n_segments(segments.get()); i < n; ++i) {
        const auto start = sample(whisper_vad_segments_get_segment_t0(segments.get(), i));
        const auto end = sample(whisper_vad_segments_get_segment_t1(segments.get(), i));
        if (end <= start) continue;
        if (!ranges.empty() && start <= ranges.back().end + join_gap) {
            ranges.back().end = std::max(ranges.back().end, end);
        } else {
            ranges.push_back({start, end, true});
        }
    }
    return ranges;
}
}
