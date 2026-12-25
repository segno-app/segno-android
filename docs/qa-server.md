# QA server

Real-server device tests run against **QA-Segno**, the maintainer's own Segno test instance, which serves a synthetic
library (never real music). The `--qa` tests pass only against that instance (`SegnoQaState` holds its queue
ids and resume points); contributors run the fake-server tests. Run the tests with `run_instrumentation.py --qa`; the rules for this
shared state (tests restore the live queue, never create a queue, keep playback short) are in `docs/rules/devices.md`. The
production Segno is read-only for demos and manual checks.

## Local configuration: `~/.segno-dev.properties`

All real hostnames, addresses and credentials live **only** in `~/.segno-dev.properties` on the Mac (and
`~/.segno-release.properties` for release signing). Nothing in the repo contains them: docs use placeholders such as
`<dev-host>`, `<qa-host>` and `<qa-user>`. Scripts and tests read the file at runtime. `python3 tools/common/secret_scan.py`
fails if a tracked file contains any of the values or the fixed patterns.

Expected keys (placeholder values; do not commit real ones):

```properties
# QA-Segno: the real-server device tests (run_instrumentation.py --qa)
segno.qa.url=http://<qa-host>:<port>
segno.qa.user=<qa-user>
segno.qa.password=<qa-password>

# test emulators by role (docs/rules/devices.md)
segno.emu.secondary=local/<serial>

# optional: host running the emulator's adb server, used by scripts/dhu-vm.sh (else SEGNO_ADB_HOST or ADB_SERVER_SOCKET)
segno.adb.host=<host-lan-ip>
# optional: the AVD of the primary emulator (default Segno_Auto_Phone), used by scripts/restart-primary.sh
# segno.emu.primary.avd=<name>
# optional: ssh alias of the dev host, used by scripts/emulator-watchdog.sh (else SEGNO_DEVHOST_SSH)
segno.devhost.ssh=<dev-host-ssh-alias>
# optional: the dev host's start script and AVD names (docs/emulators.md §2). Leave a key out to use the default;
# a value equal to a default would match the docs in the secret scan.
# segno.devhost.startScript=~/<start-script>.sh
# segno.devhost.avd.tertiary=<name>_Tertiary
# segno.devhost.avd.quaternary=<name>_Quaternary
```

The file uses Java `.properties` syntax (`=`, `:` or whitespace separators, `\` line continuations, `\uXXXX`), parsed by
`tools/common/javaprops.py` for the scripts and the secret scan, exactly like Gradle. `SEGNO_PROPERTIES` overrides the file.

`~/.segno-release.properties` holds `storeFile`, `storePassword`, `keyAlias`, `keyPassword` for the release keystore (kept
outside the repo).

## Library contents

| Album(s) | Purpose |
|---|---|
| Gapless FLAC, MP3, AAC, Opus, Vorbis | ID-2 gapless. One continuous 44.1 kHz stereo signal (left: log sweep, right: chord) split into 3 tracks of **441001, 352807, 529213** samples. Manifest: `gapless-manifest.json` in the artist's folder on the server. MP3 = LAME with Xing/LAME header; AAC = ffmpeg `aac` in M4A (edit list in a 1/1000 s movie timescale with the exact end only in the last stts sample, as FFmpeg before 8 muxes it; **no iTunSMPB**; this is the case `Mp4EditScanner` handles); Opus = 128 kbit/s, decodes at **48 kHz** (480002 / 384008 / 576015 samples after resampling); Vorbis = q5. FLAC and Vorbis decode to exactly the counts above. |
| Lumen Drift / Double Feature | Multi-disc (2 x 3 tracks) |
| Various Artists / Synthetic Sampler | Compilation (`compilation=1`, album artist "Various Artists", per-track artists incl. a "feat." credit) |
| Marrow Static / Loudness War, Quiet Harbour / Whisper Room | ReplayGain: loud master with negative gains, quiet master with positive gains (track and album tags) |
| The Sine Wave Society / No Cover Here | No artwork at all (brand fallback accent) |
| 12 filler albums, 6 artists, 2015–2026 | Shelves, chronological discographies |

Covers (generated, 600x600, as `cover.jpg` and embedded in FLAC/MP3/M4A): vivid, pastel, dark, near-monochrome, busy,
typographic, plus teal/amber/green gradients.

## Notes

- The QA server is for the app's own tests. The production Segno stays for demos and manual checks only.
- In the emulator, use the QA host's IP address if its name does not resolve there.
- Opus test expectations must be computed at 48 kHz.
