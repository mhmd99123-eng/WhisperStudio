#pragma once
#include <algorithm>
#include <cstddef>
#include <vector>

namespace studio {
struct SpeechWindow {
    std::size_t start;
    std::size_t end;
    bool has_voice;
};

constexpr std::size_t kRate = 16000;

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

// margin: positions beyond the last sample (100 = 2 s); minimum: smallest window (300 = 6 s).
inline int fast_audio_context(std::size_t sample_count, int model_context, int margin = 100, int minimum = 300) {
    constexpr std::size_t samples_per_position = 320; // Whisper encoder: 20 ms per position
    constexpr int increment = 50;
    const int positions = static_cast<int>((sample_count + samples_per_position - 1) / samples_per_position);
    const int padded = ((positions + margin + increment - 1) / increment) * increment;
    return std::min(model_context, std::max(minimum, padded));
}

// Quietest 20 ms frame centre inside [from, to). Used to split long speech
// without cutting through a word.
inline std::size_t quietest_point(const float *pcm, std::size_t from, std::size_t to) {
    constexpr std::size_t frame = 320;
    double best = 1e300;
    std::size_t cut = to;
    for (std::size_t t = from; t + frame <= to; t += frame / 2) {
        double energy = 0;
        for (std::size_t k = 0; k < frame; ++k) energy += static_cast<double>(pcm[t + k]) * pcm[t + k];
        if (energy < best) { best = energy; cut = t + frame / 2; }
    }
    return cut;
}

// Merge overlapping or touching ranges (sorted by start on return).
inline std::vector<SpeechWindow> merge_ranges(std::vector<SpeechWindow> ranges, std::size_t gap) {
    std::sort(ranges.begin(), ranges.end(), [](const SpeechWindow &a, const SpeechWindow &b) { return a.start < b.start; });
    std::vector<SpeechWindow> out;
    for (const auto &r : ranges) {
        if (r.end <= r.start) continue;
        if (!out.empty() && r.start <= out.back().end + gap) out.back().end = std::max(out.back().end, r.end);
        else out.push_back({r.start, r.end, true});
    }
    return out;
}

// Pack sorted speech ranges into contiguous, non-overlapping source windows.
// Each window starts just before speech and ends just after it, keeps short
// pauses for context, never exceeds max_len, and is cut only in a quiet spot.
// Absolute sample indices are preserved so timestamps need no remapping.
inline std::vector<SpeechWindow> pack_windows(const float *pcm, std::size_t total,
                                              const std::vector<SpeechWindow> &speech,
                                              std::size_t pad, std::size_t max_gap, std::size_t max_len) {
    std::vector<SpeechWindow> windows;
    std::size_t floor = 0; // end of the previous window; windows never overlap
    std::size_t i = 0;
    const std::size_t n = speech.size();
    while (i < n) {
        std::size_t start = speech[i].start > pad ? speech[i].start - pad : 0;
        start = std::max(start, floor);
        if (start >= total) break;
        std::size_t last_end = speech[i].end;
        std::size_t j = i + 1;
        while (j < n && speech[j].start <= last_end + max_gap && speech[j].end + pad <= start + max_len) {
            last_end = std::max(last_end, speech[j].end);
            ++j;
        }
        std::size_t end = std::min(total, last_end + pad);
        if (end > start + max_len) {
            // One long utterance: cut it at the quietest point of the last 6 s,
            // then continue the same utterance from that cut.
            const std::size_t limit = std::min(total, start + max_len);
            const std::size_t search = limit > start + 7 * kRate ? limit - 6 * kRate : start + kRate;
            end = quietest_point(pcm, search, limit);
            if (end <= start + kRate) end = limit;
            windows.push_back({start, end, true});
            floor = end;
            while (i < n && speech[i].end <= end) ++i;
            continue;
        }
        // Trailing padding must not reach into the next window's leading padding.
        if (j < n) {
            const std::size_t next_start = speech[j].start > pad ? speech[j].start - pad : 0;
            if (end > next_start) end = std::max(last_end, last_end + (speech[j].start - last_end) / 2);
        }
        windows.push_back({start, end, true});
        floor = end;
        i = j;
    }
    return windows;
}

// Tighten a cue to the detected speech it covers. Only shrinks, never moves a
// boundary across speech. Returns false if no speech overlaps the cue.
inline bool snap_to_speech(const std::vector<SpeechWindow> &speech, long long &start, long long &end,
                           long long min_len) {
    if (speech.empty() || end <= start) return false;
    auto it = std::upper_bound(speech.begin(), speech.end(), start,
                               [](long long v, const SpeechWindow &r) { return v < static_cast<long long>(r.end); });
    if (it == speech.end() || static_cast<long long>(it->start) >= end) return false;
    long long s = std::max(start, static_cast<long long>(it->start));
    long long e = end;
    auto last = it;
    while (last + 1 != speech.end() && static_cast<long long>((last + 1)->start) < end) ++last;
    e = std::min(end, static_cast<long long>(last->end));
    if (e - s < min_len) {
        // Keep at least min_len, growing towards the original bounds.
        const long long need = min_len - (e - s);
        e = std::min(end, e + need);
        s = std::max(start, e - min_len);
    }
    if (e <= s) return false;
    start = s;
    end = e;
    return true;
}

// Speech with no words near it (gap fill): the parts of [speech] farther than [margin] from
// every word in [words], merged when closer than [join], kept from [minimum] long.
inline std::vector<SpeechWindow> wordless_speech(const std::vector<SpeechWindow> &speech, std::vector<SpeechWindow> words,
                                                 std::size_t margin, std::size_t join, std::size_t minimum, std::size_t from = 0) {
    for (auto &w : words) { w.start = w.start > margin ? w.start - margin : 0; w.end += margin; }
    words = merge_ranges(std::move(words), 0);
    std::vector<SpeechWindow> out;
    std::size_t k = 0;
    for (auto r : speech) {
        if (r.end <= from) continue;
        r.start = std::max(r.start, from);
        while (k < words.size() && words[k].end <= r.start) ++k;
        std::size_t cursor = r.start;
        for (std::size_t j = k; j < words.size() && words[j].start < r.end; ++j) {
            if (words[j].start > cursor) out.push_back({cursor, words[j].start, true});
            cursor = std::max(cursor, words[j].end);
        }
        if (cursor < r.end) out.push_back({cursor, r.end, true});
    }
    out = merge_ranges(std::move(out), join);
    out.erase(std::remove_if(out.begin(), out.end(), [&](const SpeechWindow &w) { return w.end - w.start < minimum; }), out.end());
    return out;
}

// Fraction of [start, end) covered by detected speech.
inline double speech_coverage(const std::vector<SpeechWindow> &speech, long long start, long long end) {
    if (end <= start) return 0;
    long long covered = 0;
    auto it = std::upper_bound(speech.begin(), speech.end(), start,
                               [](long long v, const SpeechWindow &r) { return v < static_cast<long long>(r.end); });
    for (; it != speech.end() && static_cast<long long>(it->start) < end; ++it)
        covered += std::min<long long>(end, it->end) - std::max<long long>(start, it->start);
    return static_cast<double>(covered) / static_cast<double>(end - start);
}
}
