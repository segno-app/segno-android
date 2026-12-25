#!/usr/bin/env python3
"""WS-2 subset. Run with Python + numpy + Pillow and ffmpeg on PATH.

Imports ADR-001's signal and encoding functions unchanged. Only two 44.1 kHz
tracks are retained; the full three-track signal is generated before slicing so
these are exactly the first two ADR-001 source tracks.
"""
import importlib.util
import json
import tempfile
from pathlib import Path

import numpy as np
from PIL import Image

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location(
    "adr001", Path(__file__).resolve().parent / "make_fixtures.py")
adr = importlib.util.module_from_spec(spec)
spec.loader.exec_module(adr)
OUT = ROOT / "core/src/testFixtures/resources/synthetic-library"
OUT.mkdir(parents=True, exist_ok=True)
manifest = {"seed": adr.SEED, "sampleRate": 44100, "tracks": []}
pcm = adr.signal(44100, sum(adr.LENGTHS[44100]))
with tempfile.TemporaryDirectory() as tmp:
    offset = 0
    for i, frames in enumerate(adr.LENGTHS[44100][:2], 1):
        wav = Path(tmp) / "source.wav"
        adr.write_wav(wav, 44100, pcm[offset:offset + frames])
        flac = OUT / f"track-{i}.flac"
        opus = OUT / f"track-{i}.opus"
        adr.encode("flac", wav, flac, flac)
        adr.encode("opus-nd", wav, flac, opus)
        decoded = adr.decode(flac, 44100)
        assert np.array_equal(decoded, pcm[offset:offset + frames])
        manifest["tracks"].append({"id": f"track-{i}", "sourceFrames": frames,
                                   "flacBytes": flac.stat().st_size,
                                   "opusBytes": opus.stat().st_size})
        offset += frames
for album in (1, 2):
    image = Image.new("RGB", (472, 472))
    image.putdata([((x * album) % 256, (y + album * 40) % 256,
                    ((x // 32 + y // 32) % 2) * 140 + 40)
                   for y in range(472) for x in range(472)])
    image.save(OUT / f"cover-{album}.jpg", quality=75, subsampling=2)
(OUT / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
print(json.dumps(manifest, indent=2))
