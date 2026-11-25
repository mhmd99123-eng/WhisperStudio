#!/usr/bin/env python3
"""Quick review, measured: is a doubtful line better read again by one model, or by several
that vote word by word (ROVER: the readings are aligned word against word and each place takes
the word most of them heard, their confidence breaking ties)?

As in the app: the main pass is Parakeet Ultra; a line is doubtful when one of its words is
under 40 % sure; each reading covers the line with a second of context on each side, and the
line is found in it by its words and times together (Refine.match, same costs as the app).
Every doubtful line takes the strategy's words; the result is scored on the whole recording.

Measured twice: on the doubtful lines only (what the user reviews), and on every line (many
more lines, so the difference between strategies is clearer).

Usage: vote_eval.py <recordings.json[,more.json] from engine_eval.py --dump> <harness> <vad model>
                    --ultra <file> --small <file> [--v3 <file>]
(Parakeet files need "parakeet" in their name: the engine picks the decoder by it.)"""
import argparse, json, os, re, subprocess, sys, time

ap = argparse.ArgumentParser()
ap.add_argument("recordings"); ap.add_argument("harness"); ap.add_argument("vad")
ap.add_argument("--ultra", required=True); ap.add_argument("--small", required=True); ap.add_argument("--v3", default="")
ap.add_argument("--threads", default="4")
ap.add_argument("--doubt", default=40, type=int)
args = ap.parse_args()
RATE = 16000
recordings = [r for f in args.recordings.split(",") for r in json.load(open(f))]


def words(s): return re.sub(r"[^a-z0-9' ]", " ", s.lower().replace("-", " ")).split()


def wer(ref, hyp):
    n, m = len(ref), len(hyp)
    prev = list(range(m + 1))
    for i in range(1, n + 1):
        row = [i] + [0] * m
        for j in range(1, m + 1):
            row[j] = min(prev[j] + 1, row[j - 1] + 1, prev[j - 1] + (ref[i - 1] != hyp[j - 1]))
        prev = row
    return 100.0 * prev[m] / max(1, n)


def run(model, pcm, settings):
    started = time.time()
    r = subprocess.run([args.harness, model, pcm, args.vad, f"threads={args.threads}"] + settings, capture_output=True, text=True)
    items = [json.loads(l) for l in r.stdout.splitlines() if l.startswith("{")]
    errors = [x for x in items if x["type"] == "error"]
    if r.returncode != 0 or errors: print(f"  harness failed ({os.path.basename(model)}, exit {r.returncode}): {errors or r.stderr[-300:]}")
    return [x for x in items if x["type"] == "cue"], time.time() - started


# ---------------------------------------------------------------- as the app (Proofread.kt)
EDGE = re.compile(r"^[\W_]+|[\W_]+$")
def norm(w): return EDGE.sub("", w).lower()


def near(a, b):
    if min(len(a), len(b)) < 4 or abs(len(a) - len(b)) > 1: return False
    i = j = edits = 0
    while i < len(a) and j < len(b):
        if a[i] == b[j]: i += 1; j += 1; continue
        edits += 1
        if edits > 1: return False
        if len(a) > len(b): i += 1
        elif len(b) > len(a): j += 1
        else: i += 1; j += 1
    return edits + (len(a) - i) + (len(b) - j) <= 1


def clean(fresh):
    out = []
    for c in sorted(fresh, key=lambda c: c["start"]):
        w = c["text"].split(); half = len(w) // 2
        if len(w) >= 4 and len(w) % 2 == 0 and w[:half] == w[half:]: c = dict(c, text=" ".join(w[:half]), words=[], conf=[])
        if out and " ".join(out[-1]["text"].split()) == " ".join(c["text"].split()): continue
        out.append(c)
    return out


def timed_words(fresh):
    heard = []  # (word, start, end, confidence 0-1)
    for c in clean(fresh):
        w, t, p = c["text"].split(), c["words"], c["conf"]
        if not w: continue
        sure = [x / 100 for x in p] if len(p) == len(w) else [0.5] * len(w)
        if len(t) == 2 * len(w):
            heard += [(w[k], t[2 * k], t[2 * k + 1], sure[k]) for k in range(len(w))]
        else:
            total = max(1, sum(len(x) + 1 for x in w)); span = c["end"] - c["start"]; before = 0
            for k, x in enumerate(w):
                a = c["start"] + span * before // total; before += len(x) + 1
                heard.append((x, a, c["start"] + span * before // total, sure[k]))
    return heard


def match(line_text, fresh, frm, to, previous=(), following=(), slack=150):
    heard = timed_words(fresh)
    if not heard: return None
    old = [norm(w) for w in line_text.split()]; new = [norm(h[0]) for h in heard]
    mid = [(h[1] + h[2]) // 2 for h in heard]
    inside = [frm - slack <= x <= to + slack for x in mid]; close = [frm - 1200 <= x <= to + 1200 for x in mid]
    NEVER = 1e6
    skip = lambda j: 1.5 if inside[j] else 0.0
    insert = lambda j: 1.0 if inside[j] else (1.5 if close[j] else NEVER)
    def substitute(i, j):
        if not close[j]: return NEVER
        base = 0.0 if old[i] == new[j] else (0.5 if near(old[i], new[j]) else 1.0)
        return base if base == 0.0 or inside[j] else base + 0.2
    n, m = len(old), len(heard)
    d = [[0.0] * (m + 1) for _ in range(n + 1)]; first = [[0] * (m + 1) for _ in range(n + 1)]
    skipped = 0.0
    for j in range(1, m + 1):
        skipped += skip(j - 1); extend = d[0][j - 1] + insert(j - 1)
        if skipped <= extend: d[0][j] = skipped; first[0][j] = j
        else: d[0][j] = extend; first[0][j] = first[0][j - 1]
    for i in range(1, n + 1):
        d[i][0] = d[i - 1][0] + 1.0
        for j in range(1, m + 1):
            diagonal = d[i - 1][j - 1] + substitute(i - 1, j - 1); dropped = d[i - 1][j] + 1.0; added = d[i][j - 1] + insert(j - 1)
            if diagonal <= dropped and diagonal <= added: d[i][j] = diagonal; first[i][j] = first[i - 1][j - 1]
            elif dropped <= added: d[i][j] = dropped; first[i][j] = first[i - 1][j]
            else: d[i][j] = added; first[i][j] = first[i][j - 1]
    best, end, after = float("inf"), 0, sum(skip(j) for j in range(m))
    for j in range(m + 1):
        if j > 0: after -= skip(j - 1)
        if d[n][j] + after < best: best, end = d[n][j] + after, j
    start = first[n][end]
    after = [norm(w) for w in list(following)[:4]]; before = [norm(w) for w in list(previous)[-4:]]
    for k in range(min(len(after), end - start), 0, -1):
        tail = new[end - k:end]
        if tail == after[:k] and old[-k:] != tail: end -= k; break
    for k in range(min(len(before), end - start), 0, -1):
        head = new[start:start + k]
        if head == before[-k:] and old[:k] != head: start += k; break
    return heard[start:end] if end > start else None


# ---------------------------------------------------------------- ROVER
def rover(hyps, weights):
    """hyps: per reading a list of (word, confidence 0-1), or None. Each place scores
    weight * (0.7 + 0.3 * confidence) per reading that put that word there (a reading that put
    nothing there votes for nothing, at confidence 0.5); the best word wins, the earlier reading
    on a tie."""
    slots, total = [], 0.0  # slot: {norm: [score, raw, first reading]}
    for k, (h, w) in enumerate(zip(hyps, weights)):
        if h is None: continue
        if not slots and total == 0.0:
            slots = [{norm(x): [w * (0.7 + 0.3 * c), x, k]} for x, c in h]; total = w; continue
        n, m = len(slots), len(h)
        # A word already in the place costs nothing, a near spelling half (so variants line up).
        def differ(i, j):
            x = norm(h[j][0])
            return 0.0 if x in slots[i] else (0.5 if any(near(x, y) for y in slots[i] if y) else 1.0)
        cost = [[0.0] * (m + 1) for _ in range(n + 1)]
        for i in range(1, n + 1): cost[i][0] = float(i)
        for j in range(1, m + 1): cost[0][j] = float(j)
        for i in range(1, n + 1):
            for j in range(1, m + 1):
                cost[i][j] = min(cost[i - 1][j - 1] + differ(i - 1, j - 1), cost[i - 1][j] + 1, cost[i][j - 1] + 1)
        ops, i, j = [], n, m
        while i > 0 or j > 0:
            if i > 0 and j > 0 and abs(cost[i][j] - (cost[i - 1][j - 1] + differ(i - 1, j - 1))) < 1e-9: ops.append(("both", i - 1, j - 1)); i -= 1; j -= 1
            elif i > 0 and abs(cost[i][j] - (cost[i - 1][j] + 1)) < 1e-9: ops.append(("slot", i - 1, None)); i -= 1
            else: ops.append(("word", None, j - 1)); j -= 1
        out = []
        for op, i, j in reversed(ops):
            if op == "word":
                x, c = h[j]; out.append({"": [total * 0.85, "", -1], norm(x): [w * (0.7 + 0.3 * c), x, k]})
            else:
                slot = slots[i]
                x, c = (h[j][0], h[j][1]) if op == "both" else ("", 0.5)
                key = norm(x)
                if key in slot: slot[key][0] += w * (0.7 + 0.3 * c)
                else: slot[key] = [w * (0.7 + 0.3 * c), x, k]
                out.append(slot)
        slots = out; total += w
    result = []
    for slot in slots:
        key, (score, raw, reading) = max(slot.items(), key=lambda kv: (round(kv[1][0], 6), kv[0] != "", -kv[1][2]))
        if key: result.append(raw)
    return result


# ---------------------------------------------------------------- run
base_settings = ["sensitivity=1", "enhance=1", "second=1"]
voters = {"ultra": (args.ultra, base_settings), "ultra+boost": (args.ultra, ["sensitivity=1", "enhance=3", "second=1"]),
          "small": (args.small, base_settings + ["language=en"])}
if args.v3: voters["v3"] = (args.v3, base_settings)
strategies = {
    "original (no change)": None,
    "ultra alone (the app's ask)": (["ultra"], [1.0]),
    "ultra+boost alone": (["ultra+boost"], [1.0]),
    "small alone": (["small"], [1.0]),
    "vote: ultra, ultra+boost, small": (["ultra", "ultra+boost", "small"], [1.0, 1.0, 1.0]),
    "vote, ultra weighted (1, .9, .7)": (["ultra", "ultra+boost", "small"], [1.0, 0.9, 0.7]),
    "vote: original, ultra+boost, small": (["original", "ultra+boost", "small"], [1.0, 1.0, 1.0]),
}
if args.v3:
    strategies["v3 alone"] = (["v3"], [1.0])
    strategies["vote: ultra, ultra+boost, small, v3"] = (["ultra", "ultra+boost", "small", "v3"], [1.0, 1.0, 1.0, 1.0])

def read_lines(rec, cues, chosen):
    """Each chosen line read again by every voter (line ± 1 s, windows that do not overlap in a call)."""
    groups = []
    for k in chosen:
        a, b = max(0, cues[k]["start"] - 1000), cues[k]["end"] + 1000
        for g in groups:
            if g[-1][1] < a: g.append((a, b, k)); break
        else: groups.append([(a, b, k)])
    readings = {v: {} for v in voters}
    for v, (model, settings) in voters.items():
        for g in groups:
            fresh, took = run(model, rec["pcm"], settings + ["ranges=" + ";".join(f"{a}-{b}" for a, b, _ in g)])
            seconds[v] += took
            for a, b, k in g:
                local = [x for x in fresh if x["end"] > a and x["start"] < b]
                previous = cues[k - 1]["text"].split() if k > 0 else []
                following = cues[k + 1]["text"].split() if k + 1 < len(cues) else []
                heard = match(cues[k]["text"], local, cues[k]["start"], cues[k]["end"], previous, following)
                readings[v][k] = [(h[0], h[3]) for h in heard] if heard else None
    return readings


def apply(cues, chosen, readings, plan, examples=None):
    texts = [c["text"] for c in cues]; changed = 0
    if not plan: return texts, 0
    sources, weights = plan
    for k in chosen:
        own = [(w, (cues[k]["conf"][i] / 100 if len(cues[k]["conf"]) == len(cues[k]["text"].split()) else 0.5)) for i, w in enumerate(cues[k]["text"].split())]
        hyps = [own if s == "original" else readings[s].get(k) for s in sources]
        voted = rover(hyps, weights) if len(sources) > 1 else ([w for w, _ in hyps[0]] if hyps[0] else None)
        if voted and words(" ".join(voted)) != words(texts[k]):
            texts[k] = " ".join(voted); changed += 1
    return texts, changed


seconds = {v: 0.0 for v in voters}
results = {"doubtful": {}, "every": {}}
counts = {"doubtful": {s: 0 for s in strategies}, "every": {s: 0 for s in strategies}}
lines = {"doubtful": 0, "every": 0}
shown = 0
for rec in recordings:
    ref = []
    for _, _, text, _ in rec["refs"]: ref += words(text)
    cues, _ = run(args.ultra, rec["pcm"], base_settings)
    cues.sort(key=lambda c: c["start"])
    every = list(range(len(cues)))
    doubtful = [k for k in every if any(v < args.doubt for v in cues[k]["conf"])]
    readings = read_lines(rec, cues, every)
    for mode, chosen in (("doubtful", doubtful), ("every", every)):
        lines[mode] += len(chosen)
        for name, plan in strategies.items():
            texts, changed = apply(cues, chosen, readings, plan)
            results[mode][(name, rec["name"])] = wer(ref, words(" ".join(texts)))
            counts[mode][name] += changed
    # A few doubtful lines as read, to see what the numbers mean.
    for k in doubtful[:3]:
        if shown >= 24: break
        shown += 1
        print(f"  [{rec['name']}] line:  {cues[k]['text']}")
        for v in voters: print(f"  {'':>{len(rec['name']) + 2}} {v + ':':12s} {' '.join(w for w, _ in readings[v][k]) if readings[v].get(k) else '∅'}")
        print(f"  {'':>{len(rec['name']) + 2}} {'vote:':12s} {' '.join(rover([readings[v].get(k) for v in ('ultra', 'ultra+boost', 'small')], [1.0, 1.0, 1.0]))}")
    print(f"{rec['name']}: {len(cues)} lines, {len(doubtful)} doubtful", flush=True)

names = [r["name"] for r in recordings]
for mode, title in (("doubtful", "only the doubtful lines take the strategy's words (as in the app)"), ("every", "every line takes the strategy's words")):
    print(f"\nWER (%) of each recording when {title}: {lines[mode]} lines")
    print(f"{'strategy':40s}" + "".join(f"{n[:11]:>12s}" for n in names) + f"{'mean':>8s}{'changed':>9s}")
    for name in strategies:
        vals = [results[mode][(name, n)] for n in names]
        print(f"{name:40s}" + "".join(f"{v:12.2f}" for v in vals) + f"{sum(vals) / len(vals):8.2f}{counts[mode][name]:9d}")
print("\nReading time, every line (s):", ", ".join(f"{v} {t:.0f}" for v, t in seconds.items()))
