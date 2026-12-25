# Segno for Android — Requirements

Reference implementation: the macOS client. "macOS parity" below means *same product semantics*, not same UI.

## 1. Product identity (non-negotiable)

| ID | Requirement | Acceptance |
|---|---|---|
| ID-1 | **Artwork-derived accent colour, served by Segno.** Segno computes the accent palette of every cover (`api-v1.md` §6.7). The app paints Segno's palette (`raw`, `text`, `fill`, `onAccent`, wash, backdrop; see `docs/design-language.md` §3) and computes nothing itself. Without a cover, or when Segno lists no palette, the accent is the brand fallback (`accents.fallback`, built-in `AccentPalette.brand`). Not AndroidX Palette, not Material You. | Unit tests: palette parsing, the role mapping and the fallback (`SegnoAccent`, `AccentResolver`). Design review on the emulator. |
| ID-2 | **Gapless playback**, sample-exact for FLAC and Opus (originals, Segno's Opus transcodes and cached files, including transitions between a cached and a streamed track). AAC, MP3 and Ogg Vorbis play (platform decoders); gapless is best effort for them. The engine is ExoPlayer with the app's trimming (ADR-001). | The macOS client's gapless check, ported: synthetic odd-sample-count FLAC and Opus tracks render with exactly the encoded sample count and no shifted/missing audio at any transition; AAC, MP3 and Vorbis play to the end with their track changes. |
| ID-3 | **Artwork-first, dark design.** Large cover art leads Home, Album and Now Playing; accent drives artist links, progress, play buttons, selection; a blurred, desaturated artwork backdrop with accent glow; the accent cross-fades between albums. | Design review against macOS screenshots; screenshot set captured from the emulator. |
| ID-4 | **Sleek and snappy.** Professional, restrained motion (shared-element cover transitions, accent cross-fades, sheet and mini-player physics); nothing gratuitous. Every interaction responds within one frame; no blocking spinners where cached data exists. | Macrobenchmark: cold start, Home to Album, Album to Now Playing; no janky frames in scroll and transition traces on the emulator. Review of screen recordings. |
| ID-5 | **Native Android citizen, still recognisably Segno.** Adaptive and monochrome (themed) launcher icon derived from the Segno icon, splash screen, media notification, predictive back, system share sheet where relevant. | Icon renders correctly in all launcher shapes and themed-icon mode; it is recognisably the app. |

## 2. Carried over from macOS

- One Segno server and account, signed in on the sign-in screen (address, user name, password; `design/spec.md`
  §12), with a re-login sheet when Segno refuses the token and Sign out in Settings. The stored sign-in is
  Keystore-encrypted, never logged.
- Home (`design/spec.md` §6): Recently Played (the lead cover and a wall of albums, in Segno's order), New in Library, Best
  New, Playlists, and the DJs and Queues buttons. Album resume points (BP-CONN-22/28) continue an
  album from the album page and its menu.
- Album-first browsing: albums, artists with chronological discography, multi-disc albums, Various Artists as compilation,
  correct per-track artist credits.
- Search (artists, albums, songs). Album ratings (tracks are not rated).
- Original-format streaming, seeking, plays counted on Segno (`POST /plays`, ADR-015 §8).
- ReplayGain is always on (no setting), with automatic album/track selection as on the Mac.
- Queues: one live queue shared with the Mac and the web, see §2a.
- No analytics, ads or tracking. Talks only to the configured server.

## 2a. Queues: Segno Connect (ADR-017)

- **One live queue.** The app always shows the account's live queue from Segno, live: the list, the current song and
  position, play/pause, the playing device and ratings. Every control (play, pause, next, previous, seek, tapping a
  track, playing an album, playlist, artist or DJ, editing, Clear, shuffle, repeat) acts on that queue, and the device
  that plays it follows. Controls never move playback.
- **Where Play goes:** Segno decides (where the music last was, else this phone). A Play or start from the car always
  plays on the phone.
- **Play on.** The output chip is always tappable (neutral). While this phone plays it shows the playing file's format
  (and a cloud while it streams); while another device plays it shows that device's kind icon and name. Its sheet "Play
  on" lists the players, this phone always, with a check on the current one. A tap moves playback there; the chip spins
  until Segno confirms, a failure is a short toast. While another device plays, the mini player shows that device's
  icon and name; lost contact shows "<device> · last seen". Transport, seek and queue controls stay active.
- **While another device plays** the phone plays nothing and shows no media notification, lock-screen player or resume
  card; media keys and system controls on the phone do nothing (a headset or Bluetooth Play plays here).
- **Queue sheet:** the live queue with album blocks and disc headers, editable (reorder,
  remove, play next, append), a DJ queue too (Shuffle and Repeat stay off there); Save as playlist.
- **Queues list** (opened from Home; the car's Queues tab lists the same queues): earlier queues with their cover strip,
  title and "Playing on X"; a pick makes that queue live. The phone list's last row starts a New queue; the car's has no
  such row.
- **DJs:** started, skipped (Skip album) and disliked from any device; Segno picks and refills. Every DJ keeps its place:
  choosing one continues it where it was (Segno's, BP-CONN-34). What happens at the end of a queue is Segno's setting.
- **Offline** (Segno cannot be reached): the phone plays its last own queue from its music, plain (no stars, DJs, queue
  selector, shuffle or repeat; Home has no Continue Listening shelf, online or off); plays are sent later. Back online, the playing music becomes the live queue without a
  restart.
- The app keeps the live connection only while it is in front, playing, or paused here inside Segno's resume window while
  the playback service keeps the paused queue (in the background at most until deep sleep), so Play from another device
  still reaches it; otherwise in the background it sleeps and catches up when it comes back.

## 3. New because it is mobile

- Background playback as a Media3 `MediaSessionService`: notification controls, lock screen, Bluetooth/headset buttons,
  audio focus (duck/pause on calls), pause on headphone unplug ("becoming noisy").
- Survives screen off, process death (queue and position restore), flaky networks (retry, clear error states, no crash on
  server loss).
- Mini player bar on every screen; swipe up to full Now Playing; queue as a sheet.
- Edge-to-edge layout, predictive back gesture. Plain labels on buttons stay; no TalkBack-only UI, 200 % font tuning or
  reduced-motion variants.
- Artwork disk cache keyed **without** credentials (the macOS memory-only rule exists because cached URLs carried
  credentials; mobile needs persistence to save data).
- **Stream quality by network:** Wi-Fi/unmetered gives the original file; cellular/metered gives Segno's Opus transcode at
  128 kbit/s when the server offers it (`features.transcode`), except that a lossy original of at most 320 kbit/s is
  always the original (no second lossy encode). A track keeps the format it started in; the switch applies from the
  next track. A cached original plays on any network; a cached Opus copy plays unless the phone is on Wi-Fi with the
  server reachable, when the original streams instead (ADR-015 §2).
- **Track cache:** one cache, keyed by song ID (never by a credential-bearing URL), whose files stay until their
  keep-until time or until space is needed.
  - **Playback window:** the previous, current and next N queue tracks (N from 2 to 10, default 4, set in Settings) are
    downloaded ahead of playback. They stay in the cache like any played music; leaving the window deletes nothing.
    The queue menu's "Cache queue ahead" fetches every missing track of the queue on any network, mobile data
    included, without asking.
  - **Offline library:** albums and playlists set to "Prefer offline" are kept. Music storage (Settings) sets how
    long played music stays (a preset, or three lifetimes: heard once, heard again, prefer offline) and how much space to
    keep free. The app removes music only to keep that space free, shows a plain message when it did, and removes
    "Prefer offline" music last. Playback reads the offline library first.
- **Prefetch while offline:** prefetch downloads in the rolling window never give up while offline. A failed download stays
  pending and retries on the same schedule as playback recovery (exponential backoff capped at about 30 s, immediate retry
  on a network-change callback) until it succeeds or the track leaves the window. Only a server `NotFound` marks a track
  unavailable. Pending downloads are retried in queue order.
- **Offline behaviour:** playback continues from cache. When the next track is not cached and the server is unreachable,
  the app pauses at the track boundary and shows a "waiting for connection" banner (one neutral line that opens on tap). It
  retries on a timer (backoff capped at about 30 s) for 10 minutes, then sleeps; Play, Retry or a network change probes
  again at once. It resumes automatically when the server answers.
- **Android Auto:** browsable library (tabs Home shelves, DJs, Playlists, Queues), queue, and playback via Media3
  `MediaLibraryService`; artwork accent is not shown there (Auto controls theming).

## 3a. Settings policy

No user settings beyond what macOS has (plus the account card with Sign out) plus what mobile strictly needs: "Songs
cached ahead" (Playback), Music storage (a preset or three lifetimes, Keep free space), and an "Offline" group with
"Only complete albums", off by default.

## 3b. Switching Tailscale

When Tailscale is installed, Settings has "Switch Tailscale on" (group "Connection"), off by default. With it on, the app
turns the tunnel on when the server does not answer without it, and off again when it is no longer needed; a tunnel the
user started is never touched. The app asks the server without the sign-in (`GET /health`) before it decides.

## 4. Explicitly out of scope

Downloading the whole library (only albums and playlists set to "Prefer offline" are kept; see Track cache), Wear OS,
Chromecast, light theme, lyrics, podcasts/audiobooks, multiple servers, Play Store/F-Droid publishing.

## 5. Non-functional

- Kotlin, Jetpack Compose, Media3 session/library service, coroutines/Flow. **minSdk 36 (Android 16), targetSdk 36.** Phone
  first; every orientation and width works: rotation is allowed, Home sizes itself from the width (the Mac's
  `HomeLayout`), grids and pages never stretch (adaptive columns; list pages keep a centred column of at most 720 dp),
  Now Playing has a landscape layout, and wide album, artist and playlist pages follow `docs/wide-layouts.md`. Tablets are checked on
  the emulator only.
- Distribution: a signed APK in the releases on GitHub (`docs/releasing.md`), no store.
- Cold start to Home with cached data < 1.5 s on a mid-range device; scrolling a 2 000-album grid without jank.
- Apache-2.0, same as macOS. Bundled-library licences shipped in-app.
- No credentials, server URLs or personal library data in the repo; test
  against a synthetic library only.

## 6. Product decisions

1. Minimum Android version: 16.
2. Offline: a rolling cache of tracks ahead plus "Cache queue ahead"; timed retries for 10 minutes, then on Play, Retry or a network change.
3. Mobile data: Opus 128 transcode; Wi-Fi: original.
4. Android Auto: yes.
5. Form factor: phone first.
6. Distribution: GitHub releases, no store.
7. Queue handoff with the Mac: yes, as Segno Connect (§2a).
8. Audio engine: decided by measurement (ADR-001).
