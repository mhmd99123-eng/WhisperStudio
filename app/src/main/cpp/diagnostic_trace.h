#pragma once
#include <cmath>
#include <stdexcept>
#include <cstdint>
#include <cstdio>
#include <fstream>
#include <string>

// Only the selected diagnostic run opens files. Store the exact little-endian float32
// samples passed to the recognizer, including any end padding. Both ARM64 and x86 are LE.
class DiagnosticTrace {
    std::ofstream wave;
    uint32_t bytes = 0;
    void chunk(const char *name) { wave.write(name, 4); }
    template<class T> void number(T value) { wave.write(reinterpret_cast<const char *>(&value), sizeof(value)); }
public:
    std::ofstream notes;
    explicit DiagnosticTrace(const std::string &base) {
        if (base.empty()) return;
        wave.open(base + ".wav", std::ios::binary | std::ios::trunc);
        notes.open(base + ".txt");
        if (!wave || !notes) throw std::runtime_error("Cannot open diagnostic capture");
        chunk("RIFF"); number(uint32_t(0)); chunk("WAVE"); chunk("fmt "); number(uint32_t(16));
        number(uint16_t(3)); number(uint16_t(1)); number(uint32_t(16000)); number(uint32_t(64000));
        number(uint16_t(4)); number(uint16_t(32)); chunk("data"); number(uint32_t(0));
    }
    bool active() const { return wave.is_open(); }
    void input(const float *data, int count, size_t origin) {
        if (!active()) return;
        const uint32_t size = static_cast<uint32_t>(count)*4;
        wave.write(reinterpret_cast<const char *>(data), size);
        if (!wave) throw std::runtime_error("Cannot write diagnostic audio");
        bytes += size;
        double sum = 0; for (int i=0; i<count; ++i) sum += double(data[i])*data[i];
        notes << "PCM @" << origin/16 << " ms · " << count << " samples · "
              << 10*std::log10(std::max(1e-14,sum/std::max(1,count))) << " dBFS\n";
    }
    ~DiagnosticTrace() {
        if (!active()) return;
        wave.seekp(4); number(uint32_t(36+bytes)); wave.seekp(40); number(bytes);
    }
};
