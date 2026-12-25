#!/usr/bin/env python3
"""Generate synthetic gapless fixtures for the ADR-001 audio-engine spike.

One continuous, non-periodic stereo signal (two chirps plus band-limited noise) is cut into
three consecutive tracks with odd sample counts. Played back to back, the tracks must
reproduce the signal without a gap, overlap or shift at either boundary.

Each format is encoded per track. A reference decode of every encoded file is made with the
ffmpeg CLI (which honours LAME/Xing, edit lists, iTunSMPB and Ogg granule positions) and is
used by analyze.py to align the engine output.

Usage: python3 make_fixtures.py OUTDIR      (needs numpy, ffmpeg, oggenc; afconvert optional)
Writes OUTDIR/media/*, OUTDIR/ref/*.s16 and OUTDIR/manifest.json.
"""

import json
import shutil
import subprocess
import sys
import wave
from pathlib import Path

import numpy as np

# Odd lengths: no track ends on a codec frame boundary (MP3 1152, AAC 1024, Opus 960, Vorbis 2048).
LENGTHS = {44100: [91877, 88211, 95003], 48000: [100001, 91873, 97001]}
SEED = 20261020


def run(*args, **kw):
    return subprocess.run([str(a) for a in args], check=True, **kw)


def signal(rate, frames):
    t = np.arange(frames) / rate
    rng = np.random.default_rng(SEED + rate)
    noise = rng.standard_normal((frames, 2))
    # Band-limit the noise to 5 kHz so every lossy codec keeps its waveform.
    spec = np.fft.rfft(noise, axis=0)
    spec[np.fft.rfftfreq(frames, 1 / rate) > 5000] = 0
    noise = np.fft.irfft(spec, n=frames, axis=0)
    noise /= np.abs(noise).max()
    left = 0.30 * np.sin(2 * np.pi * (150 * t + 80 * t * t)) + 0.15 * noise[:, 0]
    right = 0.30 * np.sin(2 * np.pi * (420 * t + 45 * t * t)) + 0.15 * noise[:, 1]
    return np.round(np.stack([left, right], axis=1) * 32767).astype(np.int16)


def write_wav(path, rate, pcm):
    with wave.open(str(path), "wb") as w:
        w.setnchannels(2)
        w.setsampwidth(2)
        w.setframerate(rate)
        w.writeframes(pcm.tobytes())


def decode(path, rate):
    raw = subprocess.check_output(["ffmpeg", "-v", "error", "-i", str(path), "-f", "s16le",
                                   "-ac", "2", "-ar", str(rate), "-"])
    return np.frombuffer(raw, dtype=np.int16).reshape(-1, 2)


def encode(fmt, src_wav, flac_src, out):
    if fmt == "flac":
        run("ffmpeg", "-v", "error", "-y", "-i", src_wav, "-c:a", "flac", out)
    elif fmt == "mp3":
        # ffmpeg's mp3 muxer writes a Xing/LAME tag with encoder delay and padding.
        run("ffmpeg", "-v", "error", "-y", "-i", src_wav, "-c:a", "libmp3lame", "-b:a", "192k", out)
    elif fmt == "m4a-ffmpeg":
        # FFmpeg's native AAC: gapless info in an edit list (elst), no iTunSMPB.
        run("ffmpeg", "-v", "error", "-y", "-i", src_wav, "-c:a", "aac", "-b:a", "192k",
            "-movflags", "+faststart", out)
    elif fmt == "m4a-apple":
        # Apple's encoder (as iTunes/Music): gapless info only in the iTunSMPB tag.
        run("afconvert", "-f", "m4af", "-d", "aac", "-b", "192000", src_wav, out)
    elif fmt == "vorbis":
        run("oggenc", "-Q", "-q", "5", "-o", out, src_wav)
    elif fmt == "opus":
        run("ffmpeg", "-v", "error", "-y", "-i", src_wav, "-c:a", "libopus", "-b:a", "128k", out)
    elif fmt == "opus-nd":
        # A streaming server's Opus transcoding command, piped to stdout.
        with open(out, "wb") as f:
            run("ffmpeg", "-i", flac_src, "-ss", "0", "-map", "0:a:0", "-v", "0", "-c:a", "libopus",
                "-b:a", "128k", "-vbr", "on", "-f", "opus", "-", stdout=f)
    else:
        raise ValueError(fmt)


# format id -> (source rate, file extension)
FORMATS = {
    "flac": (44100, "flac"),
    "mp3": (44100, "mp3"),
    "m4a-ffmpeg": (44100, "m4a"),
    "m4a-apple": (44100, "m4a"),
    "vorbis": (44100, "ogg"),
    "opus": (48000, "opus"),
    "opus-nd": (44100, "opus"),
}


def main():
    out = Path(sys.argv[1]).resolve()
    media, ref, src = out / "media", out / "ref", out / "src"
    for d in (media, ref, src):
        d.mkdir(parents=True, exist_ok=True)
    sources = {}
    for rate, lengths in LENGTHS.items():
        pcm = signal(rate, sum(lengths))
        np.save(src / f"signal-{rate}.npy", pcm)
        cuts = np.cumsum([0] + lengths)
        paths = []
        for i in range(3):
            p = src / f"src-{rate}-{i + 1}.wav"
            write_wav(p, rate, pcm[cuts[i]:cuts[i + 1]])
            paths.append(p)
        sources[rate] = paths

    flac44 = []
    manifest = {"seed": SEED, "lengths": {str(k): v for k, v in LENGTHS.items()}, "formats": []}
    for fmt, (rate, ext) in FORMATS.items():
        if fmt == "m4a-apple" and not shutil.which("afconvert"):
            print("skip m4a-apple: no afconvert")
            continue
        entry = {"id": fmt, "source_rate": rate, "tracks": []}
        for i, src_wav in enumerate(sources[rate]):
            name = f"{fmt}-{i + 1}.{ext}"
            target = media / name
            flac_src = media / f"flac-{i + 1}.flac"
            encode(fmt, src_wav, flac_src, target)
            dec_rate = 48000 if fmt.startswith("opus") else rate
            pcm = decode(target, dec_rate)
            (ref / f"{fmt}-{i + 1}.s16").write_bytes(pcm.tobytes())
            entry["decode_rate"] = dec_rate
            entry["tracks"].append({
                "file": name,
                "bytes": target.stat().st_size,
                "source_frames": LENGTHS[rate][i],
                "ffmpeg_decoded_frames": int(pcm.shape[0]),
            })
        exact = all(t["source_frames"] == t["ffmpeg_decoded_frames"] for t in entry["tracks"])
        entry["ffmpeg_reference_exact"] = exact
        manifest["formats"].append(entry)
        print(fmt, [(t["source_frames"], t["ffmpeg_decoded_frames"]) for t in entry["tracks"]],
              "exact" if exact else "NOT exact (resampled or encoder-limited)")
    (out / "manifest.json").write_text(json.dumps(manifest, indent=1))


if __name__ == "__main__":
    main()
