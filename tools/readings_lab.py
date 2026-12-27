#!/usr/bin/env python3
"""Runs the engine's settings and many plain readings on the lab's recordings and prints
everything as one compressed block (CI logs), so that ways of combining readings can be compared
without reading the sound again.
Usage: readings_lab.py <recordings.json> <model> <vad> <reader or -> <variants or -> [--engine NAME=<harness>:key=value,...]..."""
import base64, json, lzma, subprocess, sys, time
recs = json.load(open(sys.argv[1])); model, vad, reader, variants = sys.argv[2:6]
out = {"recordings": [{k: r[k] for k in ("name", "seconds", "refs", "sounds")} for r in recs], "engine": {}, "readings": {}}
args = sys.argv[6:]
for spec in [a for a in args if a != "--engine"]:
    name, rest = spec.split("=", 1); harness, settings = rest.split(":", 1); rows = []
    env = dict(__import__("os").environ, **dict(x.split("=") for x in settings.split(",") if x.startswith("WS_")))
    for r in recs:
        t = time.time()
        p = subprocess.run(["/usr/bin/time", "-f", "RSS %M", harness, model, r["pcm"], vad, "threads=4"] + [x for x in settings.split(",") if not x.startswith("WS_")], env=env, capture_output=True, text=True, errors="replace")
        items = [json.loads(l) for l in p.stdout.splitlines() if l.startswith("{")]
        rss = [int(l.split()[-1]) for l in p.stderr.splitlines() if l.startswith("RSS ")]
        rows.append({"items": items, "sec": round(time.time() - t, 2), "rss": rss[0] if rss else 0, "rc": p.returncode})
    out["engine"][name] = rows
    print(name, "done", flush=True)
if reader != "-":
    subprocess.run([reader, model, "/tmp/readings.jsonl", variants] + [r["pcm"] for r in recs], check=True)
    for line in open("/tmp/readings.jsonl"):
        x = json.loads(line); out["readings"].setdefault(x["variant"], []).append({"sec": x["sec"], "words": x["words"]})
b = base64.b85encode(lzma.compress(json.dumps(out, separators=(",", ":")).encode())).decode()
print("BLOCK-BEGIN")
for i in range(0, len(b), 4000): print("|" + b[i:i + 4000])
print("BLOCK-END")
