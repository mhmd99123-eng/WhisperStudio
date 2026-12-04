#!/usr/bin/env python3
"""Runs the app's context-assistant prompts (assets/assistant/prompts.json) on a sample
transcript with typical recognition mistakes, through llama-server built from the same
llama.cpp tag as the app. Usage: assistant_check.py <llama-server> <model-url> [<model-url>...]"""
import hashlib, json, os, subprocess, sys, time, urllib.request

server, urls = sys.argv[1], sys.argv[2:]
P = json.load(open("app/src/main/assets/assistant/prompts.json", encoding="utf-8"))
lines = [
 "السلام عليكم ورحمة الله وبركاته، اليوم بنتكلم عن تطبيق واتس اب",
 "وكيف تقدر تحمي حسابك من الإختراق",
 "أول شي لازم تفعل التحقق بخطوتين من الإعدادات",
 "بعدين ادخل على الخصوصيه واختار مين يقدر يشوف صورتك",
 "كثير ناس ⟦يضنون⟧ إن الرسايل المشفره ما أحد يقدر يقرأها",
 "بس الحقيقة إن النسخ الإحتياطي على قوقل درايف ما يكون مشفر دايم",
 "وشركة ⟦ميت⟧ أعلنت الأسبوع الماضي عن ميزة جديدة اسمها باسكي",
 "تخليك تدخل بدون رمز التحقق عن طريق ⟦بسمة⟧ الوجه",
 "وإذا عندك أي سؤال اكتبه في التعليقات",
]
numbered = "\n".join(f"{i + 1}| {t}" for i, t in enumerate(lines))
fix_user = P["fix_user"].replace("{names}", P["fix_names"].replace("{names}", "واتساب، ميتا، Google Drive")).replace("{context}", "").replace("{lines}", numbered)
text = "\n".join(l.replace("⟦", "").replace("⟧", "") for l in lines)


def chat(system, user, max_tokens):
    body = json.dumps({"messages": [{"role": "system", "content": system}, {"role": "user", "content": user}], "temperature": 0,
                       "max_tokens": max_tokens, "chat_template_kwargs": {"enable_thinking": False}}).encode()
    req = urllib.request.Request("http://127.0.0.1:8099/v1/chat/completions", body, {"Content-Type": "application/json"})
    t = time.time()
    r = json.load(urllib.request.urlopen(req, timeout=1800))
    return r["choices"][0]["message"]["content"], time.time() - t, r.get("usage"), r.get("timings")


for url in urls:
    path = "/tmp/" + url.rsplit("/", 1)[1]
    if not os.path.exists(path):
        urllib.request.urlretrieve(url, path)
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 24), b""):
            h.update(block)
    print(f"===== {os.path.basename(path)} sha256 = {h.hexdigest()} ({os.path.getsize(path)} bytes)", flush=True)
    proc = subprocess.Popen([server, "-m", path, "-c", "4096", "-t", "4", "--port", "8099", "--jinja"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        for _ in range(300):
            try:
                urllib.request.urlopen("http://127.0.0.1:8099/health", timeout=2); break
            except Exception:
                time.sleep(1)
        out, secs, usage, timings = chat(P["fix_system"], fix_user, 700)
        print(f"--- fix ({secs:.1f}s, {usage}, {timings and {k: round(v, 1) for k, v in timings.items() if 'per_second' in k}})\n{out}", flush=True)
        good = sum(w in out for w in ("يظنون", "ميتا", "بصمة"))
        print(f"fixed {good}/3 planted mistakes; marks left: {'⟦' in out}")
        out, secs, usage, _ = chat(P["notes_system"], P["notes_user"].replace("{text}", text), 900)
        print(f"--- notes ({secs:.1f}s)\n{out}", flush=True)
    finally:
        proc.terminate(); proc.wait()
