# ADR-015: Segno playback and media

Status: accepted, built.

Contract: `api-v1.md` §2.1, §2.3, §2.8, §3.6, §4.4, §4.5 (Song `file.contentHash`, `replayGain`, Cover), §6.1–6.5, §9.
Builds on ADR-014 (`idx_songs.contentHash`).

## Context

- Segno gives clients what a generic server API cannot: `offsetMs` in ms (§6.1), exact stream metadata (§6.2), `Range` on
  complete transcodes (§6.3), downloads that are always complete and exact with a strong `ETag` (§6.4), and `features` in
  `GET /server` (§3.6).
- The Mac app streams `format=original` with the token in a header and has a `PlaysOutbox`. It has no track cache, so the
  cache rules below have no Swift reference; §6.2 ("clients key cached media by `(songId, contentHash)`") and §6.4 are the
  reference.
- Segno's stream handler passes an Opus original through only when `offsetMs` is 0. A file that changed since the last
  scan answers `503 unavailable` with `Retry-After` and is rescanned.

## Decision

### 1. Requests and the token (§2.1, §6.1, §6.4)

- **URLs carry no credential.** `SegnoClient` builds two credential-free URLs:
  - `streamUrl(songId, format, offsetMs)` = `/api/v1/songs/{id}/stream?format=original` or
    `?format=opus&maxBitrate=128000[&offsetMs=]`;
  - `downloadUrl(songId, format)` = `/api/v1/songs/{id}/download?…` (no `offsetMs`).
  - The song id is a path segment (encoded).
- **The token goes only in a header.** `SegnoClient.mediaHeaders()` returns `Authorization: Bearer …` and the client
  identification headers.
  - **Streams:** `TrackByteSource` builds its `OkHttpDataSource` at each open with
    `setDefaultRequestProperties(session.segno.mediaHeaders())`, read from the session current at that open. Default
    properties do not go into the `DataSpec`, so Exo errors, the load event's `DataSpec` and `PrivateMedia3Logger` never
    see the header.
  - **Downloads** (`Prefetcher`, kept sets): the same headers are added to the OkHttp request.
  - The shared client keeps `RedirectGuard`: same host only, never https to http. OkHttp also drops `Authorization` when a
    redirect changes the host, the scheme or the port.
- **What never holds the token or a server URL:**
  - `MediaItem` (the URI stays `segno://occurrence/<id>`), session and Auto metadata (`MetadataGuard`), cache keys and file
    names;
  - `TrackSource`, `QueueEntry`, `LocalQueueCopy`, logs and `BatteryLog`.
  - `TrackByteSource.getUri()` stays null.
- `MediaRequests` (URL plus headers for a `TrackSource.Remote`) is set by `SegnoApp` from the current session.
  `OfflineLibrary` takes the same `MediaRequests` for its downloads.

### 2. Format and offsets (§6.1–6.3)

- **Format rule** (`StreamFormat.RAW` / `OPUS_128`, `CacheFormatPolicy.fetchFormat`): a lossy original of at most
  320 kbit/s is always `original`, on any network (no second lossy encode). Anything above 320 kbit/s, any clearly
  lossless file (by suffix) and an unknown bitrate get `original` on an unmetered network and `opus`,
  `maxBitrate=128000` on a metered one. A track keeps the format it started in.
  - **What plays** (`CachedSourceResolver`, `CacheFormatPolicy.play`): a cached original plays on any network. A cached
    Opus copy plays, except on unmetered Wi-Fi with the server reachable: then the original streams instead.
- **Feature gate (§2.6):** Opus is asked for only when `features.transcode` is listed and `transcode.formats` contains
  `opus`. Otherwise the app streams and keeps `original`. There is no fallback request: a `404` on `format=opus` from a
  server that lists `transcode` is a plain failure.
  - Every other feature (`covers`, `downloads`, `waveforms`, `plays`, `queues`, `autodj`, …) Segno always lists, so the app
    reads it as the version it was built for and does not check it. Only `transcode`, `accents` and `covers.sizes` depend
    on the server's installed tools.
  - **Downloads** (`/download`: the prefetch window and kept sets), covers and waveforms are asked for only while the
    session's features are known (below). Until then nothing is requested and kept sets wait (a `404` would wrongly mark
    each song "not on the server").
  - **A restored session knows its features.** `Session.server` is null from a restore until `GET /server` answers, and a
    cold-start resume can open its stream inside that window. So the saved session keeps the last verified answer's
    `features`, `transcode.formats`, `covers.sizes`, `covers.version` and `limits.waveformBatch` (no secret), and a
    restored session offers them as its known features until the verification replaces them. Stale features cost one
    plain failure at most.
- **`offsetMs`:**
  - A load at a position in an uncached Opus stream (a cold-start resume, a reconnect, a seek past the buffer) asks
    `offsetMs` = that position in ms.
    - The end cap stays sample-exact: Segno ends an offset stream at `ceil(sampleCount * 48000 / sampleRate) -
      offsetMs * 48` frames, and the engine adds `offsetMs * 48` (`ExoAudioEngine`). So the gapless hand-over to the next
      track is the same with and without an offset.
    - A position in the first second still starts from 0: a stream from 0 is cached by the server and can seek, an offset
      stream cannot.
    - Segno's offset stream starts at the exact audible ms, while a local seek in a whole Opus file lands in granule time,
      one pre-skip (6.5 ms) earlier. The 6.5 ms between the two is inaudible and accepted.
  - Support is `features.transcode`; there is no capability query.
  - `TranscodeSeek`'s plan: local seek in the buffer, else reopen with an offset, debounced.
  - Originals and complete transcodes (`Segno-Transcode-State: complete`) seek with `Range`, as Exo does.
  - An offset stream is `no-store` on the server and never goes into the cache (cache downloads never carry an offset).
- **Partial transcodes (§6.3):** a `Range` other than `bytes=0-` on a transcode still being produced answers `503` with
  `Retry-After`. Any stream open that gets a `503` with `Retry-After` waits that long (capped at 10 s) and tries again,
  inside Exo's existing retry policy for the occurrence. This covers the reopen after an error mid-stream, the first open
  while every transcode slot is busy, and the `503` a changed file gets (rescan).
- **Downloads are exact (§6.4):**
  - A `202 preparing` (an Opus copy the server is still preparing) is a retry at `Retry-After`, through `Prefetcher`'s
    retry map.
  - `200`/`206` always have `Content-Length` and a strong `ETag`, so space is reserved up front for both kinds. An
    interrupted download resumes with `Range` + `If-Range: <ETag>`.
  - **What arrived is what Segno says.** `Segno-Transcode-State: original` means the bytes are the original, also on an Opus
    request (§6.1: an Opus original at or below the bitrate is sent as it is, with the original's `ETag`). Such a copy is
    stored as `RAW` and verified like any original (§3). Any other state on an Opus request is an `OPUS_128` copy.
    `ArrivalDetector`'s guess from the suffix, bit rate and magic bytes is used only for adopting `cache_legacy` files,
    which have no headers.
  - **Errors are HTTP statuses** (`application/problem+json`, §2.3); a `202` is checked before "successful".
- There is no download size preview (`POST /batch/download-sizes`): "Make room?" uses estimates. Fine for one person.

### 3. Track cache keys and `contentHash` (§4.4, §6.2, §6.4)

- **Key:** `cache_tracks.songId` is the Segno song id. The file name is `songFileBase(songId)` + `.orig`/`.opus`
  (credential-free, one copy per song).
- **`cache_tracks.contentHash`** (TEXT, nullable) is the song's `file.contentHash` that the copy is of.
  - **Original:** the download's `ETag` (`"<contentHash>"`). The SHA-256 is computed while the bytes are written. A download
    that was resumed from a partial file (also after a process death) has no running digest, so its file is hashed once,
    whole, before the commit. A mismatch with the `ETag` discards the file, and the next prefetch tries again (§6.4: "A
    completed download is verified by the client").
  - **Opus copy:** the index's `idx_songs.contentHash`, read when the download starts. A transcode `ETag` is a transcode
    key, so it cannot be checked.
  - **No hash in the index, no copy.** A song without an index row or without a hash there is not downloaded (checked
    before the request) and streams instead. Otherwise its copy would be committed without a hash, evicted by the next
    reconcile and downloaded again.
  - **Commit check:** at commit (IO, one indexed row read) the copy's hash is compared with the index's current one. A
    different hash discards the copy. This closes the race where the feed replaces a file during a download.

### 4. Reconcile: replaced, hidden and removed songs, kept sets, the local queue (§4.4)

One `CacheReconcile` in `:core` (pure, JVM-tested). It runs on IO after each `LibrarySync` run that applied pages, and once
when a `TrackCache` opens. It runs only when the index is `complete` (`idx_sync_state.complete`): during a later snapshot
the old rows stay until the sweep (ADR-014 §2), so an anti-join never sees a half index.

- **Replaced file:** a `cache_tracks` row whose `contentHash` differs from a non-null `idx_songs.contentHash` is evicted
  (file and row). An index row without a hash evicts nothing.
- **Hidden or removed song:** a `cache_tracks` row with no `idx_songs` row is evicted.
- **Rows without a hash:** files adopted from `cache_legacy` after a database recreate are hashed once on adoption (an
  original) and checked against the index. An adopted Opus copy gets no hash, so it is evicted and downloads again (it may
  be the doomed copy of a replaced file). Any other row without a hash is evicted.
- **The playing file:** eviction goes through `TrackCache.removeTrack`. A file the player holds leaves when the player
  releases it, so the occurrence that is playing finishes. After that the song has no file, so the next play streams; a
  hidden song then gets `404` and is skipped. Offline it behaves like any song that is not on the phone. Playback never
  uses a stale or hidden file.
- **Kept sets.** For `album/` and `playlist/` sets the index is the membership: the album's `idx_songs`, or the playlist's
  `idx_playlist_songs JOIN idx_songs`; `track/` is its one song.
  - Each reconcile rewrites `KeptItem.tracks` (and `coverArt`) from the index, only for sets whose tracks (ids, format or
    metadata) or cover changed. A replaced file downloads by the current format rules.
  - Members that are no longer in the index lose their `cache_pending` row (and their file, above).
  - New or shown-again members become pending and download under the set's rules (Wi-Fi, transfers allowed).
  - A replaced member becomes pending again after its eviction.
  - A set whose album or playlist is gone from the index keeps its `cache_sets` row, which has no members and stays
    invisible: the kept views read through the index (ADR-014 §4). If the album comes back with the same id (§4.4, within
    30 days, or a hidden-then-shown album), the next reconcile makes it pending again.
- **Local queue filter.** Where `LocalQueueCopy` becomes the player's queue (restore, system playback resumption, the car's
  resume):
  - entries whose song is not in a complete index are left out, and the current index and position follow the entry they
    pointed at (the next remaining one if it went);
  - the saved copy is never rewritten by the filter, so a wrong or empty index cannot erase the user's queue;
  - an incomplete index filters nothing;
  - songs that disappear from the live queue during a session are not removed (the stream `404` skips them);
  - server queues are Segno's (ADR-017).

### 5. Existing data

Each account's data lives under its account key `(server.id, user.id)`; a folder under any other key is never
opened or migrated. A verified sign-in as another account deletes the
other accounts' folders.

### 6. Covers (§6.5)

- Covers are `GET /covers/{coverId}?size=` keyed by `coverId`, in the durable cover store
  (`music/<key>/covers/`, `<sha1("cover:<coverId>")>-<size>[-v<8 hex>]`, the tag from `covers.version` so a new renderer's
  copy replaces the old) and the picture cache (`cacheDir/artwork`, 256 MiB, used only while the account has no store),
  both credential-free. The durable store has no cap and never evicts; it counts against Keep free space.
- **Immutable:** a `coverId` names one image for good, and a new image is a new id in the feed. So there is no
  revalidation, and a pull-to-refresh does not refetch covers.
- **Renditions from `GET /server` `covers.sizes`.** The size classes are those of ADR-010 (192, 472, 1440). The request asks
  for the smallest server size that is at least the wanted one, else the largest offered, else `size=original` when
  `sizes` is empty; that original is stored once (`CoverStore.ORIGINAL`, `…-original`) and answers every size.
  `CoverGuard.fit` shrinks oversized bytes. While the session's features are unknown, covers show the placeholder.
- **Kept and played covers follow the index:** kept sets' cover ids come from the reconcile (§4), and played-album marks are
  cover ids (`QueueEntry.coverArtId` = the song's `cover.id`). Copies of a `coverId` that nothing names any more are not
  collected (rare, a few hundred KB each; the account wipe removes them), except Segno's generated playlist pictures
  (`pg_*` ids), which are pruned once no playlist names them.
- **`ArtworkContentProvider`:** `content://…/art/<coverId>?size=&account=&k=` with its HMAC; local copies first, then the
  fetcher with the header; then the placeholder. No `/api/v1` URL reaches `MediaMetadata.artworkUri` or the Auto tree;
  `MetadataGuard` drops web URIs.

### 7. ReplayGain (§4.5)

- `SegnoMapping.song` maps Segno's `replayGain {trackGainDb, trackPeak, albumGainDb, albumPeak}` into
  `ReplayGainMetadata` (lenient: a member that is null or not finite is absent).
- `ReplayGainPolicy` (album or track by queue neighbours, peak limit, the fallback when no gain) is playback policy, not
  derived data.
- Queue entries and cache `TrackMeta` keep the gain they were built with. A gain Segno computes later applies when the
  song is next queued.

### 8. Plays outbox (§9)

- **What counts as a play** is Segno Connect §2.13 (`PlayTracker`): once per song start, when the forward progress while
  playing reaches half the song or 4 minutes, whichever comes first; a song of 30 s or less once 90 % of it was heard; a
  seek adds nothing. One play per occurrence. The play id is a UUID made when the play is counted and kept through every retry (§2.8:
  idempotent per `(deviceId, playId)`), so a completion delivered twice is one entry.
- **Entry:** `{playId, accountKey, songId, clientPlayedAt (wall ms when the threshold was reached), playedMs, startedAt, queueId?}`.
- **Storage:** one JSON file (`files/plays.json`), atomic replace with `fsync`; a file that is no JSON reads as empty, an
  entry that cannot be read costs only itself, an I/O error throws and is retried. Limits: 14 days, 500 entries, oldest
  dropped first (§9.2). It survives process death and offline.
- **Sending:**
  - `POST /plays` with `clientNow` and up to `limits.playsPerUpload` plays (100 when unknown), oldest first.
  - When: batch window and boundary flushes (deferred while the screen is off and playing), on network back, and at
    sign-out (`flushForSignOut`, bounded). The boundary is the queue save's `onSaved`, so batched plays leave at track
    change, pause, stop and exit.
  - A `200` removes every play in the batch, accepted, duplicate or `rejected` (`unknown_song`, `too_old`, `invalid` cannot
    succeed later).
  - A failure keeps the batch with the same ids: network, `5xx`, `429`, `401` (the session reports its token refused).
    `413` retries at once with half the batch. A `4xx` other than `401` and `429` (`400`, `404`, `422`, and `413` for a
    single play), or an answer that does not decode, counts as a refusal of that batch. The batch is retried on the next
    flush, and dropped after three refusals of the same batch (`PlaysPolicy.MAX_REFUSALS`), so one bad play cannot
    block the plays behind it.
  - **Plays Segno already saw are not uploaded:** while this phone holds the lease and its writes get through, plays
    are Segno's own (§2.13) and skip the outbox. Only plays made offline, or while the writes fail, are recorded.
  - Because the upload is idempotent, a removal that fails after a `200` just sends the batch again (`duplicates`).
  - One request in flight; a flush asked meanwhile runs once more afterwards.
  - After a `200` with `accepted > 0`, the app asks the library sync for a run, so Recently Played follows.
- **Until `GET /server` answered** in this run (an unverified restore) plays are recorded and wait.
- There is no now-playing request: the lease tells other devices what plays (§9.4).

### 9. Reachability, errors, the car (§3.6, §2.3)

- **Probes use Segno:** `Reachability`'s probe and `ConnectionProbe` call `GET /health` (no auth, one success = reachable,
  §3.6). So does the car's check before a voice resume. A success is the decoded answer (`SegnoClient.health()`), not any
  `200`: a captive portal's page is not the server. `/health` has no auth, so a revoked token shows on the stream itself.
- **A Segno `401`** on a stream, a download, a cover or the plays upload goes to `SessionRepository.segnoUnauthorized`
  (token refused, `docs/development.md`).
- **Car dead zone.** A connected car browser counts as attended in `SegnoApp`'s reachability `attended` combine.
  - `SegnoApp.carBrowsing` (`CarBrowsing`) is true for a sliding 5-minute window after the last library request of a
    trusted car host (`AutoLibraryCallback`); every such request renews it. Android Auto's legacy browser bridge never
    reports a disconnect, so no disconnect ends it.
  - `onGetLibraryRoot` also calls `reachability.refresh`.
  - The car is connected only while driving, and the phone usually charges, so the rule "check only while visible or
    playing" gains "or a car is browsing".
  - With this, a dead zone turns the link unreachable within the failure count, and `CarFallback.browsePhone` switches the
    car to the phone's music.
- **Car search:**
  - a Segno `401` from `/search` ends the session as above, instead of being swallowed;
  - a tapped search result whose song is not in the index yet plays from the kept `/search` answer (the stream needs no
    index row), and the app asks for a sync.
- The player's album rating reads the index (`IndexDao.albumRating`), so the stars stay right for queues built from
  search or playlists.

### 10. Device tests and QA-Segno

- **Real-server device tests run against QA-Segno.** They read `segno.qa.url`, `segno.qa.user` and
  `segno.qa.password` at run time through `tools/common/run_instrumentation.py --qa` and receive them as
  instrumentation arguments. The values are never built into an APK, printed or logged, and nothing signs in from the
  build. The tests are `Gp1QaGaplessDeviceTest` and `SessionDeviceTest`'s QA host case. The Connect
  device tests (`ConnectDeviceTestBase` and its subclasses) read the same properties but accept only a loopback test
  Segno, never QA-Segno. The rules for the shared server are in `docs/rules/devices.md`.
- **The fake server serves media.** `FakeSegnoApi` serves `/songs/{id}/stream` and `/download` from synthetic bytes:
  - `original` with `Range`, `ETag: "<contentHash>"` and the `Segno-*` headers;
  - `opus`: complete, or partial on demand (chunked, no `Range`, `503` + `Retry-After` for a `Range`); `202` on the first
    Opus download;
  - `offsetMs`;
  - `POST /plays` with per-play answers;
  - `features` as Segno lists them (tests drop `transcode` to check the original-only path);
  - covers at `covers.sizes`.
- **One account per fake:** each `FakeSegnoApi` instance gets its own `server.id` and `user.id` (random per instance,
  overridable). Each test then has its own account key and `library.db`, and a large-library test never reads an earlier
  test's index.

## Consequences

- The app streams with exact Opus offsets, keeps offline copies verified against `contentHash`, and counts plays on the
  server. The engine and the prefetcher carry no server-specific workarounds.
- A hidden, removed or replaced song never plays from a stale file; kept albums heal themselves when songs come back.
- The cost: one SHA-256 pass per original download (done while the bytes are written), one reconcile query per sync run
  that changed something, and orphaned cover copies that are not collected.

## Alternatives considered

- **Token as a query parameter or a media ticket:** forbidden by §2.1; Auto gets covers through the content provider.
- **An OkHttp interceptor that adds the token for the server origin:** works too, but it puts session state into the shared
  client. Per-open default properties keep the token next to the session that owns it.
- **An Opus-to-original fallback as a safety net:** a client-side fallback that the contract rules out (§2.6); the
  `transcode` feature says what the server can do.
- **Evicting from inside `LibrarySync`'s page transaction:** it would couple the sync engine to the file system and the
  player's leases. A reconcile after the run is simpler and only as late as the next run's end.
- **Checking the index at engine hand-off:** `CachedSourceResolver` must stay memory-only on the main thread; eviction
  makes the hand-off right by itself.
- **A Room table for plays:** the JSON outbox is small and process-death safe.
- **Rewriting the saved local queue when songs disappear:** a wrong snapshot could erase the user's queue.
