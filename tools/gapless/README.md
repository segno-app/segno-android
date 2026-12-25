# Gapless acceptance

The instrumented playback classes (`PlaybackDeviceTest`, `PlaybackSeekReplenishDeviceTest`, `PlaybackFormatsDeviceTest`; the default of `run_device.py`) use the on-device fake server (`tools/synthetic-library`) for
FLAC (Range) and Opus (chunked), and cached synthetic files for seek/resume.
It also checks seeks past the decoded duration, preparation failure isolation, the full session
playlist, AUTO transitions and the media notification.

Reference generation uses ffmpeg decodes (ADR-001) and retains
4096-frame first/middle/last windows. Device tests use normalized
cross-correlation to detect shifts, assert exact total frame counts and check
per-item gains of 1.0/0.5, including every signal-bearing boundary frame.
Seek checks first locate the actual start against a reference window (codec
seek points need not equal the requested time), then require an exact remaining
sample count and transition. Binary assets are generated from synthetic
audio only.

```sh
source scripts/lib/env.sh
python3 tools/gapless/generate_references.py  # ffmpeg and oggenc on PATH
./gradlew --no-daemon -Psegno.qaApplicationId=io.github.segno_app.android.ws9b \
  assembleDebug :core:test :app:testDebugUnitTest :app:assembleDebugAndroidTest
python3 tools/gapless/run_device.py
```

The optional application ID isolates tests from other worktrees installing the
normal app on the shared emulator. Without the property, builds retain the
production application ID. The runner uses CLI adb because Gradle's device
runner does not connect to the configured remote ADB server.
Evidence and synthetic PCM are pulled into ignored `build/qa/`.
The runner bounds instrumentation to 480 seconds and individual adb calls to
30 seconds, with a maximum of 960 polling iterations. Its cleanup force-stops only the selected app and test package,
including after failure or timeout, and collapses the notification shade.
To rerun one case, pass the package and `Class#method` after the script name.
The runner targets `$ANDROID_SERIAL` (default `emulator-5556`), instruments through
`io.github.segno_app.android.SegnoTestRunner`, presses Home during cleanup and uninstalls the app and test packages afterwards.
There are two more AAC layouts, `m4ams` (FFmpeg < 8 muxing: edit duration in a 1/1000 s movie timescale, exact end
only in the shortened last stts sample) and `m4aapple` (macOS `afconvert`, iTunSMPB only; regenerating it needs a
Mac). `Gp1QaGaplessDeviceTest` streams QA-Segno's real
Gapless albums: FLAC and Opus are hard gates, AAC and MP3 must play to the end and their boundary shifts are reported
(skipped when the emulator cannot reach QA-Segno). `python3 -I tools/gapless/gapless_metadata.py FILE...` prints only
the gapless metadata of M4A/MP3 files (numbered, never named).

Sample-exact gapless is required only for FLAC and Opus. AAC, MP3 and Vorbis play through the
platform decoders with best-effort gapless.
`PlaybackFormatsDeviceTest#aacMp3AndVorbisPlayToTheEndWithATrackChange` checks that a cached pair of each plays to the
end without an error, with one track change and about the right length. Only FLAC and Opus get reference windows;
the lossy fixtures carry frame counts only. `python3 tools/gapless/generate_references.py mp3` regenerates one format;
omitting arguments regenerates all. `SEGNO_GAPLESS_OUT` selects an evidence directory for repeated runs.

`PlaybackDependencies` is the service composition seam for the active session's
URL-at-open resolver, queue-entry resolver, and scrobble/resume event sinks.
