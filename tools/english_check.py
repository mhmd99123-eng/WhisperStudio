#!/usr/bin/env python3
"""English model check for the app's engine (whisper.cpp v1.9.5): Parakeet TDT v3, Whisper
Large v3 Turbo and CrisperWhisper 2.0 Turbo on the same clips. Prints each model's text
(verbatim words, fillers, swear words kept or masked), its speed, and Parakeet's word timing.
Usage: english_check.py <bin dir> <parakeet model> <turbo model> [<crisper model>]"""
import os, re, subprocess, sys, time

bin_dir, parakeet, turbo = sys.argv[1], sys.argv[2], sys.argv[3]
crisper = sys.argv[4] if len(sys.argv) > 4 and os.path.isfile(sys.argv[4]) else None
os.makedirs("/tmp/en", exist_ok=True)

lines = {
 "plain": "The meeting was moved to Thursday because the manager is travelling.",
 "swear": "This is fucking ridiculous, oh shit, what the hell is that bullshit.",
 "fillers": "Um, so, uh, I I think we we should, you know, uh, leave now.",
 "names": "Send the file to Jessica at nine thirty, then call Mohammed back.",
}
clips = []
for name, text in lines.items():
    raw, out = f"/tmp/en/{name}.raw.wav", f"/tmp/en/{name}.wav"
    subprocess.run(["espeak-ng", "-v", "en-us", "-s", "150", "-w", raw, text], check=True)
    subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-i", raw, "-ar", "16000", "-ac", "1", out], check=True)
    clips.append((name, out, text))
# A quiet copy (about -24 dB) of one line: does the model still hear it?
subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-i", "/tmp/en/plain.wav", "-af", "volume=0.063", "/tmp/en/quiet.wav"], check=True)
clips.append(("quiet", "/tmp/en/quiet.wav", lines["plain"]))
sample = "/tmp/wcpp/samples/jfk.wav"
if os.path.isfile(sample):
    clips.append(("jfk", sample, "And so my fellow Americans ask not what your country can do for you ask what you can do for your country."))


def words(s):
    return re.sub(r"[^\w\s']", " ", s.lower()).split()


def wer(ref, hyp):
    a, b = words(ref), words(hyp)
    d = list(range(len(b) + 1))
    for i in range(1, len(a) + 1):
        prev, d[0] = d[0], i
        for j in range(1, len(b) + 1):
            prev, d[j] = d[j], min(d[j] + 1, d[j - 1] + 1, prev + (a[i - 1] != b[j - 1]))
    return d[len(b)] / max(1, len(a))


def whisper(model, path):
    t = time.time()
    r = subprocess.run([f"{bin_dir}/whisper-cli", "-m", model, "-f", path, "-l", "en", "-nt", "-np", "-t", "4"], capture_output=True, text=True)
    out = re.sub(r"\s+", " ", r.stdout).strip()
    return out or ("ERROR: " + r.stderr.strip().splitlines()[-1] if r.stderr.strip() else "(nothing)"), time.time() - t


def para(path):
    t = time.time()
    r = subprocess.run([f"{bin_dir}/parakeet-cli", "-m", parakeet, "-f", path, "-t", "4", "-ps"], capture_output=True, text=True)
    text = " ".join(l for l in r.stdout.splitlines() if l.strip()).strip()
    timing = [l.strip() for l in r.stderr.splitlines() if "word_start=true" in l]
    return text or ("ERROR: " + (r.stderr.strip().splitlines() or ["?"])[-1]), time.time() - t, timing


models = [("Parakeet v3", None), ("Turbo", turbo)] + ([("CrisperWhisper turbo", crisper)] if crisper else [])
for name, path, ref in clips:
    print(f"\n=== {name}: {ref}")
    for label, model in models:
        if model is None:
            text, took, timing = para(path)
        else:
            text, took = whisper(model, path); timing = []
        masked = "*" in text
        print(f"  {label:22s} {took:5.1f}s  WER {wer(ref, text):4.2f}{'  MASKED' if masked else ''}  | {text}")
        if name == "jfk" and timing:
            for line in timing[:8]:
                m = re.search(r't0=\s*(\d+).*"(.+)"', line)
                if m: print(f"      word at {int(m.group(1)) / 100:5.2f}s  {m.group(2)}")
