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
    dismiss()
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


def dismiss():
    """A system "isn't responding" dialog over the app: Wait."""
    found = nodes()
    if any("responding" in t or "keeps stopping" in t for t, _, _ in found):
        for t, (x1, y1, x2, y2), _ in found:
            if t in ("Wait", "Close app"):
                adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2)); time.sleep(1.5); print("dismissed a system dialog"); return


def save_layout(name):
    found = nodes()
    with open(f"{OUT}/{step:02d}-{name}.layout.txt", "w") as f:
        for text, b, scroll in found:
            if text or scroll: f.write(f"{b} {'[scroll] ' if scroll else ''}{text[:80]!r}\n")


def find(text, exact=False, region=None):
    region = region or (H * 0.06, H * 0.87)  # on screen, above the tab bar
    for t, (x1, y1, x2, y2), _ in nodes():
        if not t: continue
        ok = t == text if exact else text in t
        if ok and region[0] <= (y1 + y2) / 2 <= region[1]: return (x1, y1, x2, y2)
    return None


def tap_text(text, exact=False, region=None, scroll=0):
    """Taps the text; [scroll] times scrolls the page up to find it when it is below."""
    for k in range(scroll + 1):
        b = find(text, exact, region)
        if b:
            adb("shell", "input", "tap", str((b[0] + b[2]) // 2), str((b[1] + b[3]) // 2)); time.sleep(1.5); return True
        if k < scroll: swipe(H * 0.75, H * 0.45)
    print("not found:", text); return False


def to_top(times=4):
    for _ in range(times): swipe(H * 0.30, H * 0.80, ms=200)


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

# Timing to shot changes (the demo video changes picture every 7 s: 85 changes).
if tap_text("قراءة"):
    if tap_text("ضبط التوقيت على تغيّر اللقطات", scroll=3):
        shot("shots-dialog")
        if tap_text("حلّل", exact=True):
            for k in range(60):
                time.sleep(3)
                if any("لقيت" in t or "ما قدرت" in t for t, _, _ in nodes()): break
            shot("shots-result"); save_layout("shots-result")
            if not tap_text("طبّق", exact=True): tap_text("حسناً", exact=True)
            shot("shots-applied")
    tap_text("قراءة")

# Burn, models, settings.
tab("حرق"); time.sleep(2); shot("burn"); save_layout("burn")
# The new looks behind the text: one box per line, one box for all lines, a soft shadow.
if tap_text("صندوق", exact=True, scroll=4):
    if tap_text("صندوق واحد", exact=True, scroll=2): to_top(); shot("burn-box-one"); save_layout("burn-box-one")
    if tap_text("لكل سطر", exact=True, scroll=4): to_top(); shot("burn-box-lines")
if tap_text("حدود", exact=True, scroll=4):
    b = find("ظل خفيف")
    if b: adb("shell", "input", "tap", str(int(W * 0.10)), str(b[3] + 10)); time.sleep(1.5)
    to_top(); shot("burn-shadow")
    if tap_text("بدون", exact=True, scroll=4): to_top(); shot("burn-shadow-only")
to_top()
for k in range(3):
    swipe(H * 0.80, H * 0.35); shot(f"burn-up-{k + 1}")
tab("النماذج"); time.sleep(2); shot("models")
tab("الإعدادات"); time.sleep(2); shot("settings")
for k in range(2):
    swipe(H * 0.80, H * 0.30); shot(f"settings-up-{k + 1}")

# Back to Transcribe, a long fling through the list.
tab("تفريغ"); time.sleep(2); shot("transcribe-again")
swipe(H * 0.85, H * 0.25, ms=120); shot("transcribe-fling")

# Watch last: on the emulator the native library crashes when it loads (the x86 image cannot
# translate the newer arm64 instructions it is built with), and the app closes.
# Watch tab: list, tools, quick review.
tab("مشاهدة"); time.sleep(3); adb("shell", "input", "keyevent", "KEYCODE_MEDIA_PAUSE"); shot("watch"); save_layout("watch")
swipe(H * 0.82, H * 0.55); shot("watch-list-up")
if tap_text("مراجعة سريعة"):
    time.sleep(2); shot("watch-quick-review"); save_layout("watch-quick-review")
    swipe(H * 0.55, H * 0.40); shot("watch-quick-review-scrolled")
    if tap_text("توسيع ودمج"): shot("watch-quick-review-more")
    tap_text("إنهاء"); shot("watch-quick-review-closed")
if tap_text("اسحب"): shot("watch-tools-folded")

adb("shell", "pkill", "-INT", "screenrecord"); time.sleep(4); recorder.terminate()
adb("pull", "/sdcard/run.mp4", f"{OUT}/run.mp4")
print("done:", step, "screenshots")
