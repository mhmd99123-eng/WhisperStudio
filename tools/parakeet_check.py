#!/usr/bin/env python3
"""Parakeet TDT v3 checks for the app's engine (whisper.cpp v1.9.5).

1) Clip length: another Parakeet port lost text when the clip's mel frame count was a
   multiple of 8 plus one (the NeMo padding frame becomes an extra encoder frame). Here the
   same clips are cut to every remainder of floor(samples / 160) mod 8 and the words compared.
2) Mixed English/Spanish: the whole clip, then each Spanish stretch re-read on its own
   (what the gap-fill pass does), and Whisper Turbo on the same stretch for comparison.

Usage: parakeet_check.py <bin dir> <parakeet model> [<turbo model>]"""
import os, re, subprocess, sys, time, wave
import array

bin_dir, parakeet = sys.argv[1], sys.argv[2]
turbo = sys.argv[3] if len(sys.argv) > 3 and os.path.isfile(sys.argv[3]) else None
work = "/tmp/pk"
os.makedirs(work, exist_ok=True)
RATE = 16000


def say(text, voice, name):
    raw, out = f"{work}/{name}.raw.wav", f"{work}/{name}.wav"
    subprocess.run(["espeak-ng", "-v", voice, "-s", "155", "-w", raw, text], check=True)
    subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-i", raw, "-ar", "16000", "-ac", "1", "-sample_fmt", "s16", out], check=True)
    return read(out)


def read(path):
    with wave.open(path) as w:
        assert w.getframerate() == RATE and w.getnchannels() == 1 and w.getsampwidth() == 2, path
        data = array.array("h"); data.frombytes(w.readframes(w.getnframes()))
    return data


def write(samples, path):
    with wave.open(path, "wb") as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(RATE); w.writeframes(samples.tobytes())
    return path


def trim_silence(samples, level=300):
    """Drops the quiet tail so speech runs to the very end of the clip."""
    end = len(samples)
    while end > 0 and abs(samples[end - 1]) < level: end -= 1
    start = 0
    while start < end and abs(samples[start]) < level: start += 1
    return samples[max(0, start - 800):min(len(samples), end + 160)]


def words(s):
    return re.sub(r"[^\w\s']", " ", s.lower()).split()


def para(path):
    t = time.time()
    r = subprocess.run([f"{bin_dir}/parakeet-cli", "-m", parakeet, "-f", path, "-t", "4", "-ps"], capture_output=True, text=True)
    text = re.sub(r"\s+", " ", " ".join(l for l in r.stdout.splitlines() if l.strip())).strip()
    timing = []
    for line in r.stderr.splitlines():
        m = re.search(r't0=\s*(\d+).*?t1=\s*(\d+).*"(.*)"', line)
        if m and "word_start=true" in line: timing.append((int(m.group(1)) / 100, m.group(3).replace("▁", "")))
    if not text and r.returncode != 0: text = "ERROR: " + (r.stderr.strip().splitlines() or ["?"])[-1]
    return text, time.time() - t, timing


def whisper(path, lang):
    r = subprocess.run([f"{bin_dir}/whisper-cli", "-m", turbo, "-f", path, "-l", lang, "-nt", "-np", "-t", "4"], capture_output=True, text=True)
    return re.sub(r"\s+", " ", r.stdout).strip() or "(nothing)"


# ---------------------------------------------------------------- 1) clip length
print("=== 1) Clip length: words per remainder of floor(samples/160) mod 8 (another port lost text at 0)")
sources = []
sample = "/tmp/wcpp/samples/jfk.wav"
if os.path.isfile(sample):
    subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-i", sample, "-ar", "16000", "-ac", "1", "-sample_fmt", "s16", f"{work}/jfk16.wav"], check=True)
    sources.append(("jfk (speech to the end)", trim_silence(read(f"{work}/jfk16.wav"))))
sources.append(("espeak 20 s (speech to the end)", trim_silence(say(
    "The council met on Tuesday to review the budget for the new library. Several members asked why the costs had risen "
    "so quickly, and the director explained that steel prices doubled last spring. After a long debate they agreed to "
    "delay the vote until the next meeting, when the final numbers will be ready for everyone to read carefully.", "en-us", "para"))))
sources.append(("espeak 5 s (speech to the end)", trim_silence(say("Please call me back before nine tonight, it is urgent.", "en-us", "short"))))
bad = 0
for label, base in sources:
    frames = len(base) // 160
    print(f"\n--- {label}: {len(base) / RATE:.2f} s")
    counts = {}
    for cut in range(0, 24):  # 24 consecutive frame counts: every remainder three times
        f = frames - cut
        for extra in (0, 159):
            n = f * 160 + extra
            if n > len(base): continue
            text, took, _ = para(write(base[:n], f"{work}/len.wav"))
            counts.setdefault(f % 8, []).append((n, len(words(text)), text))
    best = max(c for v in counts.values() for _, c, _ in v)
    for r in sorted(counts):
        cells = " ".join(f"{c:3d}" for _, c, _ in counts[r])
        flag = "  <-- fewer words" if any(c < best - 1 for _, c, _ in counts[r]) else ""
        print(f"  remainder {r}: words {cells}{flag}")
    for r in sorted(counts):
        for n, c, text in counts[r]:
            if c < best - 1:
                bad += 1
                print(f"    lost at {n} samples (frames {n // 160}, remainder {r}): {c}/{best} | {text}")
print(f"\nclip-length losses: {bad}")

# ---------------------------------------------------------------- 2) mixed English / Spanish
print("\n=== 2) Mixed English / Spanish")
parts = [
    ("en", "So yesterday I went to the market with my cousin", "en-us"),
    ("es", "y compramos muchas frutas frescas", "es"),
    ("en", "because the prices were really good.", "en-us"),
    ("es", "Mi madre siempre dice que la fruta de temporada es la mejor.", "es"),
    ("en", "Anyway, we cooked dinner together", "en-us"),
    ("es", "con un poco de arroz y pollo", "es"),
    ("en", "and it was amazing.", "en-us"),
]
mixed = array.array("h"); spans = []
gap = array.array("h", [0] * (RATE // 8))  # 125 ms between phrases, like a speaker switching mid-sentence
for i, (lang, text, voice) in enumerate(parts):
    clip = trim_silence(say(text, voice, f"part{i}"))
    start = len(mixed); mixed.extend(clip); spans.append((lang, text, start, len(mixed))); mixed.extend(gap)
write(mixed, f"{work}/mixed.wav")
full, took, timing = para(f"{work}/mixed.wav")
print(f"whole clip ({len(mixed) / RATE:.1f} s, {took:.1f}s): {full}")
if turbo: print(f"Turbo auto, whole clip: {whisper(f'{work}/mixed.wav', 'auto')}")
for lang, text, a, z in spans:
    heard = [w for t, w in timing if a / RATE - 0.1 <= t <= z / RATE + 0.05]
    print(f"\n  [{lang}] said:  {text}")
    print(f"       whole clip heard here: {' '.join(heard) or '(nothing)'}")
    if lang == "es":
        margin = RATE // 2  # half a second each side, as the gap-fill pass reads it
        alone, took, _ = para(write(mixed[max(0, a - margin):min(len(mixed), z + margin)], f"{work}/alone.wav"))
        print(f"       re-read alone:          {alone}  ({took:.1f}s)")
        tight, _, _ = para(write(mixed[a:z], f"{work}/tight.wav"))
        print(f"       re-read, no margin:     {tight}")
        if turbo:
            print(f"       Turbo es, alone:        {whisper(f'{work}/alone.wav', 'es')}")
            print(f"       Turbo auto, alone:      {whisper(f'{work}/alone.wav', 'auto')}")
