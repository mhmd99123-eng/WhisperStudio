#!/usr/bin/env python3
"""Runs the app's context-assistant prompts (assets/assistant/prompts.json) on a sample
transcript with typical recognition mistakes, with the same model the app downloads."""
import hashlib, json, os, sys, time, urllib.request
from llama_cpp import Llama

URL = sys.argv[1]
path = "/tmp/assistant.gguf"
if not os.path.exists(path):
    urllib.request.urlretrieve(URL, path)
h = hashlib.sha256()
with open(path, "rb") as f:
    for block in iter(lambda: f.read(1 << 24), b""):
        h.update(block)
print(f"model sha256 = {h.hexdigest()} ({os.path.getsize(path)} bytes)")
P = json.load(open("app/src/main/assets/assistant/prompts.json", encoding="utf-8"))
llm = Llama(model_path=path, n_ctx=4096, n_threads=4, verbose=False)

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
user = P["fix_user"].replace("{names}", P["fix_names"].replace("{names}", "واتساب، ميتا، Google Drive")).replace("{context}", "").replace("{lines}", numbered)
t = time.time()
r = llm.create_chat_completion(messages=[{"role": "system", "content": P["fix_system"]}, {"role": "user", "content": user}], temperature=0, max_tokens=700)
out = r["choices"][0]["message"]["content"]
print(f"--- fix ({time.time() - t:.1f}s, {r['usage']})\n{out}")
fixed = dict((int(a), b.strip()) for a, b in (l.split("|", 1) for l in out.splitlines() if "|" in l and l.split("|", 1)[0].strip().isdigit()))
ok = len(fixed) == len(lines) and "يظنون" in fixed.get(5, "") and "بصمة" in fixed.get(8, "") and "⟦" not in out

text = "\n".join(l.replace("⟦", "").replace("⟧", "") for l in lines)
t = time.time()
r = llm.create_chat_completion(messages=[{"role": "system", "content": P["notes_system"]}, {"role": "user", "content": P["notes_user"].replace("{text}", text)}], temperature=0, max_tokens=900)
print(f"--- notes ({time.time() - t:.1f}s)\n{r['choices'][0]['message']['content']}")
print("PASS" if ok else "CHECK OUTPUT")
