#!/usr/bin/env python3
"""Measures the app's native engine (tools/engine_harness, built from the app's own engine.cpp)
on long recordings made from real read speech (LibriSpeech test-other), the way a video looks
to the app: talk with pauses, whispers and quiet voices between normal speech, music under the
talk, two voices overlapping, and whispers in a noisy room.

Per recording and settings profile:
  WER        word error rate of the cues (%), and with every gap-fill suggestion accepted
  special    errors on the whispered / quiet / overlapped words only (%)
  del / ins  words left out / words written that nobody said (cues and suggestions)
  in sounds  words written over breaths, hums, sighs and laughs (made-up words: should be 0)
  silence    share of cue time that lies where nobody speaks (%)
  onset      median distance from a sentence start (after a pause) to the nearest cue start (ms)

With --base, the same is run on an older build and a regression fails the check.

Usage: engine_eval.py <LibriSpeech/test-other> <model> <vad model> --head <harness> [--base <harness>]"""
import argparse, json, os, re, statistics, subprocess, sys, time, wave
import numpy as np
from scipy.signal import butter, lfilter, sosfilt

ap = argparse.ArgumentParser()
ap.add_argument("corpus"); ap.add_argument("model"); ap.add_argument("vad")
ap.add_argument("--head", required=True); ap.add_argument("--base")
ap.add_argument("--threads", default=str(min(4, os.cpu_count() or 4)))
ap.add_argument("--profile", action="append", default=[], help="NAME=key=value,key=value (replaces the default profiles)")
ap.add_argument("--only", default="", help="comma-separated recording names to run")
ap.add_argument("--base-vad", default="", help="speech detector for the base build (default: the same as head), to compare detector versions")
ap.add_argument("--smart-model", default="", help="smart transcription model: re-reads doubtful cues and missing stretches (as the app does)")
ap.add_argument("--smart-sure", default="50,70", type=lambda v: [int(x) for x in v.split(",")], help="lowest word confidence kept from a missing stretch, one result column each")
ap.add_argument("--sentences", default=16, type=int, help="sentences per recording")
ap.add_argument("--seed", default=23, type=int, help="which sentences and how they are laid out")
ap.add_argument("--surround", default="", help="decoder harness (tools/decode_harness): also build 5.1 and stereo films from the music recordings (and talk, in stereo) and decode them with the plain and the dialogue mix")
ap.add_argument("--denoise", default="", help="ATTEN[:MIX]: clean every recording with DPDFNet (the app's 16 kHz model, ATTEN dB cap) before the engine; MIX < 1 keeps that share of the cleaned sound and the rest of the original")
ap.add_argument("--denoise-model", default="", help="DPDFNet ONNX model (16 kHz) for --denoise")
ap.add_argument("--normalize", nargs="?", const="I=-16:TP=-1.5:LRA=11", default="", help="loudness-normalize every recording with FFmpeg's loudnorm (EBU R128) before the engine; optionally override the filter args, e.g. --normalize I=-23:TP=-2:LRA=7")
ap.add_argument("--music-dir", default="", help="real music (audio files) for the music recordings, instead of the generated one")
ap.add_argument("--dump", default="", help="only build the recordings and write them (pcm path, references) to this JSON file")
args = ap.parse_args()
RATE, WORK = 16000, "/tmp/eval"
os.makedirs(WORK, exist_ok=True)
rng = np.random.default_rng(args.seed)

# ---------------------------------------------------------------- speech
transcripts = {}
for root, _, files in os.walk(args.corpus):
    for f in files:
        if f.endswith(".trans.txt"):
            for line in open(os.path.join(root, f)):
                key, text = line.strip().split(" ", 1)
                transcripts[os.path.join(root, key + ".flac")] = text
paths = sorted(transcripts)
order = rng.permutation(len(paths))


def load(path):
    raw = subprocess.run(["ffmpeg", "-loglevel", "error", "-i", path, "-f", "f32le", "-ac", "1", "-ar", str(RATE), "-"],
                         capture_output=True, check=True).stdout
    return np.frombuffer(raw, dtype=np.float32).astype(np.float64)


pool = []
for i in order:
    a = load(paths[i])
    if 3 * RATE <= len(a) <= 12 * RATE: pool.append((a, transcripts[paths[i]]))
    if len(pool) >= max(144, 9 * args.sentences): break


def take(n):
    global pool
    out, pool = pool[:n], pool[n:]
    return out


def bounds(x):
    """Speech inside an utterance: 20 ms frames above a tenth of its loud level."""
    f = x[: len(x) // 320 * 320].reshape(-1, 320)
    level = np.sqrt(np.mean(f ** 2, axis=1))
    on = np.nonzero(level > 0.1 * np.percentile(level, 95))[0]
    return (on[0] * 320, (on[-1] + 1) * 320) if len(on) else (0, len(x))


def lpc(frame, order=18):
    r = np.array([np.dot(frame[: len(frame) - k], frame[k:]) for k in range(order + 1)])
    if r[0] <= 1e-10: return np.r_[1.0, np.zeros(order)], 0.0
    r[0] *= 1.0001
    a, e = np.zeros(order + 1), r[0]; a[0] = 1.0
    for i in range(1, order + 1):
        k = -(r[i] + np.dot(a[1:i], r[i - 1:0:-1])) / e
        a[1:i] = a[1:i] + k * a[i - 1:0:-1].copy(); a[i] = k; e *= 1 - k * k
    return a, max(e, 0.0)


high300 = butter(4, 300, "hp", fs=RATE, output="sos")


def whisper(x):
    """Simulated whisper: each 25 ms frame's spectral envelope driven by noise (no voice)."""
    pre = np.append(x[0], x[1:] - 0.97 * x[:-1])
    n, hop, window = 400, 200, np.hanning(400)
    out = np.zeros(len(x) + n)
    for s in range(0, len(x) - n, hop):
        a, e = lpc(pre[s:s + n] * window)
        if e > 0: out[s:s + n] += lfilter([1.0], a, rng.standard_normal(n) * np.sqrt(e / n)) * window
    y = sosfilt(high300, lfilter([1.0], [1.0, -0.97], out[: len(x)]))
    return y * np.sqrt(np.mean(x ** 2)) / (np.sqrt(np.mean(y ** 2)) + 1e-12)


def pink(n):
    s = np.fft.rfft(rng.standard_normal(n)) / np.sqrt(np.arange(1, n // 2 + 2))
    return np.fft.irfft(s, n)


real_music = sorted(os.path.join(d, f) for d, _, names in os.walk(args.music_dir) for f in names if f.endswith((".flac", ".wav"))) if args.music_dir else []


def music(n):
    if real_music:
        for _ in range(20):
            x = load(real_music[int(rng.integers(0, len(real_music)))])
            if len(x) < 5 * RATE: continue
            x = np.tile(x, n // len(x) + 1); at = int(rng.integers(0, len(x) - n + 1)); x = x[at:at + n]
            if rms(x) > 1e-3: return x
    t = np.arange(n) / RATE
    chords = [(220.0, 277.2, 329.6), (196.0, 246.9, 293.7), (174.6, 220.0, 261.6), (196.0, 246.9, 311.1)]
    out = np.zeros(n)
    for start in range(0, n, RATE):
        notes = chords[(start // RATE) % len(chords)]
        seg = slice(start, min(n, start + RATE)); env = np.exp(-3 * (t[seg] - t[start]))
        for f in notes:
            for h in range(1, 5): out[seg] += env * np.sin(2 * np.pi * f * h * t[seg]) / h
        out[seg] += 0.8 * env * np.sin(2 * np.pi * notes[0] / 2 * t[seg])
    for beat in range(0, n, RATE // 4):
        k = min(n, beat + 600); out[beat:k] += rng.standard_normal(k - beat) * np.exp(-np.arange(k - beat) / 120) * 0.6
    return out


def rms(x): return float(np.sqrt(np.mean(x ** 2))) if len(x) else 0.0


# ---------------------------------------------------------------- recordings
def recording(name, parts, overlap=False, bed=None):
    """parts: (audio, text, tag, gain); laid out with pauses (or overlapping pairs)."""
    track = np.zeros(int(1.0 * RATE)); refs = []
    i = 0
    while i < len(parts):
        a, text, tag, gain = parts[i]
        b0, b1 = bounds(a)
        at = len(track)
        if overlap and i + 1 < len(parts):
            a2, text2, tag2, gain2 = parts[i + 1]
            c0, c1 = bounds(a2)
            at2 = at + b1 - c0 - int(1.0 * RATE)  # the second voice starts 1 s before the first ends
            end = max(at + len(a), at2 + len(a2))
            track = np.concatenate([track, np.zeros(end - len(track))])
            track[at:at + len(a)] += a * gain; track[at2:at2 + len(a2)] += a2 * gain2
            refs += [(at + b0, at + b1, text, tag), (at2 + c0, at2 + c1, text2, tag2)]
            i += 2
        else:
            track = np.concatenate([track, a * gain]); refs.append((at + b0, at + b1, text, tag)); i += 1
        track = np.concatenate([track, np.zeros(int(rng.uniform(0.35, 1.6) * RATE))])
    dialogue = track.copy()
    if bed is not None: track = bed(track, refs)
    track = np.clip(track, -1, 1)
    pcm = f"{WORK}/{name}.pcm"
    track.astype(np.float32).tofile(pcm)
    return {"name": name, "pcm": pcm, "refs": sorted(refs), "seconds": len(track) / RATE, "dialogue": dialogue, "bed": track - np.clip(dialogue, -1, 1)}


def music_bed(track, refs):
    m = music(len(track)); speech = np.concatenate([track[s:e] for s, e, _, _ in refs])
    return track + m * rms(speech) / rms(m) / 10 ** (5 / 20)


def room_bed(track, refs):
    quiet = [track[s:e] for s, e, _, tag in refs if tag]
    n = pink(len(track)); level = rms(np.concatenate(quiet)) if quiet else 0.01
    return track + n * level / rms(n) / 10 ** (10 / 20)


# ---------------------------------------------------------------- sounds that are not words
def resonate(x, f, bw):
    r = np.exp(-np.pi * bw / RATE); th = 2 * np.pi * f / RATE
    return lfilter([1 - r], [1, -2 * r * np.cos(th), r * r], x)


def voiced(n, f0a, f0b, formants, breath=0.2):
    """A wordless voice: glottal pulses (pitch gliding f0a -> f0b) through formants."""
    phase = np.cumsum(np.linspace(f0a, f0b, n) / RATE)
    src = lfilter([1.0], [1.0, -0.95], (np.diff(np.floor(phase), prepend=0.0) > 0).astype(float))
    src = src + breath * rng.standard_normal(n) * np.std(src)
    y = sum(g * resonate(src, f, bw) for f, bw, g in formants)
    return y * np.sin(np.linspace(0, np.pi, n)) ** 0.7


AH = [(750, 90, 1.0), (1200, 110, 0.6), (2600, 160, 0.25)]
MM = [(260, 70, 1.0), (2200, 220, 0.12)]


def breath(n):
    band = butter(2, [400, 2600], "bp", fs=RATE, output="sos")
    env = np.concatenate([np.linspace(0, 1, n // 3), np.linspace(1, 0, n - n // 3)]) ** 1.5
    return sosfilt(band, rng.standard_normal(n)) * env


def laugh():
    out = []
    for _ in range(int(rng.integers(4, 7))):
        k = int(0.12 * RATE)
        out += [voiced(k, rng.uniform(230, 300), rng.uniform(200, 260), AH, breath=0.6), np.zeros(int(0.08 * RATE))]
    return np.concatenate(out)


def sound():
    kind = rng.integers(0, 4)
    if kind == 0: x = breath(int(rng.uniform(0.5, 1.1) * RATE))
    elif kind == 1: x = voiced(int(rng.uniform(0.6, 1.4) * RATE), rng.uniform(170, 220), rng.uniform(120, 160), MM)
    elif kind == 2: x = voiced(int(rng.uniform(0.8, 1.5) * RATE), rng.uniform(220, 280), rng.uniform(140, 180), AH, breath=1.2)
    else: x = laugh()
    return x


def with_sounds(name, n, bed=None):
    """Sentences, with two or three breaths, hums, sighs or laughs (no words) between them."""
    track = np.zeros(RATE); refs = []; sounds = []
    speech = take(n)
    level = rms(np.concatenate([a for a, _ in speech]))
    for a, text in speech:
        b0, b1 = bounds(a); at = len(track)
        track = np.concatenate([track, a]); refs.append((at + b0, at + b1, text, ""))
        for _ in range(int(rng.integers(2, 4))):
            track = np.concatenate([track, np.zeros(int(rng.uniform(0.3, 0.9) * RATE))])
            x = sound(); x = x * level * 10 ** (rng.uniform(-14, -4) / 20) / (rms(x) + 1e-12)
            sounds.append((len(track), len(track) + len(x))); track = np.concatenate([track, x])
        track = np.concatenate([track, np.zeros(int(rng.uniform(0.35, 1.2) * RATE))])
    dialogue = track.copy()
    if bed is not None: track = bed(track, refs)
    track = np.clip(track, -1, 1)
    pcm = f"{WORK}/{name}.pcm"
    track.astype(np.float32).tofile(pcm)
    return {"name": name, "pcm": pcm, "refs": refs, "sounds": sounds, "seconds": len(track) / RATE, "dialogue": dialogue, "bed": track - np.clip(dialogue, -1, 1)}


def plain(n, tag="", gain=1.0): return [(a, t, tag, gain * 10 ** (rng.uniform(-4, 4) / 20)) for a, t in take(n)]


def alternating(n, make, tag, gain):
    out = []
    for k, (a, t) in enumerate(take(n)):
        out.append((make(a), t, tag, gain) if k % 2 else (a, t, "", 1.0))
    return out


N = args.sentences
recordings = [
    recording("talk", plain(N)),
    recording("whispers", alternating(N, whisper, "whisper", 0.056)),
    recording("quiet voice", alternating(N, lambda a: a, "quiet", 0.1)),
    recording("music under talk", plain(N), bed=music_bed),
    recording("overlapping voices", [(a, t, "overlap" if k % 2 else "", 0.5 if k % 2 else 1.0) for k, (a, t) in enumerate(take(N))], overlap=True),
    recording("whispers in a room", alternating(N, whisper, "whisper", 0.056), bed=room_bed),
    recording("whispers under music", alternating(N, whisper, "whisper", 0.056), bed=music_bed),
    with_sounds("sounds without words", N // 2, bed=music_bed),
]


def surround(rec):
    """The recording as a 5.1 film (AAC, as downloads often are): dialogue in the centre, the
    music in front left/right, a quieter copy of it with room noise in the surrounds, its bass
    in the LFE. Decoded with the app's code twice: the plain mix and the dialogue mix."""
    n = len(rec["dialogue"]); bed = rec["bed"]; delay = int(0.007 * RATE)
    right = np.concatenate([np.zeros(delay), bed[: n - delay]])
    room = pink(n); room *= 0.3 * rms(bed) / (rms(room) + 1e-12)
    lfe = sosfilt(butter(4, 120, "lp", fs=RATE, output="sos"), bed)
    channels = [bed, right, rec["dialogue"], lfe, 0.5 * bed + room, 0.5 * right + room]  # FL FR FC LFE BL BR
    data = np.clip(np.stack(channels, axis=1), -1, 1).astype(np.float32)
    raw, film = f"{WORK}/{rec['name']}.f32", f"{WORK}/{rec['name']}.mp4"
    data.tofile(raw)
    subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-f", "f32le", "-ar", str(RATE), "-ac", "6", "-channel_layout", "5.1", "-i", raw,
                    "-ar", "48000", "-c:a", "aac", "-b:a", "384k", film], check=True)
    out = []
    for mode in ("plain", "dialogue"):
        pcm = f"{WORK}/{rec['name']} 5.1 {mode}.pcm"
        r = subprocess.run([args.surround, film, pcm] + (["dialogue"] if mode == "dialogue" else []))
        if r.returncode != 0: sys.exit(f"decoder failed on {film} ({mode})")
        out.append(dict(rec, name=f"{rec['name']} · 5.1 {mode}", pcm=pcm))
    return out


def stereo_film(rec):
    """The recording as a stereo film: dialogue in the middle (both channels), the music spread
    (right channel 7 ms later) and a little room noise of its own in each channel."""
    n = len(rec["dialogue"]); bed = rec["bed"]; delay = int(0.007 * RATE)
    right = np.concatenate([np.zeros(delay), bed[: n - delay]])
    rooms = [pink(n) for _ in range(2)]
    level = 0.15 * rms(bed) if rms(bed) > 0 else 0.0
    rooms = [x * level / (rms(x) + 1e-12) for x in rooms]
    data = np.clip(np.stack([rec["dialogue"] + bed + rooms[0], rec["dialogue"] + right + rooms[1]], axis=1), -1, 1).astype(np.float32)
    raw, film = f"{WORK}/{rec['name']}.st.f32", f"{WORK}/{rec['name']}.st.mp4"
    data.tofile(raw)
    subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-f", "f32le", "-ar", str(RATE), "-ac", "2", "-i", raw,
                    "-ar", "48000", "-c:a", "aac", "-b:a", "256k", film], check=True)
    out = []
    for mode in ("plain", "dialogue"):
        pcm = f"{WORK}/{rec['name']} stereo {mode}.pcm"
        r = subprocess.run([args.surround, film, pcm] + (["dialogue"] if mode == "dialogue" else []))
        if r.returncode != 0: sys.exit(f"decoder failed on {film} ({mode})")
        out.append(dict(rec, name=f"{rec['name']} · stereo {mode}", pcm=pcm))
    return out


if args.surround:
    films = [r for r in recordings if "music" in r["name"] or "sounds" in r["name"]]
    for rec in films: recordings += surround(rec)
    for rec in films + [r for r in recordings if r["name"] == "talk"]: recordings += stereo_film(rec)
if args.only: recordings = [r for r in recordings if r["name"] in args.only.split(",")]
if args.normalize:
    for r in recordings:
        dest = r["pcm"][:-4] + ".norm.pcm"
        subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-f", "f32le", "-ar", str(RATE), "-ac", "1", "-i", r["pcm"],
                        "-af", f"loudnorm={args.normalize}", "-f", "f32le", "-ar", str(RATE), "-ac", "1", dest], check=True)
        r["pcm"] = dest
        print(f"normalized {r['name']}: loudnorm {args.normalize}")
if args.denoise:
    import sherpa_onnx
    atten, _, mix = args.denoise.partition(":"); mix = float(mix or 1)
    cleaner = sherpa_onnx.OfflineSpeechDenoiser(sherpa_onnx.OfflineSpeechDenoiserConfig(
        model=sherpa_onnx.OfflineSpeechDenoiserModelConfig(
            dpdfnet=sherpa_onnx.OfflineSpeechDenoiserDpdfNetModelConfig(model=args.denoise_model, attenuation_limit_db=float(atten)), num_threads=4)))
    for r in recordings:
        x = np.fromfile(r["pcm"], dtype=np.float32)
        y = np.array(cleaner(x, RATE).samples, dtype=np.float32)
        y = np.concatenate([y, np.zeros(max(0, len(x) - len(y)), dtype=np.float32)])[: len(x)]
        out = (mix * y + (1 - mix) * x).astype(np.float32)
        r["pcm"] = r["pcm"][:-4] + f".dn{atten}x{mix}.pcm"; out.tofile(r["pcm"])
        print(f"cleaned {r['name']}: DPDFNet {atten} dB, mix {mix}")
for r in recordings: print(f"{r['name']}: {r['seconds']:.0f} s, {len(r['refs'])} sentences")
if args.dump:
    with open(args.dump, "w") as out:
        json.dump([{"name": r["name"], "pcm": r["pcm"], "seconds": r["seconds"], "refs": [[int(a), int(b), t, tag] for a, b, t, tag in r["refs"]], "sounds": [[int(a), int(b)] for a, b in r.get("sounds", [])]} for r in recordings], out)
    sys.exit(0)

# Settings as the app passes them (enhance: 1 level, 2 whisper boost, 16 skip nothing, 32 gap fill,
# 128 strong boost).
profiles = {
    "default": ["sensitivity=1", "enhance=1", "second=1", "adaptive=1"],
    # The whisper boost as before (strong, 128): compared with older builds, which read it so.
    # The smart boost is measured against it in the boost lab.
    "whispers": ["sensitivity=2", "enhance=179", "second=1"],
}
if args.profile:
    profiles = {p.split("=", 1)[0]: p.split("=", 1)[1].split(",") for p in args.profile}


# ---------------------------------------------------------------- scoring
def words(s): return re.sub(r"[^a-z0-9' ]", " ", s.lower().replace("-", " ")).split()


def tagged_errors(ref, tags, hyp):
    b = words(hyp); n, m = len(ref), len(b)
    d = np.zeros((n + 1, m + 1), dtype=np.int32); d[:, 0] = np.arange(n + 1); d[0, :] = np.arange(m + 1)
    for i in range(1, n + 1):
        row, prev = d[i], d[i - 1]
        for j in range(1, m + 1):
            row[j] = min(prev[j] + 1, row[j - 1] + 1, prev[j - 1] + (ref[i - 1] != b[j - 1]))
    wrong = {t: 0 for t in set(tags)}; i, j = n, m
    global last_ops
    last_ops = {"del": 0, "ins": 0}
    while i > 0 or j > 0:
        if i > 0 and j > 0 and d[i, j] == d[i - 1, j - 1] + (ref[i - 1] != b[j - 1]):
            wrong[tags[i - 1]] += ref[i - 1] != b[j - 1]; i -= 1; j -= 1
        elif i > 0 and d[i, j] == d[i - 1, j] + 1:
            wrong[tags[i - 1]] += 1; i -= 1; last_ops["del"] += 1
        else:
            wrong[tags[max(i - 1, 0)]] += 1; j -= 1; last_ops["ins"] += 1
    return wrong, {t: tags.count(t) for t in set(tags)}


last_ops = {"del": 0, "ins": 0}


def score(rec, items):
    ref, tags = [], []
    for _, _, text, tag in rec["refs"]:
        w = words(text); ref += w; tags += [tag] * len(w)
    cues = [x for x in items if x["type"] == "cue"]; gaps = [x for x in items if x["type"] == "gap"]
    cue_text = " ".join(c["text"] for c in sorted(cues, key=lambda c: c["start"]))
    # Every suggestion accepted: cue words and gap words in time order.
    timed = []
    for x in cues + gaps:
        w = x["text"].split(); t = x["words"]
        for k, word in enumerate(w): timed.append((t[2 * k] if len(t) == 2 * len(w) else x["start"], word))
    all_text = " ".join(w for _, w in sorted(timed, key=lambda p: p[0]))
    out = {}
    for label, hyp in (("cues", cue_text), ("all", all_text)):
        e, c = tagged_errors(ref, tags, hyp)
        out[f"wer_{label}"] = 100.0 * sum(e.values()) / max(1, len(ref))
        special = [t for t in c if t]
        out[f"special_{label}"] = 100.0 * sum(e[t] for t in special) / max(1, sum(c[t] for t in special)) if special else None
        out[f"del_{label}"], out[f"ins_{label}"] = last_ops["del"], last_ops["ins"]
    # Words written over the wordless sounds (cues and suggestions).
    out["in_sounds"] = 0
    spans = [(a * 1000 // RATE, b * 1000 // RATE) for a, b in rec.get("sounds", [])]
    if spans:
        out["in_sounds"] = sum(1 for t, _ in timed if any(a <= t <= b for a, b in spans))
    # Timing: cue time where nobody speaks (0.15 s tolerance around speech), sentence onsets.
    speech = [(s / RATE - 0.15, e / RATE + 0.15) for s, e, _, _ in rec["refs"]]
    total = silent = 0.0
    for c in cues:
        a, b = c["start"] / 1000, c["end"] / 1000; total += b - a
        covered = sum(max(0.0, min(b, e) - max(a, s)) for s, e in speech)
        silent += max(0.0, (b - a) - covered)
    out["silence"] = 100.0 * silent / max(1e-9, total)
    starts = sorted(c["start"] / 1000 for c in cues); errors_ms = []; previous_end = 0.0
    for s, e, _, _ in rec["refs"]:
        onset = s / RATE
        if onset - previous_end >= 0.7 and starts:
            nearest = min(starts, key=lambda x: abs(x - onset))
            if abs(nearest - onset) <= 1.5: errors_ms.append(abs(nearest - onset) * 1000)
        previous_end = max(previous_end, e / RATE)
    out["onset"] = statistics.median(errors_ms) if errors_ms else None
    out["gaps"] = len(gaps)
    return out


def run(harness, rec, profile, vad):
    started = time.time()
    r = subprocess.run([harness, args.model, rec["pcm"], vad, f"threads={args.threads}"] + profiles[profile],
                       capture_output=True, text=True, errors="replace")
    items = [json.loads(l) for l in r.stdout.splitlines() if l.startswith("{")]
    # Full track: the whole subtitle is written again once the readings are compared.
    for k in [k for k, x in enumerate(items) if x["type"] == "rewrite"][-1:]:
        items = [x for x in items[:k] if x["type"] != "cue" or x["start"] < items[k]["start"]] + items[k + 1:]
    errors = [x for x in items if x["type"] == "error"]
    if r.returncode != 0 or errors: print(f"  harness failed on {rec['name']}: {errors or r.stderr[-300:]}")
    result = score(rec, items); result["seconds"] = time.time() - started
    result["text"] = " ".join(c["text"] for c in sorted((x for x in items if x["type"] == "cue"), key=lambda c: c["start"]))
    if args.smart_model:
        smart = smart_pass(harness, rec, profile, items)
        result.update({"smart_" + k: v for k, v in smart.items()})
    return result


def smart_pass(harness, rec, profile, items):
    """The app's smart transcription: doubtful cues (a word under 40 %) re-read with another
    model and replaced (unless much longer, as the app requires); missing stretches (holes the
    engine reported) re-read with context, keeping only new words inside the hole that the
    model is sure of (--smart-sure), added beside the cues. Every suggestion accepted."""
    cues = sorted((x for x in items if x["type"] == "cue"), key=lambda c: c["start"])
    holes = [(x["start"], x["end"]) for x in items if x["type"] == "hole"]
    def cover(a, b):
        for c in cues:
            if c["end"] > a and c["start"] < b: a, b = min(a, c["start"]), max(b, c["end"])
        return max(0, a), b
    doubtful = []
    for c in cues:
        if not any(v < 40 for v in c["conf"]): continue
        a, b = max(0, c["start"] - 400), c["end"] + 400
        if doubtful and a - doubtful[-1][1] <= 3000 and b - doubtful[-1][0] <= 12000: doubtful[-1] = (doubtful[-1][0], max(doubtful[-1][1], b))
        else: doubtful.append((a, b))
    context = [cover(a - 300, b + 300) for a, b in holes]
    joined = []
    for a, b in sorted(doubtful + context):
        if joined and a <= joined[-1][1] + 1000: joined[-1] = (joined[-1][0], max(joined[-1][1], b))
        else: joined.append((a, b))
    base = score(rec, cues)["wer_cues"]
    out = {"ranges": len(joined), "seconds_extra": 0.0, "wer": base}
    for sure in args.smart_sure: out[f"wer_m{sure}"] = base; out[f"added_m{sure}"] = 0
    if not joined: return out
    setting = dict(k.split("=", 1) for k in profiles[profile])
    enhance = int(setting.get("enhance", "1")) & 0b111  # audio preparation only, as the app's smart run
    started = time.time()
    r = subprocess.run([harness, args.smart_model, rec["pcm"], args.vad, f"threads={args.threads}", f"enhance={enhance}", f"sensitivity={setting.get('sensitivity', '1')}", "language=en",
                        "ranges=" + ";".join(f"{a}-{b}" for a, b in joined)], capture_output=True, text=True, errors="replace")
    out["seconds_extra"] = time.time() - started
    fresh = [json.loads(l) for l in r.stdout.splitlines() if l.startswith("{")]
    fresh = [x for x in fresh if x["type"] == "cue"]
    inside = lambda xs, a, b: [x for x in xs if a <= (x["start"] + x["end"]) // 2 <= b]
    result = list(cues)
    for a, b in doubtful:
        old, new = inside(result, a, b), inside(fresh, a, b)
        if not new: continue
        before, after = words(" ".join(x["text"] for x in old)), words(" ".join(x["text"] for x in new))
        if before == after or (before and len(after) > len(before) * 9 // 5 + 4): continue
        result = sorted([x for x in result if x not in old] + new, key=lambda c: c["start"])
    out["wer"] = score(rec, result)["wer_cues"]
    # Words already written (their time spans), so a hole only adds what is new.
    written = []
    for c in cues:
        w, t = c["text"].split(), c["words"]
        if len(t) == 2 * len(w): written += [(t[2 * k], t[2 * k + 1]) for k in range(len(w))]
        else: written.append((c["start"], c["end"]))
    for sure in args.smart_sure:
        added = []
        for a, b in holes:
            kept, times, conf = [], [], []
            for x in fresh:
                w, t, p = x["text"].split(), x["words"], x["conf"]
                if len(t) != 2 * len(w) or len(p) != len(w): continue
                for k, word in enumerate(w):
                    mid = (t[2 * k] + t[2 * k + 1]) // 2
                    if not a <= mid <= b or p[k] < sure or any(s <= mid <= e for s, e in written): continue
                    kept.append(word); times += [t[2 * k], t[2 * k + 1]]; conf.append(p[k])
            if kept: added.append({"type": "gap", "start": times[0], "end": times[-1], "text": " ".join(kept), "words": times, "conf": conf})
        out[f"wer_m{sure}"] = score(rec, result + added)["wer_all"]
        out[f"added_m{sure}"] = sum(len(x["text"].split()) for x in added)
    return out


builds = [("head", args.head)] + ([("base", args.base)] if args.base else [])
results = {}
for label, harness in builds:
    for profile in profiles:
        for rec in recordings:
            results[(label, profile, rec["name"])] = run(harness, rec, profile, args.base_vad if label == "base" and args.base_vad else args.vad)
        print(f"{label}/{profile}: {sum(results[(label, profile, r['name'])]['seconds'] for r in recordings):.0f} s")


def cell(v, digits=1): return "   -  " if v is None else f"{v:6.{digits}f}"


for profile in profiles:
    print(f"\n=== settings: {profile} ({' '.join(profiles[profile])})")
    smart_head = (f"{'doubtful':>9s}" + "".join(f"{'miss≥' + str(p):>9s}{'words':>6s}" for p in args.smart_sure) + f"{'ranges':>7s}{'extra s':>8s}") if args.smart_model else ""
    print(f"{'recording':36s}{'build':>6s}{'WER':>7s}{'+gaps':>7s}{'special':>8s}{'+gaps':>7s}{'del':>5s}{'ins':>5s}{'sounds':>7s}{'silence':>8s}{'onset ms':>9s}{'gaps':>5s}{'time s':>7s}" + smart_head)
    for rec in recordings:
        for label, _ in builds:
            m = results[(label, profile, rec["name"])]
            smart = (f"  {cell(m['smart_wer'])}" + "".join(f"  {cell(m['smart_wer_m' + str(p)])}{m['smart_added_m' + str(p)]:6d}" for p in args.smart_sure)
                     + f"{m['smart_ranges']:7d}{m['smart_seconds_extra']:8.0f}") if args.smart_model else ""
            print(f"{rec['name']:36s}{label:>6s}{cell(m['wer_cues'])} {cell(m['wer_all'])} {cell(m['special_cues'])}  {cell(m['special_all'])} "
                  f"{m['del_all']:5d}{m['ins_all']:5d}{m['in_sounds']:7d}"
                  f"{cell(m['silence'])}  {cell(m['onset'], 0)}   {m['gaps']:3d}{m['seconds']:7.0f}" + smart)

if args.base:
    # What changed, word for word (cues), so a difference can be judged and not only counted.
    import difflib
    print("\nWords that differ (base -> head, cues):")
    for profile in profiles:
        for rec in recordings:
            b = words(results[("base", profile, rec["name"])]["text"]); h = words(results[("head", profile, rec["name"])]["text"])
            ops = [o for o in difflib.SequenceMatcher(a=b, b=h, autojunk=False).get_opcodes() if o[0] != "equal"]
            for tag, i1, i2, j1, j2 in ops[:8]:
                print(f"  {profile}/{rec['name']}: [{' '.join(b[max(0, i1 - 3):i1])}] {' '.join(b[i1:i2]) or '∅'} -> {' '.join(h[j1:j2]) or '∅'} [{' '.join(b[i2:i2 + 3])}]")
            if len(ops) > 8: print(f"  {profile}/{rec['name']}: … {len(ops) - 8} more")
    problems = []
    for profile in profiles:
        for rec in recordings:
            h, b = results[("head", profile, rec["name"])], results[("base", profile, rec["name"])]
            if h["wer_cues"] > b["wer_cues"] + 0.5: problems.append(f"{profile}/{rec['name']}: WER {b['wer_cues']:.1f} -> {h['wer_cues']:.1f}")
            if h["in_sounds"] > b["in_sounds"]: problems.append(f"{profile}/{rec['name']}: words over wordless sounds {b['in_sounds']} -> {h['in_sounds']}")
            if h["silence"] > b["silence"] + 2.0: problems.append(f"{profile}/{rec['name']}: cue time in silence {b['silence']:.1f} -> {h['silence']:.1f}")
            if h["onset"] is not None and b["onset"] is not None and h["onset"] > b["onset"] + 80:
                problems.append(f"{profile}/{rec['name']}: onset {b['onset']:.0f} -> {h['onset']:.0f} ms")
    print("\nRegression check (head against base):", "passed" if not problems else "FAILED")
    for p in problems: print("  " + p)
    sys.exit(1 if problems else 0)
