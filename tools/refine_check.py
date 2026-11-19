#!/usr/bin/env python3
"""Refinement speed-up check: short clips through whisper.cpp with the full 30 s encoder
window and with the shortened one the app uses (audio_ctx from the clip length), greedy
without temperature fallback. Prints time and how often the two texts differ.
Usage: refine_check.py <whisper-cli> <model> [<model>...]"""
import os, re, subprocess, sys, time, wave

cli, models = sys.argv[1], sys.argv[2:]
clips = {
 "en": ["The meeting was moved to Thursday because the manager is travelling.",
        "Please send me the final report before lunch.",
        "We need two more chairs for the guests in the second row.",
        "The weather tomorrow will be cloudy with light rain in the evening.",
        "I think the password is written on the back of the box.",
        "She said the train leaves at seven fifteen from platform four."],
 "ar": ["سافر أخي إلى الرياض الأسبوع الماضي لحضور المؤتمر",
        "الطقس اليوم حار جدا ولا أنصح بالخروج في الظهيرة",
        "أرسل لي التقرير النهائي قبل نهاية الدوام",
        "اشتريت هاتفا جديدا لأن البطارية القديمة ضعيفة",
        "المباراة ستبدأ في الساعة التاسعة مساء",
        "نسيت كلمة المرور فطلبت رمز التحقق من جديد"],
}
os.makedirs("/tmp/clips", exist_ok=True)
files = []
for lang, sentences in clips.items():
    for i, text in enumerate(sentences):
        raw, out = f"/tmp/clips/{lang}{i}.raw.wav", f"/tmp/clips/{lang}{i}.wav"
        subprocess.run(["espeak-ng", "-v", "ar" if lang == "ar" else "en-us", "-s", "150", "-w", raw, text], check=True)
        subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-i", raw, "-ar", "16000", "-ac", "1", out], check=True)
        files.append((lang, out))


def audio_ctx(path):  # same rule as fast_audio_context() in speech_window.h
    with wave.open(path) as w:
        samples = w.getnframes()
    positions = (samples + 319) // 320
    return min(1500, max(400, ((positions + 150 + 49) // 50) * 50)), samples / 16000  # refinement window (margin 3 s, min 8 s)


def run(model, path, lang, ctx):
    t = time.time()
    r = subprocess.run([cli, "-m", model, "-f", path, "-l", lang, "-nt", "-np", "-nf", "-t", "4", "-ac", str(ctx)], capture_output=True, text=True)
    return re.sub(r"\s+", " ", r.stdout).strip(), time.time() - t


def words(s):
    return re.sub(r"[^\w\s]", "", s.lower()).split()


def wer(a, b):
    a, b = words(a), words(b)
    d = list(range(len(b) + 1))
    for i in range(1, len(a) + 1):
        prev, d[0] = d[0], i
        for j in range(1, len(b) + 1):
            prev, d[j] = d[j], min(d[j] + 1, d[j - 1] + 1, prev + (a[i - 1] != b[j - 1]))
    return d[len(b)] / max(1, len(a))


for model in models:
    print(f"===== {os.path.basename(model)}", flush=True)
    full_t = short_t = 0.0; diffs = 0; total_wer = 0.0
    for lang, path in files:
        ctx, secs = audio_ctx(path)
        full, tf = run(model, path, lang, 0)
        short, ts = run(model, path, lang, ctx)
        full_t += tf; short_t += ts
        w = wer(full, short); total_wer += w; diffs += w > 0
        print(f"{lang} {secs:4.1f}s ctx={ctx:4d} full {tf:5.1f}s short {ts:5.1f}s  wer(full,short)={w:.2f}\n  full : {full}\n  short: {short}", flush=True)
    print(f"TOTAL full {full_t:.1f}s short {short_t:.1f}s  speed-up x{full_t / max(short_t, 0.01):.1f}  differing clips {diffs}/{len(files)}  mean wer {total_wer / len(files):.3f}\n", flush=True)
