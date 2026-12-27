#!/usr/bin/env bash
# Runs PlayerTest and HomeTest in an emulator: seeking, pausing, rotating, losing the surface, HDR, broken
# graphics and more. It says nothing about smoothness.
# Usage: tools/emulator-player.sh [serial] [test method,...]
set -euo pipefail
cd "$(dirname "$0")/.."
source tools/emulator-ready.sh "${1:-}"
id=com.freesmoothvideo.app.debug
out=build/player
mkdir -p "$out"

"${adb[@]}" install -r app/build/outputs/apk/debug/app-debug.apk
"${adb[@]}" install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
class=com.freesmoothvideo.app.player.PlayerTest
all=$class,com.freesmoothvideo.app.home.HomeTest
[ -n "${2:-}" ] && class=$(sed "s/\([^,]*\)/$class#\1/g" <<< "$2") || class=$all
"${adb[@]}" logcat -G 16M || true
"${adb[@]}" logcat -c
timeout 1500 "${adb[@]}" shell am instrument -w -r -e class "$class" "$id.test/androidx.test.runner.AndroidJUnitRunner" > "$out/result.txt" || true
"${adb[@]}" logcat -d > "$out/logcat.txt"

awk '/STATUS: test=/ { sub(/.*test=/, ""); test = $0 }
     /STATUS_CODE: 0/ { print "PASSED " test }
     /STATUS_CODE: -[0-9]/ { print "FAILED " test }' "$out/result.txt"
sed -n 's/.* TimingReport: /timing report: /p' "$out/logcat.txt"
if ! grep -q '^OK ([1-9]' "$out/result.txt"; then
  grep -E 'Error|Exception|at com\.freesmoothvideo|INSTRUMENTATION_RESULT|Process crashed' "$out/result.txt" | uniq | head -60
  echo "--- the app's own log"
  grep -vE ':  +at |\.\.\. [0-9]+ more' "$out/logcat.txt" | grep -E 'FreeSmoothVideo|ExoPlayerImplInternal|AndroidRuntime|>>> com\.freesmooth' | tail -60
  exit 1
fi
echo "Player test passed"
