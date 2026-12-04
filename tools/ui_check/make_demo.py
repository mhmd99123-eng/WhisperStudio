#!/usr/bin/env python3
"""A project like a real one, for the emulator UI check: a 10-minute video (test picture and
tone), about 600 cues (some on two lines, some with doubtful words), a few dozen suggestions,
and the session that opens it. Written into <out>, to be copied into the app's files.

Usage: make_demo.py <out dir> <package files dir on the device>"""
import json, os, random, subprocess, sys

out, files = sys.argv[1], sys.argv[2]
os.makedirs(out, exist_ok=True)
random.seed(4)
WORDS = ("the of and to a in that is was he for it with as his on be at by had not are but from or have an they which one you were all "
         "we her she there would their will when who him been has more if no out so said what up its about than into them can only other "
         "time new some could these two may first then do any like my now over such our man me even most made after also did many off before "
         "must well back through years where much your way down should because each just those people how too little state good very make world "
         "still own see men work long get here between both life being under never day same another know while last might us great old year").split()

def sentence():
    n = random.randint(3, 14)
    w = [random.choice(WORDS) for _ in range(n)]
    w[0] = w[0].capitalize()
    return " ".join(w) + random.choice([".", ".", ",", "?", "!"])

cues, t = [], 240
while t < 598_000 and len(cues) < 600:
    text = sentence()
    if len(text) > 42:
        words = text.split(); half = len(words) // 2
        text = " ".join(words[:half]) + "\n" + " ".join(words[half:])
    span = random.randint(700, 3200)
    count = len(text.split())
    doubt = sorted(random.sample(range(count), random.randint(1, 2))) if random.random() < 0.13 else []
    cue = {"id": f"c{len(cues)}", "start": t, "end": t + span, "text": text}
    if doubt: cue["doubt"] = doubt
    cues.append(cue)
    t += span + random.randint(30, 400)
suggestions = []
for c in random.sample(cues, 24):
    words = c["text"].split()
    words[random.randrange(len(words))] = random.choice(WORDS)
    suggestions.append({"cue": c["id"], "before": c["text"], "after": " ".join(words)})
project = {"id": "demo", "uri": f"file://{files}/demo.mp4", "name": "demo.mp4", "resume": -1, "updated": 1, "cues": cues,
           "secondName": "", "second": [], "speakers": [], "turns": [], "suggestions": suggestions, "missed": []}
session = {"model": "ggml-parakeet-ultra-q8_0.bin", "running": False, "project": "demo", "options": {}, "queueActive": False, "queue": []}
os.makedirs(f"{out}/projects", exist_ok=True)
json.dump(project, open(f"{out}/projects/demo.json", "w"), ensure_ascii=False)
json.dump(session, open(f"{out}/session.json", "w"), ensure_ascii=False)
# Three different pictures taking turns every 7 s: a shot change every 7 s (85 in all), for
# timing lines to shot changes.
subprocess.run(["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=24:duration=600",
                "-f", "lavfi", "-i", "smptehdbars=size=640x360:rate=24:duration=600",
                "-f", "lavfi", "-i", "color=c=0x6a4a2a:size=640x360:rate=24:duration=600,drawgrid=w=80:h=60:t=4:c=white",
                "-f", "lavfi", "-i", "sine=frequency=440:duration=600",
                "-filter_complex", "[0][1]overlay=enable='eq(mod(floor(t/7),3),1)'[a];[a][2]overlay=enable='eq(mod(floor(t/7),3),2)'[v]",
                "-map", "[v]", "-map", "3", "-c:v", "libx264", "-preset", "veryfast", "-b:v", "300k",
                "-c:a", "aac", "-b:a", "48k", "-shortest", f"{out}/demo.mp4"], check=True)
print(f"{len(cues)} cues, {sum(1 for c in cues if 'doubt' in c)} doubtful, {len(suggestions)} suggestions")
