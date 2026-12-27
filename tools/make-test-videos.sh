#!/usr/bin/env bash
# Makes the small videos that PlayerTest plays. They are drawn by ffmpeg, so nobody owns them.
# Each corner has its own colour, which shows a flipped or turned picture at once.
# Usage: tools/make-test-videos.sh   (needs ffmpeg with x264 and libaom)
set -euo pipefail
out=$(realpath "$(dirname "$0")/..")/app/src/androidTest/assets
mkdir -p "$out"

make() { # name, size, frame rate, seconds, then ffmpeg output options
  local name=$1 size=$2 rate=$3 seconds=$4; shift 4
  local picture="color=gray:s=$size:r=$rate:d=$seconds"
  picture+=",drawbox=0:0:iw/4:ih/4:red:fill,drawbox=iw*3/4:0:iw/4:ih/4:lime:fill"
  picture+=",drawbox=0:ih*3/4:iw/4:ih/4:blue:fill,drawbox=iw*3/4:ih*3/4:iw/4:ih/4:yellow:fill"
  picture+="[back];color=white:s=40x40:r=$rate:d=$seconds[box];[back][box]overlay=x='mod(t*200,W)':y=H/2-20"
  ffmpeg -v error -y -f lavfi -i "$picture" -f lavfi -i "sine=440:r=44100:d=$seconds" \
    -c:a aac -b:a 48k -g "$(printf '%.0f' "$rate")" -map_metadata -1 -fflags +bitexact -flags:a +bitexact "$@" "$out/$name"
}

sdr=(-c:v libx264 -crf 28 -pix_fmt yuv420p -colorspace bt709 -color_primaries bt709 -color_trc bt709 -color_range tv -vf scale=out_color_matrix=bt709)
pq=(-colorspace bt2020nc -color_primaries bt2020 -color_trc smpte2084)
make 30fps.mp4 640x360 30 12 "${sdr[@]}"
make small.mp4 480x270 25 3 "${sdr[@]}"
make 60fps.mkv 640x360 60 6 "${sdr[@]}"
# AV1, because the emulator cannot decode 10-bit HEVC.
make hdr.mkv 640x360 30 4 -c:v libaom-av1 -cpu-used 6 -crf 40 -b:v 0 -pix_fmt yuv420p10le "${pq[@]}"
# Says it is HDR only inside the video stream: the container's colour block gets an unknown name.
make hidden-hdr.mkv 640x360 30 4 -c:v libx264 -crf 28 -pix_fmt yuv420p "${pq[@]}"
python3 - "$out/hidden-hdr.mkv" <<'P'
import sys
path = sys.argv[1]
data = open(path, 'rb').read()
at = data.index(b'\x55\xb0', 0, 4096)
open(path, 'wb').write(data[:at] + b'\x55\xbf' + data[at + 2:])
P
make upright.mp4 640x360 30 4 "${sdr[@]}"
ffmpeg -v error -y -display_rotation 90 -i "$out/upright.mp4" -c copy -fflags +bitexact "$out/turned.mp4"
rm "$out/upright.mp4"
# Two sizes in one stream, as a TV recording can have.
make first.ts 480x270 25 3 "${sdr[@]}" -muxdelay 0
make second.ts 360x360 25 3 "${sdr[@]}" -muxdelay 0 -output_ts_offset 3
cat "$out/first.ts" "$out/second.ts" > "$out/changes-size.ts"
rm "$out/first.ts" "$out/second.ts"
head -c 20000 "$out/small.mp4" > "$out/broken.mp4"
ls -l "$out"
