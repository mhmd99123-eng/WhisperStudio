#!/usr/bin/env python3
"""Drives the app on the emulator like a user: every tab, scrolling the lists and panels,
the filters, quick review. A screenshot after each step (and the screen layout as XML), so
crowding, cut-off panels and stuck parts can be seen without a phone.

Usage: drive.py <out dir>"""
import os, re, subprocess, sys, time
import xml.etree.ElementTree as ET

OUT = sys.argv[1]
os.makedirs(OUT, exist_ok=True)
step = 0


def adb(*args, check=False):
    r = subprocess.run(["adb", *args], capture_output=True)
    if check and r.returncode: print("adb failed:", args, r.stderr.decode(errors="replace")[-300:])
    return r.stdout


def size():
    m = re.search(rb"(\d+)x(\d+)", adb("shell", "wm", "size").splitlines()[-1])
    return int(m.group(1)), int(m.group(2))


W, H = size()
print(f"screen {W}x{H}")


def shot(name):
    global step
    step += 1
    time.sleep(1.2)
    png = adb("exec-out", "screencap", "-p")
    path = f"{OUT}/{step:02d}-{name}.png"
    open(path, "wb").write(png)
    print("shot", path, len(png))


tabs = {}  # tab label -> centre, from the last dump that worked


def nodes():
    # A playing video keeps the screen busy and uiautomator then gives up ("could not get idle
    # state"): pause it and try again.
    root = None
    for attempt in range(3):
        adb("shell", "rm", "-f", "/sdcard/ui.xml")
        adb("shell", "uiautomator", "dump", "--compressed", "/sdcard/ui.xml")
        raw = adb("exec-out", "cat", "/sdcard/ui.xml")
        try: root = ET.fromstring(raw); break
        except ET.ParseError:
            adb("shell", "input", "keyevent", "KEYCODE_MEDIA_PAUSE"); time.sleep(1.5)
    if root is None: return []
    out = []
    for n in root.iter("node"):
        b = re.findall(r"\d+", n.get("bounds", ""))
        if len(b) == 4: out.append((n.get("text", "") or n.get("content-desc", ""), tuple(map(int, b)), n.get("scrollable") == "true"))
    for t, (x1, y1, x2, y2), _ in out:
        if t and (y1 + y2) / 2 >= H * 0.85: tabs.setdefault(t, ((x1 + x2) // 2, (y1 + y2) // 2))
    return out


def save_layout(name):
    found = nodes()
    with open(f"{OUT}/{step:02d}-{name}.layout.txt", "w") as f:
        for text, b, scroll in found:
            if text or scroll: f.write(f"{b} {'[scroll] ' if scroll else ''}{text[:80]!r}\n")


def tap_text(text, exact=False, region=None):
    for t, (x1, y1, x2, y2), _ in nodes():
        if not t: continue
        ok = t == text if exact else text in t
        if ok and (region is None or region[0] <= (y1 + y2) / 2 <= region[1]):
            adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2)); time.sleep(1.5); return True
    print("not found:", text); return False


def tab(label):
    if tap_text(label, exact=True, region=(H * 0.85, H)): return True
    if label in tabs:  # the screen could not be read: the tab bar does not move
        x, y = tabs[label]; adb("shell", "input", "tap", str(x), str(y)); time.sleep(1.5)
        print("tapped from earlier layout:", label); return True
    return False


def swipe(y_from, y_to, ms=500, x=None):
    adb("shell", "input", "swipe", str(x or W // 2), str(int(y_from)), str(x or W // 2), str(int(y_to)), str(ms)); time.sleep(1.0)


recorder = subprocess.Popen(["adb", "shell", "screenrecord", "--bit-rate", "4000000", "--time-limit", "175", "/sdcard/run.mp4"])
time.sleep(1)
adb("shell", "am", "start", "-n", "com.whisperstudio/.MainActivity"); time.sleep(8)
shot("transcribe-start"); save_layout("transcribe-start")

# Transcribe tab: the lower list, then the upper panel, then the filters.
for k in range(3):
    swipe(H * 0.80, H * 0.45); shot(f"transcribe-list-up-{k + 1}")
save_layout("transcribe-after-list-scroll")
for k in range(2):
    swipe(H * 0.30, H * 0.12); shot(f"transcribe-top-up-{k + 1}")
swipe(H * 0.15, H * 0.60); shot("transcribe-top-down")
if tap_text("قراءة"): shot("transcribe-filter-reading")
if tap_text("قراءة"): pass
if tap_text("اقتراحات"): shot("transcribe-filter-suggestions")
if tap_text("إخفاء الملف"): shot("transcribe-hide-file"); save_layout("transcribe-hide-file")

# Watch tab: list, tools, quick review.
tab("مشاهدة"); time.sleep(3); adb("shell", "input", "keyevent", "KEYCODE_MEDIA_PAUSE"); shot("watch"); save_layout("watch")
swipe(H * 0.82, H * 0.55); shot("watch-list-up")
if tap_text("مراجعة سريعة"):
    time.sleep(2); shot("watch-quick-review"); save_layout("watch-quick-review")
    swipe(H * 0.55, H * 0.40); shot("watch-quick-review-scrolled")
    if tap_text("توسيع ودمج"): shot("watch-quick-review-more")
    tap_text("إنهاء"); shot("watch-quick-review-closed")
if tap_text("اسحب"): shot("watch-tools-folded")

# Burn, models, settings.
tab("حرق"); time.sleep(2); shot("burn"); save_layout("burn")
for k in range(3):
    swipe(H * 0.80, H * 0.35); shot(f"burn-up-{k + 1}")
tab("النماذج"); time.sleep(2); shot("models")
tab("الإعدادات"); time.sleep(2); shot("settings")
for k in range(2):
    swipe(H * 0.80, H * 0.30); shot(f"settings-up-{k + 1}")

# Back to Transcribe, a long fling through the list.
tab("تفريغ"); time.sleep(2); shot("transcribe-again")
swipe(H * 0.85, H * 0.25, ms=120); shot("transcribe-fling")

adb("shell", "pkill", "-INT", "screenrecord"); time.sleep(4); recorder.terminate()
adb("pull", "/sdcard/run.mp4", f"{OUT}/run.mp4")
print("done:", step, "screenshots")
