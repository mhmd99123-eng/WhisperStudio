#pragma once
// "Full track" with Parakeet Ultra: the track is read twice more (the same speech windows with
// quiet voices raised, and plain windows over everything with a second of context), and the three
// readings are compared word by word. Measured on 88 recordings (VALIDATION.md, 2.41.0): a word that
// only one extra reading hears is nearly always wrong, one that both hear is usually right. So:
//   - a word both extra readings hear where the first wrote nothing is added;
//   - a word both hear differently from the first, and are surer of, replaces it;
//   - a word the first was unsure of gives way to one reading that is sure of another;
//   - a word nobody else heard and the first was unsure of is left out.
// Everything else stays as the first reading wrote it.
#include "cue_layout.h"
#include <cstdlib>

namespace studio {
struct OpinionRules { float add = 0.6f, unsure = 0.8f, sure = 0.8f, drop = 0.5f; };
struct Opinion { std::vector<Word> words; int added = 0, changed = 0, dropped = 0; };

// Letters and digits only, lower case (ASCII); other scripts keep their bytes.
inline std::string opinion_key(const std::string &word) {
    std::string out;
    for (std::size_t i = 0; i < word.size(); ++i) {
        const unsigned char c = static_cast<unsigned char>(word[i]);
        if (c == 0xE2 && i + 2 < word.size()) { // ’ is an apostrophe; … “ ” – are left out
            if (static_cast<unsigned char>(word[i + 1]) == 0x80 && static_cast<unsigned char>(word[i + 2]) == 0x99) out += '\'';
            i += 2; continue;
        }
        if (c >= 128 || (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || c == '\'') out += static_cast<char>(c);
        else if (c >= 'A' && c <= 'Z') out += static_cast<char>(c + 32);
    }
    return out;
}
inline bool opinion_near(const std::string &a, const std::string &b) {
    const std::size_t shorter = std::min(a.size(), b.size()), longer = std::max(a.size(), b.size());
    if (shorter < 4) return false;
    if (a.find(b) != std::string::npos || b.find(a) != std::string::npos) return true;
    std::size_t differ = longer - shorter;
    for (std::size_t i = 0; i < shorter; ++i) differ += a[i] != b[i];
    return differ <= 1;
}
// For each word of [a] its counterpart in [b] (-1: none), by words and times together.
inline std::vector<int> align_opinions(const std::vector<Word> &a, const std::vector<Word> &b) {
    const std::size_t n = a.size(), m = b.size();
    std::vector<int> match(n, -1);
    if (!n || !m) return match;
    std::vector<std::string> ka(n), kb(m);
    for (std::size_t i = 0; i < n; ++i) ka[i] = opinion_key(a[i].text);
    for (std::size_t j = 0; j < m; ++j) kb[j] = opinion_key(b[j].text);
    std::vector<float> previous(m + 1), row(m + 1);
    std::vector<unsigned char> back((n + 1) * (m + 1), 2);
    for (std::size_t j = 0; j <= m; ++j) previous[j] = static_cast<float>(j);
    for (std::size_t i = 1; i <= n; ++i) {
        row[0] = static_cast<float>(i); back[i * (m + 1)] = 1;
        const int64_t ta = (a[i - 1].start + a[i - 1].end) / 2;
        for (std::size_t j = 1; j <= m; ++j) {
            const int64_t apart = std::llabs(ta - (b[j - 1].start + b[j - 1].end) / 2);
            float cost = 1e9f;
            if (apart <= 19200) cost = (ka[i - 1] == kb[j - 1] ? 0.f : opinion_near(ka[i - 1], kb[j - 1]) ? 0.5f : 1.1f) + static_cast<float>(apart) / 64000.f;
            const float both = previous[j - 1] + cost, skip = previous[j] + 1.f, insert = row[j - 1] + 1.f;
            unsigned char &way = back[i * (m + 1) + j];
            if (both <= skip && both <= insert) { row[j] = both; way = 0; }
            else if (skip <= insert) { row[j] = skip; way = 1; }
            else { row[j] = insert; way = 2; }
        }
        previous.swap(row);
    }
    for (std::size_t i = n, j = m; i && j;) {
        const unsigned char way = back[i * (m + 1) + j];
        if (way == 0) { match[i - 1] = static_cast<int>(j - 1); --i; --j; }
        else if (way == 1) --i; else --j;
    }
    return match;
}

// One stretch: the first reading [a] and the two others.
inline void compare_stretch(const std::vector<Word> &a, const std::vector<Word> &b, const std::vector<Word> &c,
                            const OpinionRules &rules, Opinion &out) {
    const auto ab = align_opinions(a, b), ac = align_opinions(a, c), bc = align_opinions(b, c);
    std::vector<char> usedB(b.size(), 0), usedC(c.size(), 0);
    for (int x : ab) if (x >= 0) usedB[static_cast<std::size_t>(x)] = 1;
    for (int x : ac) if (x >= 0) usedC[static_cast<std::size_t>(x)] = 1;
    std::vector<Word> words;
    auto take = [&](const Word &old, const Word &heard, float p) {
        Word w = heard; w.start = old.start; w.end = old.end; w.p = p; w.segment_end = old.segment_end;
        words.push_back(std::move(w)); ++out.changed;
    };
    for (std::size_t i = 0; i < a.size(); ++i) {
        const Word *x = ab[i] >= 0 ? &b[static_cast<std::size_t>(ab[i])] : nullptr, *y = ac[i] >= 0 ? &c[static_cast<std::size_t>(ac[i])] : nullptr;
        const std::string key = opinion_key(a[i].text), kx = x ? opinion_key(x->text) : "", ky = y ? opinion_key(y->text) : "";
        if (kx == key || ky == key) { words.push_back(a[i]); continue; }
        if (x && y && kx == ky && !kx.empty() && (x->p + y->p) / 2 >= a[i].p) { take(a[i], x->p >= y->p ? *x : *y, std::max(x->p, y->p)); continue; }
        const Word *surest = !y || (x && x->p >= y->p) ? x : y;
        if (surest && a[i].p < rules.unsure && surest->p >= rules.sure && !opinion_key(surest->text).empty()) { take(a[i], *surest, surest->p); continue; }
        if (!x && !y && a[i].p < rules.drop) { ++out.dropped; continue; }
        words.push_back(a[i]);
    }
    for (std::size_t j = 0; j < b.size(); ++j) {
        if (usedB[j] || bc[j] < 0 || usedC[static_cast<std::size_t>(bc[j])]) continue;
        const Word &other = c[static_cast<std::size_t>(bc[j])];
        const std::string key = opinion_key(b[j].text);
        const float p = std::max(b[j].p, other.p);
        if (key.empty() || key != opinion_key(other.text) || p < rules.add) continue;
        Word w = b[j]; w.p = p; w.segment_end = false; words.push_back(std::move(w)); ++out.added;
    }
    std::stable_sort(words.begin(), words.end(), [](const Word &l, const Word &r) { return l.start < r.start; });
    out.words.insert(out.words.end(), words.begin(), words.end());
}

// The whole track, in stretches of about a minute cut at the widest pauses (a film has
// thousands of words; comparing them all at once would be slow and need a lot of memory).
inline Opinion compare_readings(std::vector<Word> a, std::vector<Word> b, std::vector<Word> c, const OpinionRules &rules = {}) {
    constexpr int64_t rate = 16000;
    auto byTime = [](const Word &l, const Word &r) { return l.start < r.start; };
    std::stable_sort(a.begin(), a.end(), byTime); std::stable_sort(b.begin(), b.end(), byTime); std::stable_sort(c.begin(), c.end(), byTime);
    std::vector<Word> all; all.reserve(a.size() + b.size() + c.size());
    all.insert(all.end(), a.begin(), a.end()); all.insert(all.end(), b.begin(), b.end()); all.insert(all.end(), c.begin(), c.end());
    std::sort(all.begin(), all.end(), byTime);
    Opinion out;
    std::size_t i = 0, j = 0, k = 0, at = 0;
    while (at < all.size()) {
        const int64_t begin = all[at].start;
        int64_t cut = INT64_MAX, widest = -1, reach = all[at].end;
        std::size_t next = all.size();
        for (std::size_t t = at + 1; t < all.size(); ++t) {
            if (all[t].start - begin >= 40 * rate) {
                const int64_t pause = all[t].start - reach;
                if (pause > widest) { widest = pause; cut = reach + pause / 2; next = t; }
                if (all[t].start - begin > 75 * rate) break;
            }
            reach = std::max(reach, all[t].end);
        }
        if (all.back().start - begin <= 75 * rate) { cut = INT64_MAX; next = all.size(); }
        auto part = [&](const std::vector<Word> &from, std::size_t &index) {
            std::vector<Word> piece;
            while (index < from.size() && (cut == INT64_MAX || (from[index].start + from[index].end) / 2 < cut)) piece.push_back(from[index++]);
            return piece;
        };
        const auto pa = part(a, i), pb = part(b, j), pc = part(c, k);
        compare_stretch(pa, pb, pc, rules, out);
        if (cut == INT64_MAX) break;
        at = std::max(at + 1, next);
    }
    std::stable_sort(out.words.begin(), out.words.end(), byTime);
    return out;
}
}
