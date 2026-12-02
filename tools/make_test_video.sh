#!/usr/bin/env bash
# Makes test videos whose correct slit-scan output is known, plus the reference PNG
# computed independently by ffmpeg. Copy the .mp4 to the phone, run it through the app
# with the position slider at 50% and "Every frame", then compare with the reference.
#
#   usage: tools/make_test_video.sh [outdir] [width] [height] [frames]
#
# Source pattern (every frame):
#   R = horizontal position (0 at left edge, 255 at right edge)  -> shows WHICH column was taken
#   G = frame number * 11 (mod 256)                              -> shows frame ORDER / count
#   B = vertical position                                        -> shows full height is kept
# Expected output at 50%: width = number of frames, height = video height,
# R is about 128 everywhere, G climbs 0,11,22,...,wraps every ~23 frames, B is a top-to-bottom ramp.
set -euo pipefail
OUT="${1:-./slitscan_test}"
W="${2:-1920}"
H="${3:-1080}"
N="${4:-300}"
mkdir -p "$OUT"

GEQ="r='X*255/W':g='mod(N*11,256)':b='Y*255/H'"
BASE="color=c=black:s=${W}x${H}:r=30,format=gbrp,geq=${GEQ},scale=out_color_matrix=bt709:out_range=tv:flags=accurate_rnd+full_chroma_int,format=yuv420p"
TAGS=(-colorspace bt709 -color_primaries bt709 -color_trc bt709 -color_range tv)

# 1) constant frame rate
ffmpeg -v error -y -f lavfi -i "$BASE" -frames:v "$N" -c:v libx264 -crf 12 -pix_fmt yuv420p "${TAGS[@]}" "$OUT/test_cfr.mp4"

# 2) variable frame rate: same content with frames 3, 10, 17, ... dropped (timestamps keep their gaps)
ffmpeg -v error -y -f lavfi -i "$BASE" -frames:v "$N" -vf "select='not(eq(mod(n,7),3))'" -fps_mode passthrough \
  -c:v libx264 -crf 12 -pix_fmt yuv420p "${TAGS[@]}" "$OUT/test_vfr.mp4"

for f in test_cfr test_vfr; do
  COUNT=$(ffprobe -v error -count_frames -select_streams v:0 -show_entries stream=nb_read_frames -of csv=p=0 "$OUT/$f.mp4")
  X=$(( W * 500 / 1000 ))          # same formula as the app: floor(width * permille / 1000)
  [ "$X" -ge "$W" ] && X=$(( W - 1 ))
  ffmpeg -v error -y -i "$OUT/$f.mp4" \
    -vf "scale=in_color_matrix=bt709:in_range=tv:out_range=pc:flags=accurate_rnd+full_chroma_int+bitexact,format=rgb24,crop=1:ih:${X}:0,tile=${COUNT}x1" \
    -frames:v 1 "$OUT/${f}_expected_50pct.png"
  echo "$f.mp4: $COUNT frames  ->  expected ${COUNT} x ${H} PNG at column x=$X  ($OUT/${f}_expected_50pct.png)"
done
