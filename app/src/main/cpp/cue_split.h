#pragma once
#include <algorithm>
#include <cstdint>
#include <string>
#include <vector>

namespace studio {
// One decoded token with its timing on the absolute sample clock.
struct Piece { std::string text; int64_t t0; int64_t t1; float p = 1.f; /* token probability */ };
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

// Lower-cased ASCII; other scripts unchanged. Enough for phrase matching.
inline std::string fold(const std::string &s) {
    std::string out(s);
    for (auto &c : out) if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
    return out;
}

// Phrases Whisper is known to invent over silence or music (subtitle credits,
// channel outros). Dropped only when the cue is not backed by detected speech.
inline bool is_boilerplate(const std::string &text) {
    static const char *phrases[] = {
        "thanks for watching", "thank you for watching", "please subscribe", "subscribe to", "amara.org",
        "subtitles by", "translated by",
        "\xD8\xAA\xD8\xB1\xD8\xAC\xD9\x85\xD8\xA9 \xD9\x86\xD8\xA7\xD9\x86\xD8\xB3\xD9\x8A", // ترجمة نانسي
        "\xD8\xA7\xD8\xB4\xD8\xAA\xD8\xB1\xD9\x83\xD9\x88\xD8\xA7 \xD9\x81\xD9\x8A", // اشتركوا في
        "\xD8\xB4\xD9\x83\xD8\xB1\xD8\xA7 \xD9\x84\xD9\x84\xD9\x85\xD8\xB4\xD8\xA7\xD9\x87\xD8\xAF\xD8\xA9", // شكرا للمشاهدة
        "\xD0\xA1\xD1\x83\xD0\xB1\xD1\x82\xD0\xB8\xD1\x82\xD1\x80\xD1\x8B", // Субтитры
        "\xD1\x81\xD1\x83\xD0\xB1\xD1\x82\xD0\xB8\xD1\x82\xD1\x80\xD1\x8B", // субтитры
        "\xD0\x9F\xD1\x80\xD0\xBE\xD0\xB4\xD0\xBE\xD0\xBB\xD0\xB6\xD0\xB5\xD0\xBD\xD0\xB8\xD0\xB5 \xD1\x81\xD0\xBB\xD0\xB5\xD0\xB4\xD1\x83\xD0\xB5\xD1\x82", // Продолжение следует
    };
    const std::string t = fold(text);
    for (const char *p : phrases) if (t.find(p) != std::string::npos) return true;
    return false;
}

// Whisper decoding loops ("no no no no no no …"): keep at most three repeats of
// any run of the same word.
inline std::string collapse_repeats(const std::string &text) {
    std::vector<std::string> words;
    std::string current;
    for (char c : text) {
        if (c == ' ') { if (!current.empty()) { words.push_back(current); current.clear(); } }
        else current += c;
    }
    if (!current.empty()) words.push_back(current);
    std::string out;
    int run = 0;
    for (std::size_t i = 0; i < words.size(); ++i) {
        run = (i > 0 && fold(words[i]) == fold(words[i - 1])) ? run + 1 : 1;
        if (run > 3) continue;
        if (!out.empty()) out += ' ';
        out += words[i];
    }
    return out;
}
}
