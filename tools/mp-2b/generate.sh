#!/usr/bin/env bash
# A synthetic 16 s stereo chirp (no real music; every position sounds different, so a start can be matched)
# as an Opus 128 transcode from 0 and from each `offsetMs` the device tests ask (Segno starts a transcode at the exact ms,
# `-ss <offsetMs>ms` before the input as in its ffmpeg command).
# Output: app/src/androidTest/assets/mp2b/. Needs ffmpeg with libopus.
set -euo pipefail
out="$(cd "$(dirname "$0")/../.." && pwd)/app/src/androidTest/assets/mp2b"
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
mkdir -p "$out"
ffmpeg -y -loglevel error -f lavfi -i "aevalsrc=0.4*sin(2*PI*(200*t+40*t*t))|0.3*sin(2*PI*(900*t-20*t*t)):s=48000:d=16" -c:a flac "$tmp/song.flac"
ffmpeg -y -loglevel error -i "$tmp/song.flac" -map 0:a:0 -b:a 128k -c:a libopus -f opus "$out/full.opus"
for ms in 8030 8500 8900; do
  ffmpeg -y -loglevel error -ss "${ms}ms" -i "$tmp/song.flac" -map 0:a:0 -b:a 128k -c:a libopus -f opus "$out/from$ms.opus"
done
ls -l "$out"
