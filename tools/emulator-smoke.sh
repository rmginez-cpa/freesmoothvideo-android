#!/usr/bin/env bash
# Runs the quick speed test in an emulator and checks that every shader gives the reference
# picture there. It says nothing about speed: emulators are far too slow for that.
# Usage: tools/emulator-smoke.sh [serial]
set -euo pipefail
cd "$(dirname "$0")/.."
sdk=${ANDROID_HOME:-$(sed -n 's/^sdk.dir=//p' local.properties)}
adb=("$sdk/platform-tools/adb")
[ $# -gt 0 ] && adb+=(-s "$1")
id=com.freesmoothvideo.app.debug
out=build/smoke
mkdir -p "$out"

timeout 300 "${adb[@]}" wait-for-device
for _ in $(seq 120); do
  [ "$("${adb[@]}" shell getprop sys.boot_completed | tr -d '\r')" = 1 ] && break
  sleep 5
done
[ "$("${adb[@]}" shell getprop sys.boot_completed | tr -d '\r')" = 1 ] || { echo "The emulator did not start"; exit 1; }
# Google's "atd" test images do not draw app windows unless told to.
"${adb[@]}" shell setprop debug.hwui.drawing_enabled 1 || true
# Slow emulators show "not responding" dialogs that cover the app.
"${adb[@]}" shell settings put global hide_error_dialogs 1
"${adb[@]}" install -r app/build/outputs/apk/debug/app-debug.apk
"${adb[@]}" shell am force-stop "$id"
"${adb[@]}" logcat -c
"${adb[@]}" shell am start -n "$id/com.freesmoothvideo.app.probe.ProbeActivity" --es autorun QUICK

# Only this app's own crashes count; others are common on a fresh emulator.
crash='Process: com\.freesmoothvideo\.app\.debug,|>>> com\.freesmoothvideo\.app\.debug <<<|FreeSmoothVideo: Test failed'
for _ in $(seq 180); do
  "${adb[@]}" logcat -d > "$out/logcat.txt"
  grep -qE "FreeSmoothVideo: NOTES|$crash" "$out/logcat.txt" && break
  sleep 5
done
"${adb[@]}" exec-out screencap -p > "$out/screen.png" || true
grep 'FreeSmoothVideo:' "$out/logcat.txt" | sed 's/.*FreeSmoothVideo: //' | tee "$out/report.txt"

if grep -E "$crash" "$out/logcat.txt"; then echo "The app failed"; exit 1; fi
passed=$(grep -c 'PASSED' "$out/report.txt" || true)
[ "$passed" = 3 ] || { echo "Only $passed of 3 picture checks passed"; exit 1; }
grep -q '^LONG RUN' "$out/report.txt" || { echo "No long run was made"; exit 1; }
echo "Smoke test passed"
