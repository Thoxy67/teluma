#!/bin/bash
# Test media for tools/mock_iptv.py: 3 HLS channels, an endless-loop TS, a movie (mp4 + mkv/AC3), logos, a poster.
# Usage: tools/make_media.sh OUT_DIR   then   python3 tools/mock_iptv.py OUT_DIR 127.0.0.1 8765
# On an Android box: adb reverse tcp:8765 tcp:8765, then add Xtream http://127.0.0.1:8765 user / pass
set -e
D=${1:?out dir}; mkdir -p "$D"; cd "$D"
i=0
for src in "testsrc2=size=1280x720:rate=25" "smptehdbars=size=1280x720:rate=25" "mandelbrot=size=1280x720:rate=25"; do
  i=$((i+1)); mkdir -p ch$i
  ffmpeg -loglevel error -y -f lavfi -i "$src" -f lavfi -i "sine=frequency=$((300*i)):sample_rate=48000" -t 120 \
    -c:v libx264 -preset veryfast -g 50 -pix_fmt yuv420p -c:a aac -b:a 96k -f hls -hls_time 4 -hls_list_size 0 ch$i/index.m3u8
  ffmpeg -loglevel error -y -f lavfi -i "color=c=0x$((i*3))$((i*2))a0c0:size=200x120" -frames:v 1 logo$i.png
done
ffmpeg -loglevel error -y -i ch1/index.m3u8 -c copy -t 60 live.ts
ffmpeg -loglevel error -y -f lavfi -i "testsrc=size=1280x720:rate=25" -f lavfi -i "sine=frequency=500" -t 90 -c:v libx264 -preset veryfast -pix_fmt yuv420p -c:a aac movie.mp4
ffmpeg -loglevel error -y -i movie.mp4 -c:v copy -c:a ac3 movie.mkv
ffmpeg -loglevel error -y -f lavfi -i "gradients=size=300x450" -frames:v 1 poster.png
