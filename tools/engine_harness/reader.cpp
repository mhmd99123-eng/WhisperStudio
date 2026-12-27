// Reads recordings with Parakeet many ways (window length, offset, sound preparation) and writes
// every word with its times and confidence, for comparing readings (tools/readings_lab.py).
// Usage: ultra-reader <model> <out.jsonl> <variants> <pcm>...
//   variants: name:span_s:offset_s:context_ms:flags[,...]   (flags: studio::Enhance*)
#include "dsp.h"
#include "speech_window.h"
#include <parakeet.h>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <sstream>
#include <string>
#include <thread>
#include <vector>
struct Variant { std::string name; size_t span, offset, context; int flags; };
int main(int argc, char **argv) {
    if (argc < 5) return 2;
    auto cp = parakeet_context_default_params(); cp.use_gpu = false;
    parakeet_log_set([](enum ggml_log_level, const char *, void *) {}, nullptr);
    auto *pk = parakeet_init_from_file_with_params(argv[1], cp);
    if (!pk) return 3;
    std::vector<Variant> variants;
    { std::stringstream list(argv[3]); std::string item;
      while (std::getline(list, item, ',')) {
        std::stringstream f(item); std::string n, a, b, c, d;
        std::getline(f, n, ':'); std::getline(f, a, ':'); std::getline(f, b, ':'); std::getline(f, c, ':'); std::getline(f, d, ':');
        variants.push_back({n, size_t(std::atof(a.c_str()) * 16000), size_t(std::atof(b.c_str()) * 16000), size_t(std::atoi(c.c_str())) * 16, std::atoi(d.c_str())});
      } }
    std::ofstream out(argv[2]);
    for (int f = 4; f < argc; ++f) {
        std::ifstream in(argv[f], std::ios::binary); std::vector<char> raw((std::istreambuf_iterator<char>(in)), {});
        std::vector<float> pcm(raw.size() / 4); std::copy(raw.begin(), raw.begin() + pcm.size() * 4, reinterpret_cast<char *>(pcm.data()));
        const size_t total = pcm.size();
        for (const auto &v : variants) {
            const auto t0 = std::chrono::steady_clock::now();
            std::string words;
            for (size_t begin = 0; begin < total;) {
                size_t end = std::min(total, begin + (begin == 0 && v.offset ? v.offset : v.span));
                if (end < total) { const size_t back = std::min<size_t>(32000, (end - begin) / 2); end = studio::quietest_point(pcm.data(), end - back, end); if (total - end < 16000) end = total; }
                const size_t a = begin > v.context ? begin - v.context : 0, z = std::min(total, end + v.context);
                std::vector<float> x(pcm.begin() + a, pcm.begin() + z);
                studio::enhance(x, v.flags, {});
                if (x.size() < 19200) x.resize(19200, 0.f);
                auto pp = parakeet_full_default_params(PARAKEET_SAMPLING_GREEDY);
                pp.n_threads = int(std::thread::hardware_concurrency()); pp.no_context = true;
                if (parakeet_full(pk, pp, x.data(), int(x.size())) != 0) return 4;
                char text[256];
                std::string word; long long s = 0, e = 0; float low = 1, sum = 0; int n = 0;
                auto flush = [&] {
                    if (n && (s + e) / 2 >= (long long)begin && (s + e) / 2 < (long long)end) {
                        std::string safe; for (char ch : word) if (ch != '"' && ch != '\\' && (unsigned char)ch >= 32) safe += ch;
                        char b[160]; std::snprintf(b, sizeof b, "%s[%lld,%lld,%.3f,%.3f,\"", words.empty() ? "" : ",", s / 16, e / 16, low, sum / n);
                        words += b + safe + "\"]";
                    }
                    word.clear(); n = 0; low = 1; sum = 0;
                };
                for (int i = 0, segs = parakeet_full_n_segments(pk); i < segs; ++i) for (int k = 0, m = parakeet_full_n_tokens(pk, i); k < m; ++k) {
                    const auto d = parakeet_full_get_token_data(pk, i, k); const char *p = parakeet_token_to_str(pk, d.id); if (!p) continue;
                    parakeet_token_to_text(p, false, text, sizeof text);
                    if (text[0] == ' ') flush();
                    if (!n) s = (long long)a + d.t0 * 160;
                    e = (long long)a + d.t1 * 160; word += text[0] == ' ' ? text + 1 : text; low = std::min(low, d.p); sum += d.p; ++n;
                }
                flush();
                begin = end;
            }
            const double sec = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
            char h[64]; std::snprintf(h, sizeof h, "%.1f", sec);
            out << "{\"file\":\"" << argv[f] << "\",\"variant\":\"" << v.name << "\",\"sec\":" << h << ",\"words\":[" << words << "]}\n"; out.flush();
        }
    }
    parakeet_free(pk);
}
