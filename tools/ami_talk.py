#!/usr/bin/env python3
"""Real conversation (AMI meetings, test split): one meeting's sentences in order, about 90 s per recording.
Usage: ami_talk.py <parquet> <count> <out.json>"""
import io, json, os, sys
import numpy as np, pyarrow.parquet as pq, soundfile as sf
os.makedirs("/tmp/ami", exist_ok=True)
rows = pq.read_table(sys.argv[1]).to_pylist(); print(len(rows), {k: v for k, v in rows[0].items() if k != "audio"})
meetings = {}
for r in rows: meetings.setdefault(r["meeting_id"], []).append(r)
recs = []; rng = np.random.default_rng(7); names = sorted(meetings)
for k in range(int(sys.argv[2])):
    m = sorted(meetings[names[k % len(names)]], key=lambda r: r["begin_time"]); at = int(len(m) * (0.05 + 0.85 * (k // len(names)) / -(-int(sys.argv[2]) // len(names)))); parts, refs, n = [], [], 0
    for r in m[at:]:
        if len(r["text"].split()) < 3: continue
        a, sr = sf.read(io.BytesIO(r["audio"]["bytes"]), dtype="float32"); assert sr == 16000
        parts.append(a); refs.append([n, n + len(a), r["text"], ""]); n += len(a)
        gap = np.zeros(int(rng.uniform(.3, 1.0) * 16000), np.float32); parts.append(gap); n += len(gap)
        if n > 16000 * 90: break
    if not refs: continue
    p = f"/tmp/ami/{k}.pcm"; np.concatenate(parts).tofile(p); recs.append({"name": f"ami {names[k % len(names)]}", "pcm": p, "seconds": n / 16000, "refs": refs, "sounds": []})
json.dump(recs, open(sys.argv[3], "w"))
