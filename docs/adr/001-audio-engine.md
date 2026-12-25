# ADR-001: Audio engine for sample-exact gapless playback

Status: accepted.

## Decision

Use **Media3 ExoPlayer** as the app's audio engine, with three additions to meet ID-2 (`docs/requirements.md`):

1. **End-of-track trimming for Ogg Opus/Vorbis and edit-list M4A.** Media3 never applies the final Ogg granule position
   or the end of an MP4 edit list, so it plays the encoder padding (27 to 935 frames) at every transition. The app fixes this
   in app code. A patched copy of Media3's Ogg extractor (`app/src/main/java/io/github/segno_app/android/playback/ogg/`) reports
   the stream's exact decoded length. `Mp4EditScanner` (in `Mp4EditLength.kt`) reads the MP4 boxes the way Media3 consumes them and caps an M4A
   track at its exact length. An `AudioProcessor` (`ItemAudioProcessor`) cuts each queue item at that length.
2. **ReplayGain as a per-queue-item gain `AudioProcessor`**, keyed on the `periodUid` that Media3 passes in
   `AudioProcessor.flush(StreamMetadata)`. The gain switches on exactly the first frame of the next item.
3. **Decoder-quirk guards for Opus and AAC** (see "Why the engines fail where they do").

Sample-exact gapless is required for FLAC and Opus (originals, Segno's Opus transcodes and cached files). AAC, MP3 and
Ogg Vorbis play through the platform decoders; gapless is best effort for them. The app ships no FFmpeg decoder extension.

With these additions every FLAC, Opus, Vorbis and edit-list M4A transition measured exact for every source: local file,
HTTP with Range, HTTP chunked without length, HTTP/1.0 close-delimited, and cached to streamed to cached. There were 0 underruns and one AudioTrack per queue.

**Main reason:** ExoPlayer reaches sample-exact gapless with a small amount of Apache-2.0 app code. It is also the native
engine for what the app needs anyway: `MediaSessionService`/`MediaLibraryService`, Android Auto, audio focus, becoming-noisy
and the file-based track cache. The alternative, libmpv, is not exact either (prebuilt: both M4A kinds on
every source, and MP3 over HTTP without Content-Length). Making it exact means owning a native libmpv/FFmpeg cross-build
with the macOS patch set, a JNI bridge, a custom Media3 `Player` adapter, about 25 MB of native code and GPL licensing.
libmpv stays the fallback if the ExoPlayer additions prove fragile on real devices.

## Measured results

Android 16 / API 36 emulator, Media3 1.11.1, three 2-second tracks cut from one continuous signal. "exact" means no frame
inserted, missing or shifted at either boundary. Numbers are frames inserted at boundary 1 to 2 and 2 to 3. Padding after
the last queue item is played on purpose at the end of the queue and is not a transition.

| Engine | FLAC | MP3 (LAME/Xing) | M4A, FFmpeg AAC (edit list) | M4A, Apple AAC (iTunSMPB) | Ogg Vorbis | Opus |
|---|---|---|---|---|---|---|
| Media3 as shipped (MediaCodec) | exact | every track shifted by 529 frames (start cut, padding at end) | +283/+877 | exact | +27/+109 | +487/+935 |
| **Media3 with the app's trimming** | **exact** | platform decoder: see below | **exact** | **exact** | **exact** | **exact** |
| libmpv 1.0.0 (prebuilt) | exact | exact for local/range; +330/+540 without Content-Length | +283/+877 | +219/+813 | exact | exact |

Notes:
- The trimmed engine was also exact with item 1 read from the cache and items 2 and 3 streamed.
- Seeks land on codec-frame or seek-point boundaries (up to 57 ms late), which is fine for resume and scrubbing. The
  item position after a seek inside an Ogg or edit-list M4A track must come from the first presentation timestamp after
  the flush, not from the requested position, or the next transition is off by the seek error.
- ReplayGain gains of 1.0/0.5/0.25 were measured exactly at every boundary, for all seven formats.
- The end-of-queue padding (165 to 660 frames after the last item) is inaudible and remains.

## Why the engines fail where they do

- **Media3, Ogg:** the readers never use the end-of-stream page's granule position. Opus pre-skip is handled by the
  decoder, but end padding is played. A libopus extension would not change this, because the length never leaves the
  extractor.
- **Media3, M4A with edit list:** the start of the edit list is applied, the end is not. Media3 derives the end padding as
  the stts total minus the edit end. FFmpeg before 8 writes the edit duration in a 1/1000 s movie timescale, rounded down,
  and marks the exact end only by shortening the last stts sample, so up to 1023 frames of encoder padding play at each
  transition. `Mp4EditScanner` caps the track at the exact length. iTunSMPB is handled fully by Media3.
- **Media3 and `c2.android.mp3.decoder`:** Media3 adds LAME's 529-frame decoder delay to the tag's 576, but the Android 16
  platform decoder has no such delay, so every MP3 track is shifted by 529 frames. MP3 therefore stays best effort.
- **Google Play system decoders (updatable `swcodec` module):** `c2.android.aac.decoder` can report a second output format
  a few buffers into a stream, which makes Media3 trim the 1024-frame encoder delay again. `ItemAudioSink` ignores an
  identical re-configuration of the same period. `c2.android.opus.decoder` sometimes drops the 312-frame pre-skip inside
  the first audible packet while keeping its timestamp, so `ItemAudioProcessor` anchors every Opus buffer on its own
  timestamp. Other swcodec versions label Opus output contiguously from the run's first input (early by the samples the
  decoder discarded: pre-skip after a codec start, seek pre-roll after a flush). `OpusCodecAdapter` watches every Opus
  codec run and `OpusOutputClock` (core) decides the labelling from that output. Because the early labels end before the
  last input's timestamp, Media3 applies a gapless successor's stream offset only after its first buffer, and
  `ItemAudioSink` flags that.
- **libmpv 1.0.0 (FFmpeg 8.1):** it lacks the four FFmpeg fixes that the macOS client patches: M4A edit-list end padding, the MP3
  Xing frame count discarded when the size is unknown, the AAC fade-in on the first file's start seek, and iTunSMPB end
  padding.

## The track cache fits the engine

The track cache is the app's own: a Room index plus files in app storage, one cached copy per `songId` (`TrackCache`). Only
the `Prefetcher` writes it. `TrackByteSource` reads a cached file through `FileDataSource` and otherwise streams through
`OkHttpDataSource`; playback never writes the cache. Cached to streamed transitions are just queue items. Waiting at a track boundary while offline maps onto the player's error and retry
handling. libmpv has no data-source hook from Kotlin in the prebuilt AAR, so it would need a file-based cache of its own.

## ReplayGain

ExoPlayer has no built-in ReplayGain. Segno serves `replayGain` per song (`api-v1.md` §4.5). The resolved per-occurrence
linear gain (album or track by queue neighbours, 0 dB pre-amp, `min(G, -20*log10 P)` clipping prevention, -9 dB fallback,
all in the shared resolver) is attached to the `MediaItem` and applied by the per-item processor. It is sample-exact at
boundaries. Off means unity, independent of the player volume.

## Licence implications

- Media3 is Apache-2.0, like the app. The patched Ogg extractor copy is Apache-2.0 and keeps its notice.
- The app ships no FFmpeg extension. An own LGPL build (decoders only, no `--enable-gpl`) would be acceptable as a shared
  `.so` with notices; the GPLv3 community AARs must never ship.
- The libmpv AAR is built with `--enable-gpl --enable-version3`, so the whole binary is effectively GPLv3, and it adds
  about 25 MB of native code per ABI.

## Risks and follow-ups

1. **Patched extractor maintenance:** nine copied Media3 files must be rebased on each Media3 upgrade. Prefer upstreaming
   end trimming to androidx/media. The length should be published when the end-of-stream page header is read, before the
   page's packets are queued, so it cannot race the renderer, and keyed by queue occurrence rather than URI.
2. **MP3 decoder variance:** the 529-frame shift depends on the platform decoder; other devices may ship other delays.
3. **Decoders on hardware:** the measurements are from emulators. Audio offload must stay disabled, because the gain and
   trim processors need PCM.
4. **End-of-queue padding** can be trimmed by the same end-trim processor if it ever needs to be exact.
5. The tests use 2-second tracks. Mono, 24-bit or 96 kHz FLAC, sample-rate changes between tracks, and very long queues
   were not exercised. Audible output after the AudioTrack (for example a gap from AudioTrack re-creation) was not
   captured; the proxies are 0 underruns and one AudioTrack init per queue.
