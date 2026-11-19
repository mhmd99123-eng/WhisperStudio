#pragma once
// Subtitle layout in the style of professional guidelines: a cue holds one or
// two balanced lines, continuing sentences stay together, cues break at
// sentence ends, clause punctuation or pauses, and every cue stays readable.
#include "cue_split.h"
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <string>
#include <vector>

namespace studio {
struct Word {
    std::string text;
    int64_t start = 0;  // absolute samples
    int64_t end = 0;
    int chars = 0;
    bool sentence_end = false; // . ! ? ؟ …
    bool clause_end = false;   // , ، ; ؛ :
    bool segment_end = false;  // Whisper closed a segment after this word
    float p = 1.f;             // lowest token probability in the word
};
// conf: lowest token probability per word; times: start/end sample of each word.
struct LaidCue { std::string text; int64_t start; int64_t end; std::vector<float> conf = {}; std::vector<int64_t> times = {}; };

inline bool ends_sentence(const std::string &word) {
    static const char *marks[] = {".", "!", "?", "\xD8\x9F" /* ؟ */, "\xE2\x80\xA6" /* … */};
    const std::string w = trim(word);
    for (const char *m : marks) if (ends_with(w, m)) return true;
    return false;
}

// Words of one Whisper segment, timed from its tokens. Token times are kept
// only when they are plausible (inside the segment and non-decreasing);
// otherwise time is shared by letter count. The segment's own start and end
// anchor the first and last word.
inline std::vector<Word> words_of_segment(const std::vector<Piece> &tokens, int64_t seg_start, int64_t seg_end) {
    std::vector<Word> words;
    for (const auto &t : tokens) {
        if (t.text.empty()) continue;
        if (words.empty() || t.text[0] == ' ') { Word w; w.text = t.text; w.start = t.t0; w.end = t.t1; w.p = t.p; words.push_back(w); }
        else { words.back().text += t.text; words.back().end = t.t1; words.back().p = std::min(words.back().p, t.p); }
    }
    int total = 0;
    for (auto &w : words) { w.text = trim(w.text); w.chars = utf8_length(w.text); total += w.chars + 1; }
    words.erase(std::remove_if(words.begin(), words.end(), [](const Word &w) { return w.chars == 0; }), words.end());
    if (words.empty()) return words;
    bool plausible = true;
    int64_t previous = seg_start;
    for (const auto &w : words) {
        if (w.start < seg_start - 1600 || w.start > seg_end || w.start + 1600 < previous) { plausible = false; break; }
        previous = std::max(previous, w.start);
    }
    const int64_t span = std::max<int64_t>(1, seg_end - seg_start);
    int before = 0;
    for (std::size_t i = 0; i < words.size(); ++i) {
        auto &w = words[i];
        if (!plausible) {
            w.start = seg_start + span * before / std::max(1, total);
            w.end = seg_start + span * (before + w.chars) / std::max(1, total);
        }
        before += w.chars + 1;
        w.start = std::clamp(w.start, seg_start, seg_end);
        w.end = std::clamp(w.end, w.start, seg_end);
        w.sentence_end = ends_sentence(w.text);
        w.clause_end = !w.sentence_end && ends_clause(w.text);
    }
    words.front().start = seg_start;
    for (std::size_t i = 1; i < words.size(); ++i) words[i].start = std::max(words[i].start, words[i - 1].start);
    words.back().end = seg_end;
    words.back().segment_end = true;
    return words;
}

// Best place to break a cue into two lines: both lines fit, lengths are close,
// clause punctuation is preferred and no line is a single short word.
inline std::string two_lines(const std::vector<Word> &words, std::size_t from, std::size_t to, int max_chars) {
    std::string single;
    for (std::size_t k = from; k < to; ++k) { if (!single.empty()) single += ' '; single += words[k].text; }
    if (max_chars <= 0 || utf8_length(single) <= max_chars || to - from < 2) return single;
    int total = utf8_length(single);
    double best = 1e18; std::size_t cut = from + 1;
    int left = -1;
    for (std::size_t k = from; k + 1 < to; ++k) {
        left += words[k].chars + 1;
        const int right = total - left - 1;
        double cost = std::abs(left - right) * 1.0;
        if (left > max_chars) cost += 1000.0 * (left - max_chars);
        if (right > max_chars) cost += 1000.0 * (right - max_chars);
        if (words[k].sentence_end || words[k].clause_end) cost -= 12.0;
        if (k == from || k + 2 == to) cost += 25.0; // lone word on a line
        if (cost < best) { best = cost; cut = k + 1; }
    }
    std::string a, b;
    for (std::size_t k = from; k < to; ++k) { auto &line = k < cut ? a : b; if (!line.empty()) line += ' '; line += words[k].text; }
    return a + "\n" + b;
}

// Splits a window's words into cues. Hard limits: max_lines × max_chars letters,
// max_duration, and no pause longer than hard_gap inside a cue. Within those,
// dynamic programming prefers breaks at sentence ends, pauses and clauses, and
// keeps continuing sentences together rather than producing many tiny cues.
inline std::vector<LaidCue> layout_cues(const std::vector<Word> &words, int max_chars, int max_lines,
                                        int64_t rate = 16000, double max_seconds = 7.0) {
    const int n = static_cast<int>(words.size());
    std::vector<LaidCue> out;
    if (n == 0) return out;
    const int capacity = std::max(1, max_chars) * std::max(1, max_lines);
    const int64_t max_duration = static_cast<int64_t>(max_seconds * rate);
    const int64_t hard_gap = rate * 3 / 2;
    std::vector<double> best(n + 1, 1e18);
    std::vector<int> from(n + 1, 0);
    best[0] = 0;
    for (int i = 1; i <= n; ++i) {
        // Cost of ending a cue after word i-1.
        double boundary = 0;
        if (i < n) {
            const int64_t gap = words[i].start - words[i - 1].end;
            if (words[i - 1].sentence_end) boundary -= 220;
            else if (words[i - 1].clause_end) boundary -= 90;
            else if (words[i - 1].segment_end) boundary -= 40;
            else boundary += 160; // mid-sentence break
            if (gap > rate / 2) boundary -= 160; else if (gap > rate / 4) boundary -= 60;
        }
        int length = -1;
        int64_t widest_gap = 0;
        for (int j = i - 1; j >= 0; --j) {
            length += words[j].chars + 1;
            if (j < i - 1) widest_gap = std::max(widest_gap, words[j + 1].start - words[j].end);
            const int64_t duration = words[i - 1].end - words[j].start;
            const bool single = j == i - 1;
            if (!single && (length > capacity || duration > max_duration || widest_gap > hard_gap)) break;
            double cost = 120 + boundary;
            if (single && n > 1 && words[j].chars < 8) cost += 220;
            const double seconds = std::max(0.2, duration / static_cast<double>(rate));
            const double cps = length / seconds;
            if (cps > 20) cost += (cps - 20) * 15;
            if (best[j] + cost < best[i]) { best[i] = best[j] + cost; from[i] = j; }
        }
    }
    std::vector<std::pair<int, int>> spans;
    for (int i = n; i > 0; i = from[i]) spans.insert(spans.begin(), {from[i], i});
    for (const auto &[a, b] : spans) {
        LaidCue cue;
        cue.text = max_lines >= 2 ? two_lines(words, a, b, max_chars) : two_lines(words, a, b, 0);
        cue.start = words[a].start;
        cue.end = std::max(words[b - 1].end, cue.start + 1);
        for (int k = a; k < b; ++k) { cue.conf.push_back(words[k].p); cue.times.push_back(words[k].start); cue.times.push_back(words[k].end); }
        out.push_back(cue);
    }
    return out;
}

// Readability after trimming to speech: at least one second on screen and
// about 17 letters per second, extended only into the following silence and
// never closer than two frames (80 ms) to the next cue.
inline void ensure_readable(std::vector<LaidCue> &cues, int64_t limit, int64_t rate = 16000) {
    for (std::size_t i = 0; i < cues.size(); ++i) {
        auto &c = cues[i];
        const int letters = utf8_length(c.text);
        const int64_t wanted = std::max<int64_t>(rate, static_cast<int64_t>(letters * rate / 17.0));
        const int64_t next = i + 1 < cues.size() ? cues[i + 1].start - rate * 8 / 100 : limit;
        const int64_t linger = c.end + rate * 7 / 10; // at most 0.7 s after speech for reading
        const int64_t target = std::min({c.start + wanted, next, std::max(linger, c.start + rate)});
        if (target > c.end) c.end = target;
    }
}
}
