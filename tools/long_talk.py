#!/usr/bin/env python3
"""Long natural speech: whole LibriSpeech chapters without added pauses, some with real music or
turned down. Usage: long_talk.py <test-other> <music dir or -> <first> <count> <out.json>"""
import glob, json, os, subprocess, sys
import numpy as np
root, music, first, count, dest = sys.argv[1], sys.argv[2], int(sys.argv[3]), int(sys.argv[4]), sys.argv[5]
rng = np.random.default_rng(first); os.makedirs("/tmp/long", exist_ok=True)
def load(p): return np.frombuffer(subprocess.run(["ffmpeg", "-loglevel", "error", "-i", p, "-f", "f32le", "-ac", "1", "-ar", "16000", "-"], capture_output=True, check=True).stdout, np.float32)
tracks = sorted(glob.glob(music + "/**/*.flac", recursive=True)) if music != "-" else []
recs = []
for k, ch in enumerate(sorted(glob.glob(root + "/*/*"))[first::7][:count]):
    parts, refs, n = [], [], 0
    for line in open(glob.glob(ch + "/*.trans.txt")[0]):
        key, text = line.strip().split(" ", 1); a = load(f"{ch}/{key}.flac")
        parts.append(a); refs.append([n, n + len(a), text, ""]); n += len(a)
        if n > 16000 * 90: break
    x = np.concatenate(parts).astype(np.float64); kind = ["plain", "far", "music"][k % 3]
    if kind == "far": x = x * 0.02 + rng.standard_normal(n) * 0.0006
    if kind == "music" and tracks:
        m = load(tracks[int(rng.integers(len(tracks)))]).astype(np.float64); m = np.tile(m, n // len(m) + 1)[:n]
        x = x + m * np.sqrt(np.mean(x ** 2) / (np.mean(m ** 2) + 1e-12)) * 10 ** (-10 / 20)
    p = f"/tmp/long/{k}.pcm"; np.clip(x, -1, 1).astype(np.float32).tofile(p)
    recs.append({"name": f"long {kind} {os.path.basename(ch)}", "pcm": p, "seconds": n / 16000, "refs": refs, "sounds": []})
json.dump(recs, open(dest, "w"))
