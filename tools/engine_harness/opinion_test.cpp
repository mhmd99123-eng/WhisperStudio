// Reads three readings (lines "a|b|c start_ms end_ms p word", a blank line ends a recording) and
// writes the compared words: for checking second_opinion.h against tools/readings_lab.py data.
#include "second_opinion.h"
#include <iostream>
#include <sstream>
int main() {
    std::vector<studio::Word> r[3]; std::string line;
    auto flush = [&] {
        const auto o = studio::compare_readings(r[0], r[1], r[2]);
        for (const auto &w : o.words) std::cout << w.text << ' ';
        std::cout << "\t" << o.added << ' ' << o.changed << ' ' << o.dropped << "\n";
        for (auto &x : r) x.clear();
    };
    while (std::getline(std::cin, line)) {
        if (line.empty()) { flush(); continue; }
        std::istringstream in(line); char k; studio::Word w; double a, b; in >> k >> a >> b >> w.p >> w.text;
        w.start = int64_t(a * 16); w.end = int64_t(b * 16); r[k - 'a'].push_back(w);
    }
}
