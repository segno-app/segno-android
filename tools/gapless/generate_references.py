#!/usr/bin/env python3
"""Small ffmpeg-decoded ID-2 windows from the WS-2 synthetic tracks; no personal media.
Keep the spike's 4096-frame first/middle/last normalized cross-correlation checks for FLAC and Opus. AAC, MP3 and Vorbis
are best effort: their files are generated with frame counts only (no windows).
"""
import json
import subprocess
import tempfile
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SOURCE = ROOT / 'core/src/testFixtures/resources/synthetic-library'
OUT = ROOT / 'app/src/androidTest/assets/gapless'
OUT.mkdir(parents=True, exist_ok=True)
manifest = json.loads((OUT / 'manifest.json').read_text()) if (OUT / 'manifest.json').exists() else {}
# m4ams/m4aapple: edit-list layouts read by Mp4EditScannerDeviceTest (m4aapple needs macOS afconvert). The committed
# m4aheedit-1.m4a (Mp4EditScannerTest) came from an earlier version of this script (git history).
formats = {'flac': 44100, 'opus': 48000, 'm4a': 44100, 'vorbis': 44100, 'mp3': 44100, 'm4ams': 44100, 'm4aapple': 44100}
EXACT = ('flac', 'opus')


for fmt in sys.argv[1:] or formats:
    rate = formats[fmt]
    tracks = []
    for i in (1, 2):
        encoded = SOURCE / f'track-{i}.{fmt}'
        if fmt == 'mp3':
            encoded = OUT / f'mp3-{i}.mp3'
            subprocess.run(['ffmpeg', '-v', 'error', '-y', '-i', str(SOURCE / f'track-{i}.flac'),
                            '-c:a', 'libmp3lame', '-b:a', '192k', str(encoded)], check=True)
        elif fmt == 'm4ams':
            # FFmpeg < 8 (Debian's 7.1 on the QA server) layout: edit duration in a 1/1000 s movie timescale,
            # rounded down, and the true end only in the shortened last stts sample.
            encoded = OUT / f'm4ams-{i}.m4a'
            subprocess.run(['ffmpeg', '-v', 'error', '-y', '-i', str(SOURCE / f'track-{i}.flac'), '-c:a', 'aac',
                            '-b:a', '192k', '-movie_timescale', '1000', '-movflags', '+faststart', str(encoded)], check=True)
        elif fmt == 'm4aapple':
            # Apple's encoder (macOS afconvert): iTunSMPB only, no edit list.
            encoded = OUT / f'm4aapple-{i}.m4a'
            with tempfile.TemporaryDirectory() as tmp:
                wav = Path(tmp) / 'source.wav'
                subprocess.run(['ffmpeg', '-v', 'error', '-y', '-i', str(SOURCE / f'track-{i}.flac'), str(wav)], check=True)
                subprocess.run(['afconvert', '-f', 'm4af', '-d', 'aac', '-b', '256000', str(wav), str(encoded)], check=True)
        elif fmt == 'm4a':
            encoded = OUT / f'm4a-{i}.m4a'
            subprocess.run(['ffmpeg', '-v', 'error', '-y', '-i', str(SOURCE / f'track-{i}.flac'),
                            '-c:a', 'aac', '-b:a', '192k', '-movflags', '+faststart', str(encoded)], check=True)
        elif fmt == 'vorbis':
            encoded = OUT / f'vorbis-{i}.ogg'
            with tempfile.TemporaryDirectory() as tmp:
                wav = Path(tmp) / 'source.wav'
                subprocess.run(['ffmpeg', '-v', 'error', '-y', '-i', str(SOURCE / f'track-{i}.flac'), str(wav)], check=True)
                subprocess.run(['oggenc', '-Q', '-q', '5', '-o', str(encoded), str(wav)], check=True)
        pcm = subprocess.check_output(['ffmpeg', '-v', 'error', '-i', str(encoded),
                                       '-f', 's16le', '-ac', '2', '-ar', str(rate), '-'])
        if fmt == 'm4ams':
            # ffmpeg itself stops at the rounded edit end (17 frames early): decode without the edit list and cut
            # FFmpeg AAC's 1024-frame delay and the source's exact length instead.
            source = subprocess.check_output(['ffmpeg', '-v', 'error', '-i', str(SOURCE / f'track-{i}.flac'), '-f', 's16le', '-'])
            raw = subprocess.check_output(['ffmpeg', '-v', 'error', '-ignore_editlist', '1', '-i', str(encoded),
                                           '-f', 's16le', '-ac', '2', '-ar', str(rate), '-'])
            assert len(raw) >= 1024 * 4 + len(source)
            pcm = raw[1024 * 4:1024 * 4 + len(source)]
        frames = len(pcm) // 4
        if fmt not in EXACT:
            tracks.append({'frames': frames})
            continue
        if i == 1:
            center = rate // 2
            (OUT / f'{fmt}-seek.s16').write_bytes(pcm[(center-4096)*4:(center+8192)*4])
        offsets = [0, frames // 2, frames - 4096]
        name = f'{fmt}-{i}.s16'
        (OUT / name).write_bytes(b''.join(pcm[p*4:(p+4096)*4] for p in offsets))
        tracks.append({'frames': frames, 'offsets': offsets, 'windows': name})
    manifest[fmt] = {'rate': rate, 'tracks': tracks}
(OUT / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
print(json.dumps(manifest))
