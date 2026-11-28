#pragma once
// In-process media work with FFmpeg (LGPL build): fast audio decoding for
// transcription, instant subtitle tracks (no re-encode) and full-quality
// cleaned audio export. Kept free of JNI so it can be tested on a host.
#include "dsp.h"
extern "C" {
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/channel_layout.h>
#include <libavutil/opt.h>
#include <libswresample/swresample.h>
}
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <functional>
#include <memory>
#include <string>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>

namespace media {

struct Progress {
    std::function<void(int)> report = [](int) {};
    const std::atomic<bool> *cancelled = nullptr;
    std::function<bool()> timedOut;
    bool stop() const { return (cancelled && cancelled->load()) || (timedOut && timedOut()); }
};

inline std::string err(int code) { char b[128]; av_strerror(code, b, sizeof b); return b; }

// Presentation start: MPEG-TS/PS clocks start at an arbitrary value (players
// show them from 0); MP4/MKV only carry a few ms of codec priming, kept as is.
inline double origin_of(const AVFormatContext *fmt) {
    const double s = fmt->start_time > 0 ? fmt->start_time / double(AV_TIME_BASE) : 0;
    return s > 0.2 ? s : 0;
}

// AVIO over a file descriptor (content:// files are opened by Android as fds).
struct FdInput {
    int fd;
    AVIOContext *io = nullptr;
    AVFormatContext *fmt = nullptr;
    static int readPacket(void *opaque, uint8_t *buf, int size) {
        const ssize_t n = ::read(static_cast<FdInput *>(opaque)->fd, buf, static_cast<size_t>(size));
        return n == 0 ? AVERROR_EOF : (n < 0 ? AVERROR(errno) : static_cast<int>(n));
    }
    static int64_t seek(void *opaque, int64_t offset, int whence) {
        const int fd = static_cast<FdInput *>(opaque)->fd;
        if (whence == AVSEEK_SIZE) { struct stat st{}; return fstat(fd, &st) == 0 ? st.st_size : -1; }
        return lseek(fd, offset, whence & ~AVSEEK_FORCE);
    }
    explicit FdInput(int fd_) : fd(fd_) {}
    std::string open() {
        lseek(fd, 0, SEEK_SET);
        auto *buffer = static_cast<uint8_t *>(av_malloc(1 << 18));
        io = avio_alloc_context(buffer, 1 << 18, 0, this, &readPacket, nullptr, &seek);
        fmt = avformat_alloc_context();
        fmt->pb = io;
        fmt->flags |= AVFMT_FLAG_CUSTOM_IO;
        int r = avformat_open_input(&fmt, nullptr, nullptr, nullptr);
        if (r < 0) { fmt = nullptr; return "open: " + err(r); }
        r = avformat_find_stream_info(fmt, nullptr);
        if (r < 0) return "probe: " + err(r);
        return "";
    }
    ~FdInput() {
        if (fmt) avformat_close_input(&fmt);
        if (io) { av_freep(&io->buffer); avio_context_free(&io); }
    }
};

// Decoder for the best audio stream.
struct AudioIn {
    FdInput in;
    int stream = -1;
    AVCodecContext *codec = nullptr;
    explicit AudioIn(int fd) : in(fd) {}
    std::string open(int ordinal = -1) {
        auto e = in.open(); if (!e.empty()) return e;
        const AVCodec *dec = nullptr;
        if (ordinal < 0) stream = av_find_best_stream(in.fmt, AVMEDIA_TYPE_AUDIO, -1, -1, &dec, 0);
        else for (unsigned i = 0; i < in.fmt->nb_streams; ++i) {
            auto *params = in.fmt->streams[i]->codecpar;
            if (params->codec_type == AVMEDIA_TYPE_AUDIO && ordinal-- == 0) {
                stream = static_cast<int>(i); dec = avcodec_find_decoder(params->codec_id); break;
            }
        }
        if (stream < 0 || !dec) return "no audio stream";
        codec = avcodec_alloc_context3(dec);
        avcodec_parameters_to_context(codec, in.fmt->streams[stream]->codecpar);
        codec->pkt_timebase = in.fmt->streams[stream]->time_base;
        int r = avcodec_open2(codec, dec, nullptr);
        return r < 0 ? "decoder: " + err(r) : "";
    }
    ~AudioIn() { if (codec) avcodec_free_context(&codec); }
    double duration() const {
        if (in.fmt->duration > 0) return in.fmt->duration / double(AV_TIME_BASE);
        const AVStream *s = in.fmt->streams[stream];
        return s->duration > 0 ? s->duration * av_q2d(s->time_base) : 0;
    }
    // Media time of the presentation start: TS/PS streams start at an arbitrary
    // clock value; players show them from 0, so the timeline does too.
    // MP4/MKV start within a few ms of 0 (codec priming) and players keep that.
    double origin() const { return origin_of(in.fmt); }
    /** Feeds every decoded frame to [onFrame]; returns "" or an error. */
    std::string run(const Progress &p, const std::function<void(AVFrame *, double)> &onFrame, double until = -1) {
        AVPacket *pkt = av_packet_alloc(); AVFrame *frame = av_frame_alloc();
        const AVStream *s = in.fmt->streams[stream];
        const double total = duration(), start = origin();
        int last = -1;
        std::string error;
        bool finished = false;
        auto drain = [&]() {
            while (avcodec_receive_frame(codec, frame) == 0) {
                const int64_t ts = frame->best_effort_timestamp != AV_NOPTS_VALUE ? frame->best_effort_timestamp : frame->pts;
                const double t = ts == AV_NOPTS_VALUE ? -1 : ts * av_q2d(s->time_base) - start;
                if (until >= 0 && t >= until) { finished = true; av_frame_unref(frame); break; }
                onFrame(frame, t);
                if (total > 0 && t >= 0) { const int pc = static_cast<int>(std::min(99.0, t * 100 / total)); if (pc != last) { last = pc; p.report(pc); } }
                av_frame_unref(frame);
            }
        };
        while (!finished) {
            if (p.stop()) { error = "cancelled"; break; }
            const int r = av_read_frame(in.fmt, pkt);
            if (r == AVERROR_EOF) break;
            if (r < 0) { error = "read: " + err(r); break; }
            if (pkt->stream_index == stream && avcodec_send_packet(codec, pkt) >= 0) drain();
            av_packet_unref(pkt);
        }
        if (!finished && error.empty()) { avcodec_send_packet(codec, nullptr); drain(); }
        av_frame_free(&frame); av_packet_free(&pkt);
        return error;
    }
};

// ---------------------------------------------------------------------------
// Dialogue mix: films put dialogue in the centre channel and music and effects around it.
// The plain downmix averages every channel, so the voice reaches the model at about a third
// of its level, under the music. This mix keeps the centre whole, a little of the fronts
// (speech panned off-centre, and anything a centre-less upmix left there), less of the
// surrounds and no LFE, scaled so it cannot clip. Returns false when the layout has no centre.
constexpr const char *kNoCentre = "no centre channel";
inline bool dialogue_matrix(const AVChannelLayout &in, std::vector<double> &m) {
    AVChannelLayout layout{};
    if (in.order == AV_CHANNEL_ORDER_UNSPEC) av_channel_layout_default(&layout, in.nb_channels);
    else av_channel_layout_copy(&layout, &in);
    const int n = layout.nb_channels;
    m.assign(static_cast<size_t>(std::max(0, n)), 0.0);
    bool centre = false;
    for (int i = 0; i < n; ++i) {
        const AVChannel c = av_channel_layout_channel_from_index(&layout, static_cast<unsigned>(i));
        double w = 0.15;                                            // surrounds, heights, others
        if (c == AV_CHAN_FRONT_CENTER) { w = 1.0; centre = true; }
        else if (c == AV_CHAN_FRONT_LEFT || c == AV_CHAN_FRONT_RIGHT) w = 0.35;
        else if (c == AV_CHAN_LOW_FREQUENCY || c == AV_CHAN_LOW_FREQUENCY_2) w = 0.0;
        m[static_cast<size_t>(i)] = w;
    }
    av_channel_layout_uninit(&layout);
    if (!centre || n < 3) return false;
    double sum = 0; for (double w : m) sum += w;
    for (double &w : m) w /= sum;
    return true;
}

// 16 kHz mono float PCM on the absolute media timeline (gaps stay silent),
// written with positional writes exactly like the MediaCodec path.
// dialogue: the dialogue mix above; a file without a centre channel returns kNoCentre
// before anything is written.
inline std::string decode_pcm(int fd, const std::string &out, int out_rate, const Progress &p, bool dialogue = false, int ordinal = -1) {
    AudioIn a(fd);
    auto e = a.open(ordinal); if (!e.empty()) return e;
    if (dialogue) {
        std::vector<double> probe;
        if (!dialogue_matrix(a.codec->ch_layout, probe) && a.codec->ch_layout.nb_channels != 2) return kNoCentre;
    }
    FILE *file = std::fopen(out.c_str(), "wb");
    if (!file) return "cannot create output";
    const int ofd = fileno(file);
    SwrContext *swr = nullptr;
    AVChannelLayout layout{}; int rate = 0, format = -1;
    int64_t next = -1;          // next output sample index (at out_rate)
    int64_t written = 0;
    std::vector<float> buffer;
    auto write_at = [&](int64_t position, const float *data, int count) {
        if (count <= 0 || position < 0) return;
        const off_t at = static_cast<off_t>(position) * 4;
        ssize_t done = 0; const auto bytes = static_cast<ssize_t>(count) * 4;
        while (done < bytes) { const ssize_t n = pwrite(ofd, reinterpret_cast<const char *>(data) + done, static_cast<size_t>(bytes - done), at + done); if (n <= 0) { e = "cannot write decoded audio"; return; } done += n; }
        written = std::max(written, position + count);
    };
    // Stereo dialogue: the resampler gives stereo, the centre extractor makes it mono; its
    // output has its own position (it trails the input by a few milliseconds).
    bool stereo = false; bool useCentre = false;
    std::vector<float> mix;
    studio::CentreExtractor centre;
    int64_t centreAt = -1, centreOut = 0;
    auto emitCentre = [&](const float *m, int k) { write_at(centreAt + centreOut, m, k); centreOut += k; };
    auto write = [&](const float *data, int count) {
        if (count <= 0 || next < 0) return;
        if (!stereo) write_at(next, data, count);
        else if (!useCentre) {
            mix.resize(count);
            double sum = 0, power = 0;
            for (int i=0;i<count;++i) {
                float l=data[2*i], r=data[2*i+1];
                mix[i]=(l+r)*0.5f; sum+=mix[i]*mix[i]; power+=0.5*(l*l+r*r);
            }
            // Nearly opposite channels would cancel a voice. Pick a stable channel
            // for this block only when the ordinary mix loses over 12 dB.
            if (power > 1e-10 && sum < 0.063*power)
                for (int i=0;i<count;++i) mix[i]=data[2*i];
            write_at(next,mix.data(),count);
        } else { if (centreAt < 0) { centreAt = next; centreOut = 0; } centre.push(data, count, emitCentre); }
        next += count;
    };
    auto flush = [&]() {
        if (!swr) return;
        buffer.resize(2 * 4096);
        uint8_t *outp[1] = {reinterpret_cast<uint8_t *>(buffer.data())};
        int n;
        while ((n = swr_convert(swr, outp, 4096, nullptr, 0)) > 0) write(buffer.data(), n);
        if (useCentre && centreAt >= 0) { centre.finish(emitCentre); centreAt = -1; }
    };
    auto reset = [&](const AVFrame *f) {
        flush(); swr_free(&swr);
        AVChannelLayout mono = AV_CHANNEL_LAYOUT_MONO, pair = AV_CHANNEL_LAYOUT_STEREO;
        std::vector<double> matrix;
        const bool surround = dialogue && dialogue_matrix(f->ch_layout, matrix);
        stereo = !surround && f->ch_layout.nb_channels == 2;
        useCentre = dialogue && stereo;
        swr_alloc_set_opts2(&swr, stereo ? &pair : &mono, AV_SAMPLE_FMT_FLT, out_rate, &f->ch_layout, static_cast<AVSampleFormat>(f->format), f->sample_rate, 0, nullptr);
        av_opt_set_double(swr, "rematrix_maxval", 1.0, 0); // average channels, never clip
        if (surround) swr_set_matrix(swr, matrix.data(), static_cast<int>(matrix.size()));
        swr_init(swr);
        av_channel_layout_uninit(&layout); av_channel_layout_copy(&layout, &f->ch_layout);
        rate = f->sample_rate; format = f->format;
    };
    auto decoding = a.run(p, [&](AVFrame *f, double t) {
        if (!swr || rate != f->sample_rate || format != f->format || av_channel_layout_compare(&layout, &f->ch_layout) != 0) reset(f);
        if (t >= 0) {
            const int64_t at = std::llround(t * out_rate);
            // Small PTS jitter is ignored; a real gap stays silent at its true place.
            if (next < 0 || std::llabs(at - next) > out_rate / 100) { flush(); swr_free(&swr); reset(f); next = std::max<int64_t>(0, at); }
        } else if (next < 0) next = 0;
        const int capacity = swr_get_out_samples(swr, f->nb_samples) + 64;
        buffer.resize(static_cast<size_t>(capacity) * (stereo ? 2 : 1));
        uint8_t *outp[1] = {reinterpret_cast<uint8_t *>(buffer.data())};
        const int n = swr_convert(swr, outp, capacity, const_cast<const uint8_t **>(f->extended_data), f->nb_samples);
        // Clamp like the Java path, and guard against NaN from broken streams.
        for (int i = 0; i < n * (stereo ? 2 : 1); ++i) { float v = buffer[static_cast<size_t>(i)]; buffer[static_cast<size_t>(i)] = std::isfinite(v) ? std::clamp(v, -1.f, 1.f) : 0.f; }
        write(buffer.data(), n);
    });
    flush(); swr_free(&swr); av_channel_layout_uninit(&layout);
    std::fclose(file);
    if (!decoding.empty()) return decoding;
    if (!e.empty()) return e;
    if (written <= 0) return "no audio decoded";
    p.report(100);
    return "";
}
inline bool channel_clip(int fd, int ordinal, int channel, size_t start, size_t end,
                         const Progress &progress, std::vector<float> &out) {
    if (fd < 0 || end <= start || end-start > 12*16000 || progress.stop()) return false;
    AudioIn input(fd);
    if (!input.open(ordinal).empty() || input.codec->ch_layout.nb_channels != 2 || progress.stop()) return false;
    const auto *stream = input.in.fmt->streams[input.stream];
    const double from = start/16000.0, to = end/16000.0;
    const auto pts = static_cast<int64_t>((std::max(0.0,from-0.15)+input.origin())/av_q2d(stream->time_base));
    if (av_seek_frame(input.in.fmt,input.stream,pts,AVSEEK_FLAG_BACKWARD)<0) return false;
    avcodec_flush_buffers(input.codec);
    SwrContext *swr=nullptr;
    std::vector<float> block;
    out.assign(end-start,0.f);
    size_t copied=0;
    auto read=input.run(progress,[&](AVFrame *f, double t) {
        if (t < 0 || f->sample_rate <= 0 || f->ch_layout.nb_channels != 2) return;
        if (!swr) {
            AVChannelLayout mono=AV_CHANNEL_LAYOUT_MONO;
            if(swr_alloc_set_opts2(&swr,&mono,AV_SAMPLE_FMT_FLT,16000,&f->ch_layout,
               static_cast<AVSampleFormat>(f->format),f->sample_rate,0,nullptr)<0) return;
            double matrix[2]={channel==0?1.:0.,channel==1?1.:0.};
            if(swr_set_matrix(swr,matrix,2)<0 || swr_init(swr)<0) { swr_free(&swr); return; }
        }
        const auto at=std::llround(t*16000)-swr_get_delay(swr,16000);
        block.resize(std::max(1,swr_get_out_samples(swr,f->nb_samples)));
        uint8_t *dst[]={reinterpret_cast<uint8_t *>(block.data())};
        const int n=swr_convert(swr,dst,static_cast<int>(block.size()),const_cast<const uint8_t **>(f->extended_data),f->nb_samples);
        const auto lo=std::max<int64_t>(0,static_cast<int64_t>(start)-at);
        const auto hi=std::min<int64_t>(n,static_cast<int64_t>(end)-at);
        if (hi>lo) { std::copy(block.begin()+lo,block.begin()+hi,out.begin()+(at+lo-start)); copied+=hi-lo; }
    },to+0.05);
    swr_free(&swr);
    return read.empty() && copied >= out.size()/2;
}

inline std::string decode_pcm16k(int fd, const std::string &out, const Progress &p) { return decode_pcm(fd, out, 16000, p); }

// ---------------------------------------------------------------------------
// Subtitle tracks added to a copy of the file; audio and video are copied as is.
struct SubTrack { std::vector<int64_t> start, end; std::vector<std::string> text; std::string language; };

inline std::vector<uint8_t> movTextHeader() {
    // tx3g sample description: centred, bottom, white 18 pt, font table "Serif".
    return {0,0,0,0, 0x01,0xFF, 0,0,0,0, 0,0,0,0,0,0,0,0, 0,0,0,0,0,1, 0,0x12, 0xFF,0xFF,0xFF,0xFF,
            0,0,0,0x12,'f','t','a','b',0,1,0,1,5,'S','e','r','i','f'};
}

inline std::string mux_subtitles(int fd, const std::string &out, const std::vector<SubTrack> &tracks, const Progress &p) {
    FdInput in(fd);
    auto e = in.open(); if (!e.empty()) return e;
    AVFormatContext *o = nullptr;
    int r = avformat_alloc_output_context2(&o, nullptr, nullptr, out.c_str());
    if (r < 0 || !o) return "output: " + err(r);
    const bool mp4 = std::string(o->oformat->name).find("mp4") != std::string::npos || std::string(o->oformat->name).find("mov") != std::string::npos;
    std::vector<int> map(in.fmt->nb_streams, -1);
    for (unsigned i = 0; i < in.fmt->nb_streams; ++i) {
        const AVCodecParameters *par = in.fmt->streams[i]->codecpar;
        if (par->codec_type != AVMEDIA_TYPE_VIDEO && par->codec_type != AVMEDIA_TYPE_AUDIO) continue;
        if (avformat_query_codec(o->oformat, par->codec_id, FF_COMPLIANCE_NORMAL) != 1) continue;
        AVStream *s = avformat_new_stream(o, nullptr);
        avcodec_parameters_copy(s->codecpar, par);
        s->codecpar->codec_tag = 0;
        s->time_base = in.fmt->streams[i]->time_base;
        av_dict_copy(&s->metadata, in.fmt->streams[i]->metadata, 0);
        s->disposition = in.fmt->streams[i]->disposition;
        map[i] = s->index;
    }
    std::vector<int> subIndex;
    for (size_t t = 0; t < tracks.size(); ++t) {
        AVStream *s = avformat_new_stream(o, nullptr);
        s->codecpar->codec_type = AVMEDIA_TYPE_SUBTITLE;
        s->codecpar->codec_id = mp4 ? AV_CODEC_ID_MOV_TEXT : AV_CODEC_ID_SUBRIP;
        s->time_base = {1, 1000};
        if (mp4) {
            auto header = movTextHeader();
            s->codecpar->extradata = static_cast<uint8_t *>(av_mallocz(header.size() + AV_INPUT_BUFFER_PADDING_SIZE));
            std::copy(header.begin(), header.end(), s->codecpar->extradata);
            s->codecpar->extradata_size = static_cast<int>(header.size());
        }
        if (!tracks[t].language.empty()) av_dict_set(&s->metadata, "language", tracks[t].language.c_str(), 0);
        if (t == 0) s->disposition = AV_DISPOSITION_DEFAULT;
        subIndex.push_back(s->index);
    }
    if (!(o->oformat->flags & AVFMT_NOFILE) && (r = avio_open(&o->pb, out.c_str(), AVIO_FLAG_WRITE)) < 0) { avformat_free_context(o); return "write: " + err(r); }
    r = avformat_write_header(o, nullptr);
    if (r < 0) { avio_closep(&o->pb); avformat_free_context(o); return "header: " + err(r); }

    const int64_t originMs = static_cast<int64_t>(origin_of(in.fmt) * 1000);
    std::vector<size_t> cursor(tracks.size(), 0);
    AVPacket *sub = av_packet_alloc();
    auto writeSubsUntil = [&](int64_t ms) {
        for (size_t t = 0; t < tracks.size(); ++t) {
            auto &c = cursor[t]; const auto &tr = tracks[t];
            while (c < tr.text.size() && tr.start[c] <= ms) {
                const std::string &text = tr.text[c];
                std::vector<uint8_t> data;
                if (mp4) { data.push_back(static_cast<uint8_t>(text.size() >> 8)); data.push_back(static_cast<uint8_t>(text.size() & 0xFF)); }
                data.insert(data.end(), text.begin(), text.end());
                av_new_packet(sub, static_cast<int>(data.size()));
                std::copy(data.begin(), data.end(), sub->data);
                AVStream *s = o->streams[subIndex[t]];
                sub->stream_index = subIndex[t];
                sub->pts = sub->dts = av_rescale_q(tr.start[c] + originMs, {1, 1000}, s->time_base);
                sub->duration = av_rescale_q(std::max<int64_t>(1, tr.end[c] - tr.start[c]), {1, 1000}, s->time_base);
                av_interleaved_write_frame(o, sub);
                av_packet_unref(sub);
                ++c;
            }
        }
    };
    AVPacket *pkt = av_packet_alloc();
    const double total = in.fmt->duration > 0 ? in.fmt->duration / double(AV_TIME_BASE) : 0;
    std::string error; int last = -1;
    while (true) {
        if (p.stop()) { error = "cancelled"; break; }
        r = av_read_frame(in.fmt, pkt);
        if (r == AVERROR_EOF) break;
        if (r < 0) { error = "read: " + err(r); break; }
        const int target = pkt->stream_index < static_cast<int>(map.size()) ? map[pkt->stream_index] : -1;
        if (target < 0) { av_packet_unref(pkt); continue; }
        const AVRational itb = in.fmt->streams[pkt->stream_index]->time_base;
        const int64_t ts = pkt->dts != AV_NOPTS_VALUE ? pkt->dts : pkt->pts;
        if (ts != AV_NOPTS_VALUE) {
            const int64_t ms = av_rescale_q(ts, itb, {1, 1000}) - originMs;
            writeSubsUntil(ms);   // cue times are on the player's timeline (origin removed)
            if (total > 0) { const int pc = static_cast<int>(std::min<double>(99, ms / 10.0 / total)); if (pc != last && pc >= 0) { last = pc; p.report(pc); } }
        }
        av_packet_rescale_ts(pkt, itb, o->streams[target]->time_base);
        pkt->stream_index = target;
        pkt->pos = -1;
        r = av_interleaved_write_frame(o, pkt);
        av_packet_unref(pkt);
        if (r < 0) { error = "mux: " + err(r); break; }
    }
    if (error.empty()) { writeSubsUntil(INT64_MAX); av_write_trailer(o); }
    av_packet_free(&pkt); av_packet_free(&sub);
    avio_closep(&o->pb); avformat_free_context(o);
    if (error.empty()) p.report(100);
    return error;
}

// ---------------------------------------------------------------------------
// Cleaned audio at the source rate (up to stereo), as 16-bit WAV.
inline void wavHeader(FILE *f, int rate, int channels, uint32_t dataBytes) {
    auto u32 = [&](uint32_t v) { std::fwrite(&v, 4, 1, f); };
    auto u16 = [&](uint16_t v) { std::fwrite(&v, 2, 1, f); };
    std::fwrite("RIFF", 1, 4, f); u32(36 + dataBytes); std::fwrite("WAVEfmt ", 1, 8, f);
    u32(16); u16(1); u16(static_cast<uint16_t>(channels)); u32(static_cast<uint32_t>(rate));
    u32(static_cast<uint32_t>(rate * channels * 2)); u16(static_cast<uint16_t>(channels * 2)); u16(16);
    std::fwrite("data", 1, 4, f); u32(dataBytes);
}

inline std::string export_audio(int fd, const std::string &out, int flags, const Progress &p) {
    const bool denoise = (flags & studio::EnhanceDenoise) != 0;
    // Pass 1: noise spectrum from the quietest frames (only needed for the noise filter).
    std::vector<float> noise;
    int rate = 0, channels = 0;
    {
        AudioIn a(fd);
        auto e = a.open(); if (!e.empty()) return e;
        rate = a.codec->sample_rate; channels = std::min(2, a.codec->ch_layout.nb_channels);
        if (denoise) {
            std::vector<std::pair<float, std::vector<float>>> frames;
            std::vector<float> mono; int64_t seen = 0; const int64_t every = rate / 2;
            SwrContext *swr = nullptr; AVChannelLayout ml = AV_CHANNEL_LAYOUT_MONO;
            e = a.run({[&](int pc) { p.report(pc / 4); }, p.cancelled}, [&](AVFrame *f, double) {
                if (!swr) { swr_alloc_set_opts2(&swr, &ml, AV_SAMPLE_FMT_FLT, rate, &f->ch_layout, static_cast<AVSampleFormat>(f->format), f->sample_rate, 0, nullptr); swr_init(swr); }
                std::vector<float> b(static_cast<size_t>(swr_get_out_samples(swr, f->nb_samples) + 64));
                uint8_t *o1[1] = {reinterpret_cast<uint8_t *>(b.data())};
                const int n = swr_convert(swr, o1, static_cast<int>(b.size()), const_cast<const uint8_t **>(f->extended_data), f->nb_samples);
                for (int i = 0; i < n; ++i) {
                    mono.push_back(b[static_cast<size_t>(i)]);
                    if (static_cast<int>(mono.size()) == studio::kFft) {
                        if (seen % every < studio::kFft) {
                            std::vector<std::complex<float>> c(studio::kFft); const auto &w = studio::sqrt_hann(); float energy = 0;
                            for (int k = 0; k < studio::kFft; ++k) { c[k] = mono[k] * w[k]; energy += mono[k] * mono[k]; }
                            studio::fft(c, false);
                            std::vector<float> psd(studio::kBins); for (int k = 0; k < studio::kBins; ++k) psd[k] = std::norm(c[k]);
                            frames.push_back({energy, std::move(psd)});
                        }
                        seen += studio::kFft; mono.clear();
                    }
                }
            });
            swr_free(&swr);
            if (!e.empty()) return e;
            if (frames.size() >= 8) {
                std::sort(frames.begin(), frames.end(), [](auto &x, auto &y) { return x.first < y.first; });
                const size_t take = std::max<size_t>(4, frames.size() / 5);
                noise.assign(studio::kBins, 0.f);
                for (size_t i = 0; i < take; ++i) for (int k = 0; k < studio::kBins; ++k) noise[k] += frames[i].second[k] / take;
            }
        }
    }
    // Pass 2: process in 30 s blocks with 1 s of lead-in so filters and gain
    // smoothing run continuously across block edges.
    AudioIn a(fd);
    auto e = a.open(); if (!e.empty()) return e;
    FILE *file = std::fopen(out.c_str(), "wb");
    if (!file) return "cannot create output";
    wavHeader(file, rate, channels, 0);
    uint64_t dataBytes = 0;
    std::vector<std::vector<float>> pending(static_cast<size_t>(channels)), lead(static_cast<size_t>(channels));
    const size_t block = static_cast<size_t>(rate) * 30, leadIn = static_cast<size_t>(rate);
    SwrContext *swr = nullptr;
    AVChannelLayout ol{}; av_channel_layout_default(&ol, channels);
    auto process = [&](bool final) {
        while (!pending[0].empty() && (pending[0].size() >= block || final)) {
            const size_t n = std::min(block, pending[0].size());
            std::vector<std::vector<float>> outCh(static_cast<size_t>(channels));
            for (int c = 0; c < channels; ++c) {
                std::vector<float> work(lead[c]);
                work.insert(work.end(), pending[c].begin(), pending[c].begin() + static_cast<long>(n));
                if (flags & studio::EnhanceMask) {
                    studio::highpass(work.data(), work.size(), 80.f, static_cast<float>(rate));
                    if (denoise && !noise.empty()) studio::denoise(work.data(), work.size(), noise);
                    if (flags & studio::EnhanceBoost) studio::compress(work.data(), work.size(), 0.09f, 12.f, rate);
                    else if (denoise) studio::compress(work.data(), work.size(), 0.08f, 4.f, rate);
                    else studio::compress(work.data(), work.size(), 0.1f, 3.f, rate);
                }
                outCh[c].assign(work.end() - static_cast<long>(n), work.end());
                lead[c].assign(pending[c].begin() + static_cast<long>(n - std::min(n, leadIn)), pending[c].begin() + static_cast<long>(n));
                pending[c].erase(pending[c].begin(), pending[c].begin() + static_cast<long>(n));
            }
            std::vector<int16_t> pcm(n * static_cast<size_t>(channels));
            for (size_t i = 0; i < n; ++i) for (int c = 0; c < channels; ++c)
                pcm[i * channels + c] = static_cast<int16_t>(std::lrint(std::clamp(outCh[c][i], -1.f, 1.f) * 32767.f));
            std::fwrite(pcm.data(), 2, pcm.size(), file);
            dataBytes += pcm.size() * 2;
        }
    };
    e = a.run({[&](int pc) { p.report(denoise ? 25 + pc * 3 / 4 : pc); }, p.cancelled}, [&](AVFrame *f, double) {
        if (!swr) { swr_alloc_set_opts2(&swr, &ol, AV_SAMPLE_FMT_FLTP, rate, &f->ch_layout, static_cast<AVSampleFormat>(f->format), f->sample_rate, 0, nullptr); swr_init(swr); }
        const int cap = swr_get_out_samples(swr, f->nb_samples) + 64;
        std::vector<std::vector<float>> b(static_cast<size_t>(channels), std::vector<float>(static_cast<size_t>(cap)));
        std::vector<uint8_t *> planes; for (auto &v : b) planes.push_back(reinterpret_cast<uint8_t *>(v.data()));
        const int got = swr_convert(swr, planes.data(), cap, const_cast<const uint8_t **>(f->extended_data), f->nb_samples);
        for (int c = 0; c < channels; ++c) pending[c].insert(pending[c].end(), b[c].begin(), b[c].begin() + std::max(0, got));
        process(false);
    });
    swr_free(&swr); av_channel_layout_uninit(&ol);
    if (e.empty()) process(true);
    std::fseek(file, 0, SEEK_SET);
    wavHeader(file, rate, channels, static_cast<uint32_t>(std::min<uint64_t>(dataBytes, 0xFFFFFFF0u)));
    std::fclose(file);
    if (e.empty()) p.report(100);
    return e;
}
}
