#pragma once
#include <algorithm>
#include <cstdint>
#include <string>
#include <vector>

namespace studio {
// One decoded token with its timing on the absolute sample clock.
struct Piece { std::string text; int64_t t0; int64_t t1; };
struct Line { std::string text; int64_t start; int64_t end; };

// Code points, not bytes: Arabic and Cyrillic letters are two UTF-8 bytes each.
inline int utf8_length(const std::string &s) {
    int n = 0;
    for (unsigned char c : s) if ((c & 0xC0) != 0x80) ++n;
    return n;
}

inline std::string trim(const std::string &s) {
    std::size_t a = 0, b = s.size();
    while (a < b && (s[a] == ' ' || s[a] == '\n' || s[a] == '\t')) ++a;
    while (b > a && (s[b - 1] == ' ' || s[b - 1] == '\n' || s[b - 1] == '\t')) --b;
    return s.substr(a, b - a);
}

inline bool ends_with(const std::string &s, const char *suffix) {
    const std::string x(suffix);
    return s.size() >= x.size() && s.compare(s.size() - x.size(), x.size(), x) == 0;
}

// Sentence or clause end, in Latin and Arabic punctuation.
inline bool ends_clause(const std::string &word) {
    static const char *marks[] = {".", ",", "!", "?", ":", ";", "\xD8\x8C" /* ، */, "\xD8\x9B" /* ؛ */,
                                  "\xD8\x9F" /* ؟ */, "\xE2\x80\xA6" /* … */};
    const std::string w = trim(word);
    for (const char *m : marks) if (ends_with(w, m)) return true;
    return false;
}

// Splits one Whisper segment into subtitle lines of at most max_chars letters,
// cutting between words, preferring punctuation, and balancing line lengths so
// the last line is not a lone word. Each line's start comes from its first
// token's timestamp when that is plausible, otherwise from its share of letters.
inline std::vector<Line> split_cue(const std::vector<Piece> &tokens, int64_t seg_start, int64_t seg_end, int max_chars) {
    struct Word { std::string text; int64_t t0; int chars; };
    std::vector<Word> words;
    for (const auto &t : tokens) {
        if (t.text.empty()) continue;
        if (words.empty() || t.text[0] == ' ') words.push_back({t.text, t.t0, 0});
        else words.back().text += t.text;
    }
    std::string whole;
    for (auto &w : words) { w.text = trim(w.text); w.chars = utf8_length(w.text); }
    words.erase(std::remove_if(words.begin(), words.end(), [](const Word &w) { return w.chars == 0; }), words.end());
    for (const auto &w : words) { if (!whole.empty()) whole += ' '; whole += w.text; }
    const int total = utf8_length(whole);
    if (words.empty()) return {};
    if (max_chars <= 0 || total <= max_chars) return {{whole, seg_start, seg_end}};

    // Balanced breaking (minimum raggedness): every line fits max_chars, lines
    // are close to equal length, clause punctuation is a preferred break and a
    // lone trailing word is avoided.
    const int n = static_cast<int>(words.size());
    const int count = (total + max_chars - 1) / max_chars;
    const double target = static_cast<double>(total) / count;
    std::vector<double> best(n + 1, 1e18);
    std::vector<int> from(n + 1, 0);
    best[0] = 0;
    for (int i = 1; i <= n; ++i) {
        int length = -1;
        for (int j = i - 1; j >= 0; --j) {
            length += words[j].chars + 1;
            if (length > max_chars && j < i - 1) break; // a single over-long word still forms a line
            const int size = i - j;
            double cost = (length - target) * (length - target) + 60.0;
            if (size == 1 && n > 1) cost += 500.0;
            if (i < n && ends_clause(words[i - 1].text)) cost -= 250.0;
            if (best[j] + cost < best[i]) { best[i] = best[j] + cost; from[i] = j; }
        }
    }
    std::vector<std::vector<int>> groups;
    for (int i = n; i > 0; i = from[i]) {
        std::vector<int> g;
        for (int k = from[i]; k < i; ++k) g.push_back(k);
        groups.insert(groups.begin(), g);
    }

    std::vector<Line> lines;
    int before = 0;
    int64_t previous = seg_start;
    const int64_t span = std::max<int64_t>(1, seg_end - seg_start);
    for (std::size_t g = 0; g < groups.size(); ++g) {
        std::string text;
        int chars = 0;
        for (int i : groups[g]) { if (!text.empty()) { text += ' '; ++chars; } text += words[i].text; chars += words[i].chars; }
        int64_t start = previous;
        if (g > 0) {
            const int64_t token = words[groups[g].front()].t0;
            const int64_t share = seg_start + span * before / std::max(1, total);
            // Token times can be noisy; accept them only inside the segment and
            // after the previous line by a small margin.
            start = (token > previous + 1600 && token < seg_end - 1600) ? token : std::max(previous, share);
        }
        if (g > 0 && !lines.empty()) lines.back().end = start;
        lines.push_back({text, start, seg_end});
        previous = start;
        before += chars + 1;
    }
    // A line squeezed to nothing by unusable timestamps rejoins its neighbour,
    // so no words are ever lost.
    std::vector<Line> out;
    for (auto &l : lines) {
        if (l.end > l.start || out.empty()) out.push_back(l);
        else { out.back().text += ' ' + l.text; out.back().end = std::max(out.back().end, l.end); }
    }
    return out;
}
}
