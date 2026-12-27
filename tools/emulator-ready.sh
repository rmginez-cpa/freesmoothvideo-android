# Sourced by the emulator scripts: waits for the emulator and sets $adb.
# Usage: source tools/emulator-ready.sh [serial]
sdk=${ANDROID_HOME:-$(sed -n 's/^sdk.dir=//p' local.properties)}
adb=("$sdk/platform-tools/adb")
[ -n "${1:-}" ] && adb+=(-s "$1")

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
