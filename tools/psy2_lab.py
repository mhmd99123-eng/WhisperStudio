#!/usr/bin/env python3
"""TranscribePsy2-0.6B against Parakeet Ultra (and v3, their base) in the app's own engine: alone, and with
Cohere's quick review (ported in quick_review_lab.py). Two scores: the plain one of VALIDATION.md, and "norm"
(Whisper's English normalizer: numbers, contractions, um/uh).
Usage: psy2_lab.py <recordings.json> <harness> - <vad> <cohere folder> <out.json> NAME=model ..."""
import json, re, subprocess, sys, time
import numpy as np, sherpa_onnx
from whisper_normalizer.english import EnglishTextNormalizer
norm = EnglishTextNormalizer(); models = [a.split("=", 1) for a in sys.argv[7:]]
recs = json.load(open(sys.argv[1])); harness, _, vad, d = sys.argv[2:6]
UNSURE, REPLACE, KEEP, MAX, HOLE = 60, 90, 80, 13000, 15
def words(s): return re.sub(r"[^a-z0-9' ]", " ", s.lower().replace("-", " ")).split()
def key(w): return re.sub(r"^[\W_]+|[\W_]+$", "", w.replace("\u2019", "'")).lower()
def near(a, b):
    s, l = min(len(a), len(b)), max(len(a), len(b))
    return s >= 4 and (a in b or b in a or l - s + sum(a[i] != b[i] for i in range(s)) <= 1)
def errors(ref, hyp):
    n, m = len(ref), len(hyp); D = np.zeros((n + 1, m + 1), int); D[:, 0] = range(n + 1); D[0] = range(m + 1)
    for i in range(1, n + 1):
        for j in range(1, m + 1): D[i, j] = min(D[i-1, j-1] + (ref[i-1] != hyp[j-1]), D[i-1, j] + 1, D[i, j-1] + 1)
    i, j, e = n, m, [0, 0, 0, n]
    while i or j:
        if i and j and D[i, j] == D[i-1, j-1] + (ref[i-1] != hyp[j-1]): e[0] += ref[i-1] != hyp[j-1]; i -= 1; j -= 1
        elif i and D[i, j] == D[i-1, j] + 1: e[1] += 1; i -= 1
        else: e[2] += 1; j -= 1
    return np.array(e)
def stretches(c, holes, total):
    out = []; real = [h for h in holes if h["sure"] >= HOLE and h["end"] - h["start"] >= 350]
    def silent(a, z):
        ins = [h for h in real if h["start"] >= a and h["end"] <= z]; k = 0
        while k < len(ins):
            q = k
            while q + 1 < len(ins) and ins[q+1]["end"] - ins[k]["start"] <= MAX - 1000: q += 1
            out.append((max(a, ins[k]["start"] - 500), min(z, ins[q]["end"] + 500), [])); k = q + 1
    i = before = 0
    while i < len(c):
        last = i
        while last + 1 < len(c) and c[last+1]["start"] - c[last]["end"] < 1500 and c[last+1]["end"] - c[i]["start"] <= MAX: last += 1
        if last + 1 < len(c) and c[last+1]["start"] - c[last]["end"] < 1500:
            best = last
            for k in range(last, i - 1, -1):
                if k < last and c[k]["end"] - c[i]["start"] < MAX - 5000: break
                if c[k+1]["start"] - c[k]["end"] > c[best+1]["start"] - c[best]["end"]: best = k
            last = best
        nxt = c[last+1]["start"] if last + 1 < len(c) else total
        a = max(0, min(c[i]["start"], max(c[i]["start"] - 500, (before + c[i]["start"]) // 2)))
        z = min(max(c[last]["end"], min(c[last]["end"] + 500, (c[last]["end"] + nxt) // 2)), max(total, c[last]["end"]))
        if c[i]["start"] - before >= 1500: silent(before, a)
        if any(p < UNSURE for q in c[i:last+1] for p in q["conf"]): out.append((a, z, list(range(i, last + 1))))
        before = c[last]["end"]; i = last + 1
    if total - before >= 1500: silent(before + 500, total)
    return out
def runaway(w, ms):
    if len(w) > 4 + ms * 6 / 1000: return True
    for s in range(1, 5):
        t = 1
        for k in range(s, len(w) - s + 1, s):
            if all(key(w[k+i]) == key(w[k-s+i]) for i in range(s)):
                t += 1
                if t >= 5: return True
            else: t = 1
    return False
def compare(old, heard, ms):
    new = [w for w in heard if key(w)]
    if not new or runaway(new, ms): return None
    a, b = [key(w) for w, _ in old], [key(w) for w in new]; n, m = len(a), len(b)
    f = lambda i, j: 0 if a[i] == b[j] else .5 if near(a[i], b[j]) else 1.1
    D = [[0.0] * (m + 1) for _ in range(n + 1)]
    for i in range(n + 1): D[i][0] = float(i)
    for j in range(m + 1): D[0][j] = float(j)
    for i in range(1, n + 1):
        for j in range(1, m + 1): D[i][j] = min(D[i-1][j-1] + f(i-1, j-1), D[i-1][j] + 1, D[i][j-1] + 1)
    out = []; i, j = n, m
    while i or j:
        if i and j and abs(D[i][j] - D[i-1][j-1] - f(i-1, j-1)) < 1e-9:
            i -= 1; j -= 1; out.append(old[i][0] if a[i] == b[j] or old[i][1] >= REPLACE or "*" in new[j] or "[" in new[j] else new[j])
        elif i and abs(D[i][j] - D[i-1][j] - 1) < 1e-9:
            i -= 1
            if old[i][1] >= KEEP: out.append(old[i][0])
        else:
            j -= 1
            if "*" not in new[j] and "[" not in new[j]: out.append(new[j])
    return out[::-1]
r = sherpa_onnx.OfflineRecognizer.from_cohere_transcribe(encoder=d + "/cohere-encoder.int8.onnx", decoder=d + "/cohere-decoder.int8.onnx", tokens=d + "/tokens.txt", num_threads=4, language="en")
def hear(x):
    level = np.sqrt(np.percentile((x[: len(x) // 320 * 320].reshape(-1, 320) ** 2).mean(1), 90)) if len(x) >= 320 else 1
    s = r.create_stream(); s.accept_waveform(16000, np.clip(x * min(8.0, max(.5, .1 / (level + 1e-6))), -1, 1)); r.decode_stream(s); return s.result.text
def run(model, pcm):
    t = time.time(); p = subprocess.run([harness, model, pcm, vad, "threads=4", "sensitivity=1", "second=1", "quality=1", "adaptive=0", f"enhance={1 + 64 + 256 + (20 << 12)}"], capture_output=True, text=True, errors="replace")
    if p.returncode: sys.exit(p.stderr[-2000:])
    items = [json.loads(l) for l in p.stdout.splitlines() if l.startswith("{")]
    return sorted((q for q in items if q["type"] == "cue"), key=lambda q: q["start"]), [q for q in items if q["type"] == "hole"], time.time() - t
def review(c, holes, x):
    text = {k: [q["text"]] for k, q in enumerate(c)}; extra = []; read = 0
    for a, z, idx in stretches(c, holes, len(x) // 16):
        read += z - a; old = [(w, p) for k in idx for w, p in zip(c[k]["text"].split(), c[k]["conf"])]
        fixed = compare(old, hear(x[a*16:z*16]).split(), z - a)
        if fixed is None: continue
        if idx:
            for k in idx: text[k] = []
            text[idx[0]] = [" ".join(fixed)]
        else: extra.append((a, " ".join(fixed)))
    return " ".join(t for _, t in sorted([(c[k]["start"], " ".join(v)) for k, v in text.items()] + extra)), read
for line in ("What the fuck are you doing here?", "This is bullshit, you stupid bitch.", "Get the hell out of here, asshole.", "Oh shit, he is dead."):
    subprocess.run(["espeak-ng", "-v", "en-us", "-s", "150", "-w", "/tmp/s.wav", line], check=True)
    raw = subprocess.run(["ffmpeg", "-loglevel", "error", "-i", "/tmp/s.wav", "-af", "adelay=700,apad=pad_dur=1", "-f", "f32le", "-ac", "1", "-ar", "16000", "-"], capture_output=True).stdout
    open("/tmp/s.pcm", "wb").write(raw)
    for n, m in models: print("SWEAR", n, "|", line, "=>", " ".join(q["text"] for q in run(m, "/tmp/s.pcm")[0]))
out = []
for k, rec in enumerate(recs):
    whole = " ".join(q[2] for q in rec["refs"]); x = np.fromfile(rec["pcm"], np.float32); row = {"name": rec["name"], "sec": rec["seconds"], "ref": whole}
    for n, m in (models if k % 2 == 0 else models[::-1]):
        c, holes, tu = run(m, rec["pcm"]); t = time.time()
        alone = " ".join(q["text"] for q in c); both, read = review(c, holes, x) if n != "v3" else ("", 0); tr = time.time() - t
        for key_, hyp, sec in ((n, alone, tu), (n + "+cohere", both, tu + tr)):
            if n == "v3" and "+" in key_: continue
            row[key_] = {"plain": errors(words(whole), words(hyp)).tolist(), "norm": errors(norm(whole).split(), norm(hyp).split()).tolist(), "sec": round(sec, 1), "read": read / 1000, "text": hyp}
    out.append(row); print("ROW", json.dumps({k: (v if not isinstance(v, dict) else v["plain"] + v["norm"] + [v["sec"]]) for k, v in row.items() if k != "ref"}), flush=True)
json.dump(out, open(sys.argv[6], "w"))
