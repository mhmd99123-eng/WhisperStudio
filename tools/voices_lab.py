#!/usr/bin/env python3
"""Other models as another voice next to Parakeet Ultra: Cohere Transcribe 2 Nano (sherpa-onnx) on
plain windows cut at quiet points; the text of each window goes to the log like readings_lab.py.
Usage: voices_lab.py <recordings.json> <cohere folder>"""
import base64, json, lzma, sys, time
import numpy as np, sherpa_onnx
recs = json.load(open(sys.argv[1])); d = sys.argv[2]
r = sherpa_onnx.OfflineRecognizer.from_cohere_transcribe(encoder=d + "/cohere-encoder.int8.onnx", decoder=d + "/cohere-decoder.int8.onnx", tokens=d + "/tokens.txt", num_threads=4, language="en")
def quiet(x, a, z):
    f = x[a:z][: (z - a) // 320 * 320].reshape(-1, 320); return a + int(np.argmin((f ** 2).mean(1))) * 320 + 160
out = []
for rec in recs:
    x = np.fromfile(rec["pcm"], np.float32); rows = []; t = time.time(); a = 0
    while a < len(x):
        z = min(len(x), a + 13 * 16000)
        if z < len(x): z = quiet(x, z - 5 * 16000, z)
        if len(x) - z < 16000: z = len(x)
        c = x[a:z].copy(); level = np.sqrt(np.percentile((c[: len(c) // 320 * 320].reshape(-1, 320) ** 2).mean(1), 90)); c = np.clip(c * min(8.0, max(0.5, 0.1 / (level + 1e-6))), -1, 1)
        s = r.create_stream(); s.accept_waveform(16000, c); r.decode_stream(s); rows.append([a // 16, z // 16, s.result.text]); a = z
    out.append({"name": rec["name"], "sec": time.time() - t, "rows": rows}); print(rec["name"], round(time.time() - t, 1), rows[0][2][:80], flush=True)
b = base64.b85encode(lzma.compress(json.dumps({"engine": {}, "readings": {}, "cohere": out}).encode())).decode()
if not any(r[2] for o in out for r in o["rows"]): sys.exit("no text at all")
print("BLOCK-BEGIN")
for i in range(0, len(b), 4000): print("|" + b[i:i + 4000])
print("BLOCK-END")
