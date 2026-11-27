#!/bin/bash
# On the emulator: install the APK, put the demo project into the app's files (root), drive it.
# Usage: run.sh <apk> <out dir>
set -x
APK=$1; OUT=$2; PKG=com.whisperstudio; FILES=/data/data/$PKG/files
mkdir -p "$OUT"
adb root; sleep 4; adb wait-for-device
adb shell getprop ro.product.cpu.abilist
adb shell wm size 1080x2316; adb shell wm density 450
# The slow emulator makes the launcher "not respond" and its dialog covers the app: no launcher,
# no error dialogs.
adb shell pm disable-user --user 0 com.google.android.apps.nexuslauncher || true
adb shell settings put global hide_error_dialogs 1 || true
adb install -r -g "$APK" || { echo "INSTALL FAILED"; exit 1; }
adb shell monkey -p $PKG -c android.intent.category.LAUNCHER 1; sleep 10; adb shell am force-stop $PKG
python3 tools/ui_check/make_demo.py /tmp/demo $FILES
adb shell mkdir -p $FILES/projects
adb push /tmp/demo/demo.mp4 $FILES/demo.mp4
adb push /tmp/demo/session.json $FILES/session.json
adb push /tmp/demo/projects/demo.json $FILES/projects/demo.json
owner=$(adb shell stat -c %u /data/data/$PKG | tr -d '\r')
adb shell chown -R $owner:$owner $FILES
adb shell restorecon -R $FILES
adb logcat -c
python3 tools/ui_check/drive.py "$OUT"
adb logcat -d -v time > "$OUT/logcat.txt"
grep -E "AndroidRuntime|FATAL|ANR in|whisperstudio" "$OUT/logcat.txt" | grep -v -E "^\s*$" | head -60
true
