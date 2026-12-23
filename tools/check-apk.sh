#!/usr/bin/env bash
# Checks an APK against the rules Google Play enforces for native code and for us.
# Usage: tools/check-apk.sh path/to/app.apk
set -euo pipefail
apk=$(realpath "$1")
cd "$(dirname "$0")/.."
sdk=${ANDROID_HOME:-$(sed -n 's/^sdk.dir=//p' local.properties)}
tools=$(ls -d "$sdk"/build-tools/* | sort -V | tail -1)
readelf=$(ls "$sdk"/ndk/*/toolchains/llvm/prebuilt/*/bin/llvm-readelf | sort -V | tail -1)

"$tools/zipalign" -c -P 16 4 "$apk" || { echo "Native code is not aligned to 16 KB in the APK"; exit 1; }
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
unzip -q "$apk" 'lib/*' -d "$work"
found=0
while read -r lib; do
  found=1
  while read -r align; do
    [ $((align)) -ge 16384 ] || { echo "$(basename "$lib") has a segment aligned to $align"; exit 1; }
  done < <("$readelf" -lW "$lib" | awk '$1 == "LOAD" { print $NF }')
done < <(find "$work/lib" -name '*.so')
[ $found = 1 ] || { echo "No native code found"; exit 1; }

shaders=$(unzip -l "$apk" | grep -cE 'engine/shaders/.*\.(frag|vert|comp)$')
source=$(ls engine/src/main/resources/com/freesmoothvideo/engine/shaders | wc -l)
[ "$shaders" = "$source" ] || { echo "The APK has $shaders of $source shaders"; exit 1; }
permissions=$("$tools/aapt2" dump permissions "$apk" | grep 'uses-permission' | grep -v 'DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION' || true)
[ -z "$permissions" ] || { echo "Unexpected permissions:"; echo "$permissions"; exit 1; }
echo "OK: $(basename "$apk"), $(($(stat -c %s "$apk") / 1024)) KB, 16 KB pages, $shaders shaders, no permissions"
