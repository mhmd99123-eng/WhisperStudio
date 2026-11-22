#!/usr/bin/env python3
"""Parakeet models side by side on real read speech (LibriSpeech test-other) under the
conditions the app meets: a quiet voice between normal speech, a far/very quiet recording,
steady noise, wind-like noise and music-like sound. Chunks of up to 25 s, like the app's
windows. Prints word error rate per condition and model (lower is better).

Usage: ultra_compare.py <bin dir> <LibriSpeech/test-other dir> <name=model> [<name=model> ...]"""
import os, re, subprocess, sys, time, wave
import numpy as np

bin_dir, corpus = sys.argv[1], sys.argv[2]
models = [a.split("=", 1) for a in sys.argv[3:]]
RATE, WORK = 16000, "/tmp/cmp"
os.makedirs(WORK, exist_ok=True)
rng = np.random.default_rng(7)

# ---------------------------------------------------------------- utterances
transcripts = {}
for root, _, files in os.walk(corpus):
    for f in files:
        if f.endswith(".trans.txt"):
            for line in open(os.path.join(root, f)):
                key, text = line.strip().split(" ", 1)
                transcripts[os.path.join(root, key + ".flac")] = text
paths = sorted(transcripts)
picked = paths[:: max(1, len(paths) // 60)][:60]


def load(path):
    raw = subprocess.run(["ffmpeg", "-loglevel", "error", "-i", path, "-f", "f32le", "-ac", "1", "-ar", str(RATE), "-"],
                         capture_output=True, check=True).stdout
    return np.frombuffer(raw, dtype=np.float32).astype(np.float64)


utterances = [(load(p), transcripts[p]) for p in picked]
utterances = [(a, t) for a, t in utterances if 2 * RATE <= len(a) <= 16 * RATE][:40]
print(f"{len(utterances)} utterances, {sum(len(a) for a, _ in utterances) / RATE / 60:.1f} min of speech")

gap = np.zeros(int(0.4 * RATE))
chunks, current = [], []
for a, t in utterances:
    if current and sum(len(x) for x, _ in current) + len(a) > 25 * RATE:
        chunks.append(current); current = []
    current.append((a, t))
if current: chunks.append(current)


def joined(parts, scale=lambda i: 1.0):
    audio = []
    for i, (a, _) in enumerate(parts):
        if i: audio.append(gap)
        audio.append(a * scale(i))
    return np.concatenate(audio)


def rms(x):
    return float(np.sqrt(np.mean(x ** 2))) if len(x) else 0.0


def mix(speech, noise, snr):
    level = rms(speech[np.abs(speech) > 1e-4]) or 1e-3
    noise = noise[: len(speech)] * level / (rms(noise) or 1) / 10 ** (snr / 20)
    return speech + noise


def brown(n):
    x = np.cumsum(rng.standard_normal(n))
    x -= np.convolve(x, np.ones(800) / 800, mode="same")  # drift out, keeps the rumble
    gusts = 0.5 + 0.5 * np.sin(2 * np.pi * np.cumsum(rng.uniform(0.15, 0.5, n)) / RATE) ** 2
    return x * gusts


def music(n):
    t = np.arange(n) / RATE
    chords = [(220.0, 277.2, 329.6), (196.0, 246.9, 293.7), (174.6, 220.0, 261.6), (196.0, 246.9, 311.1)]
    out = np.zeros(n)
    for start in range(0, n, RATE):
        notes = chords[(start // RATE) % len(chords)]
        seg = slice(start, min(n, start + RATE))
        envelope = np.exp(-3 * (t[seg] - t[start]))
        for f in notes:
            for h in range(1, 5):
                out[seg] += envelope * np.sin(2 * np.pi * f * h * t[seg]) / h
        out[seg] += 0.8 * envelope * np.sin(2 * np.pi * notes[0] / 2 * t[seg])  # bass
    for beat in range(0, n, RATE // 4):  # hi-hat
        k = min(n, beat + 600)
        out[beat:k] += rng.standard_normal(k - beat) * np.exp(-np.arange(k - beat) / 120) * 0.6
    return out


conditions = {
    "clean": lambda parts: joined(parts),
    "quiet voice (-20 dB) between normal speech": lambda parts: joined(parts, lambda i: 0.1 if i % 2 else 1.0),
    "far / very quiet (-30 dB)": lambda parts: (lambda s: s + rng.standard_normal(len(s)) * 10 ** (-70 / 20))(joined(parts) * 0.03),
    "steady noise, SNR 5 dB": lambda parts: (lambda s: mix(s, rng.standard_normal(len(s)), 5))(joined(parts)),
    "wind-like, SNR 0 dB": lambda parts: (lambda s: mix(s, brown(len(s)), 0))(joined(parts)),
    "music-like, SNR 5 dB": lambda parts: (lambda s: mix(s, music(len(s)), 5))(joined(parts)),
}

files = {}
for c, (name, make) in enumerate(conditions.items()):
    for k, parts in enumerate(chunks):
        audio = make(parts)
        peak = np.max(np.abs(audio))
        if peak > 0.99: audio *= 0.99 / peak
        path = f"{WORK}/c{c}_{k}.wav"
        with wave.open(path, "wb") as w:
            w.setnchannels(1); w.setsampwidth(2); w.setframerate(RATE)
            w.writeframes((audio * 32767).astype(np.int16).tobytes())
        files.setdefault(name, []).append((path, " ".join(t for _, t in parts)))


def words(s):
    return re.sub(r"[^a-z0-9' ]", " ", s.lower().replace("-", " ")).split()


def errors(ref, hyp):
    a, b = words(ref), words(hyp)
    d = list(range(len(b) + 1))
    for i in range(1, len(a) + 1):
        prev, d[0] = d[0], i
        for j in range(1, len(b) + 1):
            prev, d[j] = d[j], min(d[j] + 1, d[j - 1] + 1, prev + (a[i - 1] != b[j - 1]))
    return d[len(b)], len(a)


results = {}
for label, model in models:
    every = [p for name in files for p, _ in files[name]]
    started = time.time()
    args = [f"{bin_dir}/parakeet-cli", "-m", model, "-t", "4", "-np", "-otxt"]
    for p in every: args += ["-f", p]
    r = subprocess.run(args, capture_output=True, text=True)
    took = time.time() - started
    if r.returncode != 0: print(f"{label}: exit {r.returncode}: {r.stderr[-400:]}")
    for name in files:
        wrong = total = 0
        for path, ref in files[name]:
            out = path + ".txt"
            hyp = open(out).read() if os.path.isfile(out) else ""
            if os.path.isfile(out): os.replace(out, f"{path}.{label}.txt")
            e, n = errors(ref, hyp); wrong += e; total += n
        results[(label, name)] = 100.0 * wrong / max(1, total)
    audio_s = sum(os.path.getsize(p) - 44 for p in every) / 2 / RATE
    print(f"{label}: {took:.0f} s for {audio_s / 60:.1f} min of audio ({audio_s / took:.1f}x real time)")

print("\nWord error rate % (lower is better)")
print(f"{'condition':45s}" + "".join(f"{label:>14s}" for label, _ in models))
for name in files:
    print(f"{name:45s}" + "".join(f"{results[(label, name)]:14.2f}" for label, _ in models))
# One example per condition, so the kind of mistakes can be seen.
for name in files:
    path, ref = files[name][0]
    print(f"\n[{name}] reference: {ref[:160]}")
    for label, _ in models:
        out = f"{path}.{label}.txt"
        print(f"  {label:10s}: {(open(out).read().strip() if os.path.isfile(out) else '')[:160]}")
