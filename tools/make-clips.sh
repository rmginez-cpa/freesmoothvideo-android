#!/usr/bin/env bash
# Prepares real footage for the quality test in :engine. Give it 1080p clips named
# crowd_run, old_town_cross, riverbed and tractor (any container), for example the classic
# test sequences from https://media.xiph.org/video/derf/. The clips are not part of this repository.
#
# From the first 250 frames it takes three in a row out of every 24, stored as raw grey pictures. The test
# hides the middle one, guesses it, and scores the guess.
# Usage: tools/make-clips.sh input-folder output-folder
#        ./gradlew :engine:test -PclipsDir=/absolute/output-folder
set -euo pipefail
in=$1 out=$2
mkdir -p "$out"
for name in crowd_run old_town_cross riverbed tractor; do
  file=$(find "$in" -name "$name*" -type f | head -1)
  [ -n "$file" ] || { echo "No clip named $name in $in"; exit 1; }
  ffmpeg -v error -y -i "$file" -vf "crop=1920:1080,select='lt(mod(n,24),3)*lt(n,250)',format=gray" \
    -fps_mode passthrough -f rawvideo "$out/$name.gray"
  echo "$out/$name.gray"
done
