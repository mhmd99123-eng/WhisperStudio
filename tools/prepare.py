"""Puts the CPU parts of litert-community/parakeet-ultra into the app, and reads the same clip here
with the 8-bit encoder on the CPU: the words the phone's NPU should come close to."""
import json, sys, time, numpy as np
from huggingface_hub import hf_hub_download
from ai_edge_litert.interpreter import Interpreter
A = "app/src/main/assets/"; R = ("litert-community/parakeet-ultra", "36d0fe9b069a7f205b6f08d4d9639ba67481abea")
get = lambda f: hf_hub_download(R[0], f, revision=R[1])
for a, b in (("parakeet_ultra_mel_30s.tflite", "mel_30s.tflite"), ("parakeet_ultra_decoder_i8.tflite", "decoder_i8.tflite")): open(A + b, "wb").write(open(get(a), "rb").read())
v = json.load(open(get("tokenizer.json"), encoding="utf-8")); m = v["model"]["vocab"]
m = m if isinstance(m, dict) else {p[0]: i for i, p in enumerate(m)}
for x in v.get("added_tokens", []): m[x["content"]] = x["id"]
vocab = [""] * (max(m.values()) + 1)
for k, i in m.items(): vocab[i] = k if not any(x["id"] == i for x in v.get("added_tokens", [])) or k.startswith("<") else f"<{k}>"
assert len(vocab) <= 8193 and not any("\n" in x for x in vocab); print("vocab", len(vocab), v["decoder"], vocab[:12], vocab[300:306])
open(A + "vocab.txt", "w", encoding="utf-8").write("\n".join(vocab))
x = np.fromfile(A + "speech.pcm16", "<i2").astype(np.float32) / 32768
def windows(n=479840):
    at = 0
    while at < len(x):
        end = min(len(x), at + n)
        if end < len(x):
            edge = end; c = [(float((x[t:t + 3200] ** 2).sum()), t + 1600) for t in range(edge - 64000, edge - 3199, 800)]; end = min(c)[1]
        yield x[at:end]; at = end
i = {k: Interpreter(get(f"parakeet_ultra_{k}.tflite"), num_threads=4) for k in ("mel_30s", "decoder_i8", "encoder_30s_i8")}
mel, enc = i["mel_30s"].get_signature_runner(), i["encoder_30s_i8"].get_signature_runner(); pre, joint = i["decoder_i8"].get_signature_runner("predict"), i["decoder_i8"].get_signature_runner("joint")
text = []
for w in windows():
    a = np.zeros((1, 480000), np.float32); a[0, :len(w)] = w
    f = mel(audio=a, n_valid=np.array([len(w)], np.int32)); e = enc(features=f["features"], mel_mask=f["mel_mask"])["enc"][0]; n = int((f["frame_mask"] > .5).sum())
    z = np.zeros((2, 1, 640), np.float32); p = pre(token=np.array([[8192]], np.int32), h=z, c=z); t = here = 0; out = []
    while t < n:
        l = joint(enc_frame=e[t:t + 1], dec_out=p["dec_out"])["logits"][0]; k = int(l[:8193].argmax()); d = int(l[8193:].argmax())
        if k == 8192: d = max(d, 1)
        else:
            out.append(k); p = pre(token=np.array([[k]], np.int32), h=p["h_out"], c=p["c_out"])
            if d == 0: here += 1; d = 1 if here >= 10 else 0
        if d: here = 0
        t += d
    text.append("".join(vocab[k] for k in out if not vocab[k].startswith("<")).replace("\u2581", " ").strip()); print(len(w) / 16000, text[-1][:200])
def words(s): return "".join(c if c.isalnum() or c == "'" else " " for c in s.lower()).split()
a, b = words(open(A + "speech.txt").read()), words(" ".join(text)); r = list(range(len(b) + 1))
for q, u in enumerate(a, 1):
    s = [q]
    for j, y in enumerate(b, 1): s.append(min(r[j] + 1, s[-1] + 1, r[j - 1] + (u != y)))
    r = s
print(f"8-bit encoder on the CPU: WER {100 * r[-1] / len(a):.2f}% of {len(a)} words")
assert r[-1] / len(a) < .2
