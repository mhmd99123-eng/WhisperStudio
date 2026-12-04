#pragma once
#include <sched.h>
#include <cstdio>
#include <vector>
#include <algorithm>

namespace studio {
// Fast cores the process may run on *right now*. Android moves a backgrounded
// app to a smaller CPU set; ggml workers synchronise at every layer with spin
// barriers, so asking for more threads than available fast cores makes every
// thread wait for the slowest one. Re-checked before each window.
inline int fast_cores() {
    cpu_set_t mask;
    CPU_ZERO(&mask);
    if (sched_getaffinity(0, sizeof(mask), &mask) != 0) return 4;
    std::vector<long> freqs;
    for (int cpu = 0; cpu < CPU_SETSIZE && cpu < 64; ++cpu) {
        if (!CPU_ISSET(cpu, &mask)) continue;
        char path[96];
        std::snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", cpu);
        long f = 0;
        if (FILE *file = std::fopen(path, "r")) { if (std::fscanf(file, "%ld", &f) != 1) f = 0; std::fclose(file); }
        freqs.push_back(f);
    }
    if (freqs.empty()) return 4;
    const long top = *std::max_element(freqs.begin(), freqs.end());
    if (top <= 0) return std::clamp(static_cast<int>(freqs.size()) - 1, 2, 6);
    const int fast = static_cast<int>(std::count_if(freqs.begin(), freqs.end(), [top](long f) { return f * 10 >= top * 7; }));
    // Only slow cores available (deep background): use them, but leave one free.
    if (fast < 2) return std::clamp(static_cast<int>(freqs.size()) - 1, 2, 4);
    return std::clamp(fast, 2, 8);
}
}
