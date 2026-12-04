#!/usr/bin/env python3
"""Whispered speech: Parakeet v3, Parakeet Ultra (whisper.cpp engine, as in the app) and IBM
Granite Speech 5.0 TurboCTC (transcribe.cpp) on the same audio, with the app's own audio
preparation (hum filter + level, or the whisper boost).

There is no freely downloadable English whispered-speech corpus with transcripts (wTIMIT and
CHAINS are licensed), so whispers are simulated from LibriSpeech test-other the usual way:
each 25 ms frame's spectral envelope (LPC, order 18) is kept and the voice is replaced by
noise (no pitch, like a real whisper), with the low frequencies removed. It is an
approximation: real whispers also change how people articulate.

Usage: whisper_compare.py <LibriSpeech/test-other dir> <parakeet-cli> <transcribe-cli>
                          <name=parakeet:model | name=transcribe:model> ..."""
import json, os, re, subprocess, sys, time, wave
import numpy as np
from scipy.signal import butter, lfilter, sosfilt

corpus, parakeet_cli, transcribe_cli = sys.argv[1:4]
models = [(a.split("=", 1)[0], *a.split("=", 1)[1].split(":", 1)) for a in sys.argv[4:]]
RATE, WORK = 16000, "/tmp/wh"
os.makedirs(WORK, exist_ok=True)
rng = np.random.default_rng(11)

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


# ---------------------------------------------------------------- simulated whisper
def lpc(frame, order=18):
    r = np.array([np.dot(frame[: len(frame) - k], frame[k:]) for k in range(order + 1)])
    if r[0] <= 1e-10: return np.r_[1.0, np.zeros(order)], 0.0
    r[0] *= 1.0001  # tiny white-noise correction keeps the recursion stable
    a, e = np.zeros(order + 1), r[0]
    a[0] = 1.0
    for i in range(1, order + 1):
        k = -(r[i] + np.dot(a[1:i], r[i - 1:0:-1])) / e
        a[1:i] = a[1:i] + k * a[i - 1:0:-1].copy()
        a[i] = k
        e *= 1 - k * k
    return a, max(e, 0.0)


high300 = butter(4, 300, "hp", fs=RATE, output="sos")


def whisper(x):
    pre = np.append(x[0], x[1:] - 0.97 * x[:-1])
    n, hop = 400, 200
    window = np.hanning(n)
    out = np.zeros(len(x) + n)
    for s in range(0, len(x) - n, hop):
        frame = pre[s:s + n] * window
        a, e = lpc(frame)
        if e <= 0: continue
        excitation = rng.standard_normal(n) * np.sqrt(e / n)
        out[s:s + n] += lfilter([1.0], a, excitation) * window
    y = lfilter([1.0], [1.0, -0.97], out[: len(x)])
    y = sosfilt(high300, y)
    return y * (np.sqrt(np.mean(x ** 2)) / (np.sqrt(np.mean(y ** 2)) + 1e-12))


# ---------------------------------------------------------------- the app's audio preparation (dsp.h)
hum = butter(2, 80, "hp", fs=RATE, output="sos")


def normalize(x, target=0.1, max_gain=8.0):
    frames = x[: len(x) // 320 * 320].reshape(-1, 320)
    levels = np.sort(np.sqrt(np.mean(frames ** 2, axis=1)))
    if not len(levels) or levels[len(levels) * 9 // 10] < 1e-5: return x
    return np.clip(x * np.clip(target / levels[len(levels) * 9 // 10], 0.5, max_gain), -0.98, 0.98)


def compress(x, target=0.09, max_gain=12.0):
    s = np.concatenate([[0.0], np.cumsum(x * x)])
    i = np.arange(len(x)); a = np.maximum(i - 160, 0); z = np.minimum(len(x), i + 161)
    rms = np.sqrt((s[z] - s[a]) / (z - a))
    desired = np.where(rms < 0.00005, 1.0, np.clip(target / np.maximum(rms, 1e-12), 1.0, max_gain))
    gains = np.empty(len(x)); g = 1.0
    for k, d in enumerate(desired):
        g += (d - g) * (0.02 if d < g else 0.001)
        gains[k] = g
    return np.clip(x * gains, -0.98, 0.98)


def app_default(x): return normalize(sosfilt(hum, x))
def app_boost(x): return compress(sosfilt(hum, x))


# ---------------------------------------------------------------- conditions (chunks up to 25 s)
gap = np.zeros(int(0.4 * RATE))
chunks, current = [], []
for a, t in utterances:
    if current and sum(len(x) for x, _ in current) + len(a) > 25 * RATE:
        chunks.append(current); current = []
    current.append((a, t))
if current: chunks.append(current)
whispered = {id(a): whisper(a) for a, _ in utterances}


def joined(parts, voice):
    out = []
    for i, (a, _) in enumerate(parts):
        if i: out.append(gap)
        out.append(voice(i, a))
    return np.concatenate(out)


def pink(n):
    spectrum = np.fft.rfft(rng.standard_normal(n)) / np.sqrt(np.arange(1, n // 2 + 2))
    return np.fft.irfft(spectrum, n)


def with_room_noise(x, parts):
    # Background 10 dB under the whispers (the quiet utterances).
    level = np.sqrt(np.mean(np.concatenate([0.056 * whispered[id(a)] for i, (a, _) in enumerate(parts) if i % 2]) ** 2)) if len(parts) > 1 else 0.01
    noise = pink(len(x)); noise *= level / (np.sqrt(np.mean(noise ** 2)) + 1e-12) / 10 ** (10 / 20)
    return x + noise


between = lambda i, a: 0.056 * whispered[id(a)] if i % 2 else a  # every other utterance whispered, -25 dB
conditions = {
    "clean speech": lambda p: app_default(joined(p, lambda i, a: a)),
    "whisper, close to the mic": lambda p: app_default(joined(p, lambda i, a: whispered[id(a)])),
    "whisper -25 dB between normal speech": lambda p: app_default(joined(p, between)),
    "  same + whisper boost": lambda p: app_boost(joined(p, between)),
    "  + room noise, whisper boost": lambda p: app_boost(with_room_noise(joined(p, between), p)),
}
files = {}
for c, (name, make) in enumerate(conditions.items()):
    for k, parts in enumerate(chunks):
        audio = make(parts)
        path = f"{WORK}/c{c}_{k}.wav"
        with wave.open(path, "wb") as w:
            w.setnchannels(1); w.setsampwidth(2); w.setframerate(RATE)
            w.writeframes((np.clip(audio, -1, 1) * 32767).astype(np.int16).tobytes())
        files.setdefault(name, []).append((path, parts))
every = [p for name in files for p, _ in files[name]]
audio_s = sum(os.path.getsize(p) - 44 for p in every) / 2 / RATE


def words(s): return re.sub(r"[^a-z0-9' ]", " ", s.lower().replace("-", " ")).split()


def tagged_errors(ref, tags, hyp):
    """Edit-distance alignment; each error is charged to the reference word it falls on (an
    insertion to the word before it). Returns errors and word counts per tag."""
    b = words(hyp); n, m = len(ref), len(b)
    d = np.zeros((n + 1, m + 1), dtype=np.int32); d[:, 0] = np.arange(n + 1); d[0, :] = np.arange(m + 1)
    for i in range(1, n + 1):
        for j in range(1, m + 1):
            d[i, j] = min(d[i - 1, j] + 1, d[i, j - 1] + 1, d[i - 1, j - 1] + (ref[i - 1] != b[j - 1]))
    wrong = {t: 0 for t in set(tags)}; count = {t: tags.count(t) for t in set(tags)}
    i, j = n, m
    while i > 0 or j > 0:
        if i > 0 and j > 0 and d[i, j] == d[i - 1, j - 1] + (ref[i - 1] != b[j - 1]):
            wrong[tags[i - 1]] += ref[i - 1] != b[j - 1]; i -= 1; j -= 1
        elif i > 0 and d[i, j] == d[i - 1, j] + 1:
            wrong[tags[i - 1]] += 1; i -= 1
        else:
            wrong[tags[max(i - 1, 0)] if tags else 0] += 1; j -= 1
    return wrong, count


texts, speed = {}, {}
for label, engine, model in models:
    started = time.time()
    if engine == "parakeet":
        args = [parakeet_cli, "-m", model, "-t", "4", "-np", "-otxt"]
        for p in every: args += ["-f", p]
        r = subprocess.run(args, capture_output=True, text=True)
        for p in every:
            texts[(label, p)] = open(p + ".txt").read() if os.path.isfile(p + ".txt") else ""
            if os.path.isfile(p + ".txt"): os.remove(p + ".txt")
    else:
        with open(f"{WORK}/list.txt", "w") as f: f.write("\n".join(every) + "\n")
        r = subprocess.run([transcribe_cli, "-m", model, "--threads", "4", "-q", "-l", "en", "--batch", f"{WORK}/list.txt", "--batch-jsonl"],
                           capture_output=True, text=True)
        for line in r.stdout.splitlines():
            try: item = json.loads(line)
            except ValueError: continue
            if "file" in item: texts[(label, item["file"])] = item.get("text", "")
    took = time.time() - started
    if r.returncode != 0: print(f"{label}: exit {r.returncode}: {r.stderr[-600:]}")
    speed[label] = audio_s / took
    print(f"{label}: {took:.0f} s for {audio_s / 60:.1f} min of audio ({audio_s / took:.1f}x real time on 4 CI cores, loading included)")

print("\nWord error rate % (lower is better). Clips that mix normal speech and whispers are")
print("scored on the whispered words only (alignment charges each error to the word it falls on).")
print(f"{'condition':40s}" + "".join(f"{label:>12s}" for label, _, _ in models))
for name, items in files.items():
    mixed = "between" in name or name.startswith("  ")
    row = f"{name:40s}"
    for label, _, _ in models:
        wrong = total = 0
        for path, parts in items:
            ref, tags = [], []
            for i, (_, t) in enumerate(parts):
                w = words(t); ref += w; tags += [int(mixed and i % 2 == 1)] * len(w)
            e, c = tagged_errors(ref, tags, texts.get((label, path), ""))
            key = 1 if mixed else 0
            wrong += e.get(key, 0); total += c.get(key, 0)
        row += f"{100.0 * wrong / max(1, total):12.2f}"
    print(row)

for name, items in files.items():
    path, parts = items[0]
    print(f"\n[{name}] reference: {' '.join(t for _, t in parts)[:170]}")
    for label, _, _ in models:
        print(f"  {label:10s}: {texts.get((label, path), '').strip()[:170]}")
