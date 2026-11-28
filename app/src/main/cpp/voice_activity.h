#pragma once

#include "speech_window.h"
#include "dsp.h"
#include <whisper.h>
#include <atomic>
#include <cmath>
#include <functional>
#include <memory>
#include <optional>
#include <vector>

namespace studio {
using VadModel = std::unique_ptr<whisper_vad_context, decltype(&whisper_vad_free)>;

inline VadModel load_vad(const char *path, int threads) {
    auto settings = whisper_vad_default_context_params();
    settings.n_threads = std::max(1, threads);
    settings.use_gpu = false;
    return VadModel(path && *path ? whisper_vad_init_from_file_with_params(path, settings) : nullptr,
                    whisper_vad_free);
}

struct SpeechMap {
    std::vector<float> probabilities; // one raw Silero posterior per 512 samples
    std::vector<SpeechWindow> tight;  // close to the spoken words: used to trim cue times
    std::vector<SpeechWindow> padded; // generous: used to choose transcription windows
    std::vector<SpeechWindow> loose;  // "maybe speech", low threshold: rescues quiet and short sounds
};

namespace detail {
inline void append_segments(whisper_vad_segments *segments, std::size_t origin, std::size_t limit,
                            std::vector<SpeechWindow> &out) {
    const auto sample = [](float centiseconds) {
        return static_cast<std::size_t>(std::max(0LL, std::llround(centiseconds * (WHISPER_SAMPLE_RATE / 100.0))));
    };
    for (int i = 0, n = whisper_vad_segments_n_segments(segments); i < n; ++i) {
        const auto start = std::min(limit, origin + sample(whisper_vad_segments_get_segment_t0(segments, i)));
        const auto end = std::min(limit, origin + sample(whisper_vad_segments_get_segment_t1(segments, i)));
        if (end > start) out.push_back({start, end, true});
    }
}
}

// Runs Silero over the whole decoded file once, in blocks, so the transcriber
// can place windows on real pauses instead of at fixed 30 s marks.
inline std::optional<SpeechMap> map_speech(whisper_vad_context *model, const float *pcm, std::size_t total,
                                           int sensitivity, const std::atomic<bool> &cancelled,
                                           const std::function<void(int)> &progress) {
    if (!model) return std::nullopt;
    // Low, medium, high (whispers), very high (anything that may be a voice).
    constexpr float thresholds[] = {0.6f, 0.45f, 0.3f, 0.2f};
    auto tight = whisper_vad_default_params();
    tight.threshold = thresholds[std::clamp(sensitivity, 0, 3)];
    tight.min_speech_duration_ms = 60;
    tight.min_silence_duration_ms = 120;
    tight.max_speech_duration_s = 25.0f;
    tight.speech_pad_ms = 80;
    tight.samples_overlap = 0.0f;
    auto padded = tight;
    padded.min_silence_duration_ms = 400;
    padded.speech_pad_ms = 250;
    auto loose = tight;
    loose.threshold = sensitivity >= 3 ? 0.08f : 0.15f;
    loose.min_speech_duration_ms = 40;
    loose.speech_pad_ms = 60;
    std::vector<float> copy;

    // Blocks end on a 512-sample Silero frame boundary. Speech that crosses a
    // block edge is re-joined by merge_ranges below.
    constexpr std::size_t block = 512 * 3750; // 120 s
    SpeechMap map;
    for (std::size_t origin = 0; origin < total; origin += block) {
        if (cancelled) return std::nullopt;
        const std::size_t count = std::min(block, total - origin);

        // Silero sees a cleaned, level-raised copy so whispers and quiet speech
        // register; recognition later uses its own (gentler) processing.
        copy.assign(pcm + origin, pcm + origin + count);
        highpass(copy.data(), copy.size());
        compress(copy.data(), copy.size(), 0.08f, 6.f);
        if (!origin) whisper_vad_reset_state(model);
        if (!whisper_vad_detect_speech_no_reset(model, copy.data(), static_cast<int>(count))) return std::nullopt;
        const int frames = whisper_vad_n_probs(model);
        const float *probs = whisper_vad_probs(model);
        if (frames > 0 && probs) map.probabilities.insert(map.probabilities.end(), probs, probs + frames);
        using Segments = std::unique_ptr<whisper_vad_segments, decltype(&whisper_vad_free_segments)>;
        Segments a(whisper_vad_segments_from_probs(model, tight), whisper_vad_free_segments);
        Segments b(whisper_vad_segments_from_probs(model, padded), whisper_vad_free_segments);
        Segments c(whisper_vad_segments_from_probs(model, loose), whisper_vad_free_segments);
        if (!a || !b || !c) return std::nullopt;
        detail::append_segments(a.get(), origin, total, map.tight);
        detail::append_segments(b.get(), origin, total, map.padded);
        detail::append_segments(c.get(), origin, total, map.loose);
        progress(static_cast<int>(std::min<std::size_t>(100, (origin + count) * 100 / total)));
    }
    map.tight = merge_ranges(std::move(map.tight), 0);
    map.padded = merge_ranges(std::move(map.padded), WHISPER_SAMPLE_RATE / 5);
    map.loose = merge_ranges(std::move(map.loose), 0);
    return map;
}
}
