// Decodes a media file to 16 kHz mono float PCM with the app's own code (media_core.h).
// Usage: decode-harness <input> <output.pcm> [dialogue]
// Exit 0 on success, 2 when the dialogue mix was asked for and the file has no centre channel.
#include "media_core.h"
#include <fcntl.h>
#include <cstdio>
#include <cstring>

int main(int argc, char **argv) {
    if (argc < 3) { std::fprintf(stderr, "usage: decode-harness <input> <output.pcm> [dialogue]\n"); return 1; }
    const bool dialogue = argc > 3 && std::strcmp(argv[3], "dialogue") == 0;
    const int fd = open(argv[1], O_RDONLY);
    if (fd < 0) { std::perror(argv[1]); return 1; }
    av_log_set_level(AV_LOG_QUIET);
    media::Progress progress;
    const std::string error = media::decode_pcm(fd, argv[2], 16000, progress, dialogue);
    close(fd);
    if (error == media::kNoCentre) { std::printf("no centre\n"); return 2; }
    if (!error.empty()) { std::fprintf(stderr, "%s\n", error.c_str()); return 1; }
    return 0;
}
