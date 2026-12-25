# ADR-014: Segno library index

Status: accepted, built.

Contract: `api-v1.md` §2.5–2.8, §4.4–4.5, §5.1–5.7, §6.5, §11.3, §12.3.

## Context

- The app keeps a local library index fed by Segno's change feed, and every library screen reads it. Screens are instant and
  look the same with or without a connection, apart from search and the artist page's server order.
- The Mac app has no feed index (it reads lists from the server), so this design has no Swift reference. The contract's
  §5.1 and §12.3 are the reference.
- There is one database file per account (`no_backup/library/<accountKey>/library.db`, Room, exported schemas in
  `store/schemas/`). The account key is a hash of `(server.id, user.id)`. The phone keeps one
  account's index: a verified sign-in as another account deletes the rest. The file path is the only owner of "which account and server this index belongs to", so no table has an
  account or server column.

## Decision

### 1. Schema

- **Tables**, all named `idx_*`. Each entity table has indexed columns for queries, plus `json` (the whole Segno object
  from the feed, decoded with `ignoreUnknownKeys`). One mapper overlays the user-data columns. The exported schema lists every column; the structure is:
  - `idx_artists`, `idx_albums`, `idx_songs`, `idx_playlists`: id, display and sort fields, `coverId`, `accent` (the §6.7
    object as compact JSON), `epoch`, and for artists, albums and songs the user-data columns `rating`, `starredAt`,
    `playCount`, `lastPlayedAt`. Albums and artists also carry `lastStartedAt` (when the album was last started as an
    album; for an artist, the newest start of its own albums; no screen reads the artist's).
    - Artists also carry `albumCount`.
    - Albums also carry `releaseKey` (`releaseDate` as `yyyymmdd`, a missing month or day as 0), `releaseYear` (the year
      the tiles show: `originalReleaseDate`, else `releaseDate`, else `year`), `credit` (the §4.5 object as compact
      JSON), `segnoReleaseKey` (Segno's opaque hex `releaseKey`, which orders Best New), `songCount` and `durationMs`. Songs carry `albumId`, `disc`, `track` and `contentHash` (`file.contentHash`), which the cache
      reconcile needs to find a stale file under the same id without decoding JSON.
    - `sortKey` and `letter` on albums and artists are Segno's (§4.5, §5.4). `sortKey` is TEXT with SQLite's default
      BINARY collation, so it compares bytewise as the contract requires; index `(sortKey, id)`.
    - `folded` feeds the FTS4 tables (`idx_albums_fts`, `idx_songs_fts`, `idx_artists_fts`), used for offline search only.
  - `idx_album_artists(albumId, artistId, position)` and `idx_song_artists(songId, artistId)`: join tables for the artist
    pages and the offline artist lists.
  - `idx_playlist_songs(playlistId, position, songId)`: the server's `songIds` exactly as the last playlist upsert sent
    them.
  - `idx_artist_albums(artistId, position, albumId, appearsOn, generation)`: the server's discography order from
    `GET /artists/{id}?include=albums`, stored when an artist page is opened online.
  - `idx_resume`: the album resume points (§8).
  - `idx_sync_state` (one row): `cursor`, `phase`, `etag`, `epoch`, `complete` (a snapshot has finished at least once),
    `generation` (last `GET /library`), `sweptEpoch` (the epoch of the last sweep, the car's refresh mark).
- The authoritative cache tables (`cache_*`, `waveforms`) live in the same file.
- **No letters table.** A row's `letter` comes with its object; counts and offsets per letter are the runs of equal
  `letter` in `sortKey` order (§5.4), computed in Kotlin from the ordered rows, which the offline and "complete only" views need anyway.
- **User data** lives in the four columns of each entity. Readers lay the columns over the decoded JSON, which may be
  older. An entity upsert writes the columns from its own fields. A `userdata` upsert (`album:`, `song:` or `artist:` id)
  updates only the columns. A `userdata` change for an unknown id is ignored. A hidden song's user data comes back with
  its upsert.
- **Display versus completeness.** `songCount` (visible songs only) is for display. Completeness and offline totals count
  index `songs` rows. The two uses are kept apart in one place (the mapper and `OfflineCatalogue`).
- **Migrations** are real migrations with exported schemas, never destructive fallbacks.

### 2. Sync engine

- **Where.** `LibrarySync` lives in `:core` (`io.github.segno_app.core.segno`). It is pure Kotlin, takes a `SegnoClient` and a
  `LibraryStore`, and is tested on the JVM with `BundledSQLiteDriver`.
  - `:app` holds one instance per signed-in `Session` (`LibrarySyncHost`, created and cancelled with the session).
  - It exposes `status: StateFlow` (`Idle`, `Syncing(firstSnapshot)`, `Failed`).
  - Page writes go through `LibraryStore.transact` (errors propagate). The `observe` flows bypass the store's mutex. They
    end when the store closes (sign-out, account change); across a quarantine they reopen on the fresh file.
- **Only a verified session syncs.** `limits.pageSize` and `features` come from `GET /server`, so `LibrarySyncHost`
  accepts triggers only while the session is verified (once `GET /server` has answered). Before that, and offline, the index is read as it is. A different server never reaches the file: a new
  account is a new file.
- **Triggers** (all into the same channel):
  - the session becoming verified;
  - the app coming to the front (`ProcessLifecycleOwner` `ON_START`), once per start;
  - pull-to-refresh;
  - the network coming back;
  - after one of the app's own writes (§6);
  - the push events `library.changed` and `resync`.
  - The `ON_START` trigger lives in `LibrarySyncHost`, not in the engine, and does not depend on the push connection.
    There is no periodic poll: the app does not use §11.3's 5-minute library poll. While push is down, the index catches up
    at the next trigger.
- **Coalescing and concurrency.** Triggers go to a `CONFLATED` channel that one worker coroutine reads, so only one sync
  runs at a time. A trigger that arrives during a run causes exactly one more run. There is no retry loop: a failure sets
  `Failed`, and the next trigger tries again.
- **One run.** It loops `GET /library/changes?cursor=&limit=limits.pageSize` until `hasMore == false`. A request without a
  cursor (first sync, after `410` or `reset`) starts a snapshot. In phase `changes`, the request carries
  `If-None-Match: <etag>`. A `304` ends the run with no write.
- **Apply.** Each page is fetched outside any transaction. Then the page's ops plus the new `cursor`, `phase` and `etag` are
  written in one immediate transaction (§12.3).
  - `upsert` uses Room `@Upsert` (not `INSERT OR REPLACE`, which does not fire the FTS content triggers) and replaces the
    join rows that entity owns.
  - **Each join table has one owner:** `album_artists` belongs to the album upsert, `song_artists` to the song,
    `playlist_songs` to the playlist. A `delete` removes the row and only the join rows it owns. An artist `delete`
    touches neither `album_artists` nor `song_artists` (readers `JOIN artists`), so an artist that comes back still has
    its albums.
  - A `delete` of an unknown id is a no-op. Unknown `op` and `type` values are skipped (§2.6).
  - Process death or cancellation in the middle loses at most the page in flight. The next run starts from the stored
    cursor, which resumes a snapshot too.
- **Snapshots with mark-and-sweep.**
  - **Epoch invariant:** a run that sends no cursor bumps `epoch` in the transaction of its first page; every upsert stamps
    its row with the current epoch. `410` and `reset` only clear the cursor. A death between a `410` and the first page
    therefore needs no extra state, and a `410` answered to a cursor-less request cannot loop (`Failed` until the next
    trigger).
  - After the last snapshot page, the same transaction deletes the entity rows (and their owned join rows) whose `epoch` is
    older, and records the sweep. "The last snapshot page" is the first page with `phase == "changes"` (applied after
    the sweep), or a `snapshot` page with `hasMore == false`. `complete` is set only by a page with
    `phase == "changes"` and `hasMore == false`, because the index is exact only then (§5.1).
  - So a new snapshot never empties the screens. They keep showing the old index, which updates in place, and the rows that
    are gone leave all at once at the end.
- **`410 cursor_expired`:** clear the cursor and start a new snapshot with the old index visible, as §5.1 requires. The same
  holds in the middle of a snapshot, the first one included (then it restarts from zero behind the loading state). A
  snapshot cursor expires only after about 30 days unfinished.
- **`{op: reset}`:** the ops after the `reset` in that page are discarded and the page's cursor is not stored; in that
  transaction the cursor is cleared, and the next request (no cursor) starts a new snapshot as above. Keeping the index
  visible until the sweep, instead of dropping it first, gives the same end state as the contract's "drop the index" and
  no blank screens.
- **Name order and letters (§4.5, §5.4).** The order is the server's, never the app's (BP-LET-01). Album and Artist objects
  carry `sortKey` (opaque) and `letter` (`#` or `A`–`Z`) in the feed, so every upsert writes them and name order is exact
  at every cursor; nothing else is fetched (no `fields=id` lists, no `/letters`).
  - Name order is `ORDER BY sortKey IS NULL, sortKey, id`: bytewise (BINARY collation), ties by `id` bytewise, exactly
    `sort=name`. An object without `sortKey` has null
    `sortKey` and `letter` and sorts last.
  - Letter sections are the runs of equal `letter`, computed in Kotlin from the ordered rows.
  - An album or artist whose `sortName` changes comes again in the feed with its new `sortKey`, so it moves at once.
  - The Artists tab's members are the album artists (§4.5: `GET /artists` lists artists with albums of their own), read as
    artists with an `album_artists` row.
  - Album tracks are ordered `disc, track IS NULL, track, sortTitle, id` in SQL (unnumbered songs after the numbered), as
    §5.2 orders them.
  - After a run that applied pages, `GET /library` stores the `generation` (the artist page's `include=albums` refresh
    compares it, §4).
- **First loading state.** The library screens show their loading state until `complete` is set. Later snapshots show the
  old index.

### 3. Hidden and removed songs (§4.4)

- A song `delete` removes the `songs` row and its `song_artists` rows. Nothing else is rewritten:
  - an album's song list is `songs WHERE albumId = ?`, so the song is gone from it at once;
  - playlist readers `JOIN songs` on `playlist_songs`, so it is gone from every playlist at once, even before the server's
    playlist upsert (`version` + 1) arrives.
- The album's `songCount`, `durationMs` and `discs` come from the album upsert that Segno sends with it (BP-SCAN-03). An
  album `delete` does not cascade to songs (the feed deletes them).
- An `upsert` with the same id brings the song back in its album (sorted by disc and track), and in each playlist whose
  stored `songIds` still list it.
- Offline totals count index `songs` rows. "Only complete albums" therefore means every visible song is on the phone.
- A cached file of a deleted song is evicted by the cache reconcile (ADR-015 §4). Until then "on the phone" is
  `songs JOIN cache_tracks`, and lists, Auto and search read only the index, so such a file is never counted or offered.
- The saved local queue is filtered when it is restored, never rewritten (ADR-015 §4).

### 4. Reads

- **From the index, through Room `Flow` and `IndexDao`** (`LibraryStore.observe { db -> … }`):
  - Home's shelves (Recently Played from `lastStartedAt` and the resume points, New in Library from `createdAt`, Best New,
    Playlists);
  - the Albums tab, five sorts: Recently Added (`createdAt`, the default), Recent Releases (`releaseKey`), Best New
    (`segnoReleaseKey`, albums rated 4 or 5), Recently Played and Title (`sortKey`, `id`, sections from `letter`); ties
    by `sortKey`, then `id`;
  - the Artists tab (album artists, by `sortKey`, `id`) and the Playlists tab;
  - the album page and the playlist page (join);
  - kept sets (`cache_sets.key`), shown from the index by that key;
  - Android Auto's `LibraryTree`. Its `TreeSource` reads the index; the car shows no A–Z buckets.
  - Album and artist list screens read a column projection and do not decode `json`; the Playlists list, pages and
    playback do.
  - Index rows are mapped at the read boundary into the app's `Album`, `Song`, `Artist` and `Playlist` types.
- **Covers** come from `GET /covers/{coverId}?size=`, keyed by `coverId` (no credential in the key). A changed cover is an
  upsert with a new `coverId`.
- **From the server, and why:**
  - **Online search uses `GET /search`.** Matching and ranking (BP-SEARCH-01/02) belong to the server. Offline search uses
    the local FTS, limited to the music on the phone.
  - **The artist page's order and "appears on" come from `GET /artists/{id}?include=albums`.** They are stored in
    `idx_artist_albums` and refetched when the page is opened online and the stored `generation` differs from the index's.
    The page reads the stored order first, then appends the artist's albums from `album_artists`/`song_artists` that the
    stored list lacks, by `sortKey`. Without a stored order (offline, never opened) it is the second part alone. Album
    rows render from the index.

### 5. Offline catalogue and Auto

- `OfflineCatalogue` and `PhoneTreeSource` read the index:
  - an album is on the phone when one of its `songs` has a `cache_tracks` row;
  - `Count(onPhone, total)` is counted in Kotlin loops over the index's song rows;
  - artists come from `album_artists` and `song_artists` of the songs on the phone;
  - playlist members come from `playlist_songs JOIN songs`; every playlist is known, because the feed carries `songIds`.
- Offline Recently Played uses the play dates kept on the phone (`cache_tracks.lastPlayedAt`).
- **Auto with an incomplete index.** The car can start the process without the UI. While `complete == false`,
  `LibraryTree` returns empty root children, as the signed-out tree does. The car's refresh signal fires when `complete`
  turns true and after each sweep.

### 6. Writes

- **Ratings** (`PUT …/rating`; albums only, tracks are not rated).
  - The new value is written to the index's rating column first, so the `Flow` redraws.
  - Then the server is called. On success, the server's value is stored and a sync is requested. On failure, the previous
    value comes back and the error shows.
  - One rating write is in flight at a time, for the whole app.
- **Playlists** (§5.3):
  - **Create:** `POST` with an `Idempotency-Key` (a UUID made per user action and reused on its retries).
  - **Add:** `POST …/songs`, without `If-Match`, with one `Idempotency-Key` per user action (the same when the playlist is
  tapped again after a failure). The answer is not written when the index no longer has the playlist.
  - **Rename:** `PATCH`, with `If-Match: "<version>"` taken from the index row.
  - **Remove:** `PUT` of the visible list (the join) minus the removed occurrence, with `If-Match`.
  - **Delete:** `DELETE`, with `If-Match`.
  - A `2xx` writes the answer (`version`, fields, and for `PUT` the list sent) into the index, then requests a sync. The
    feed's playlist upsert is the final word.
  - `409 version_conflict`/`412`: if `current.updatedBy.deviceId` is this device and the version is the one expected
    (§2.8), it counts as success. Otherwise `current` is written to the index and the user sees the "couldn't change the
    playlist" message. There is no automatic re-apply.
  - Read-only playlists offer no edit actions (`readOnly`).

### 7. Not in the index

The queue is not part of this index: the live queue comes from Segno Connect (ADR-017), and the phone keeps only a local
copy of its last queue for offline use.

### 8. Resume points

Album resume points (BP-CONN-22/28) arrive as `resume` items in the change feed (id `album:<albumId>`) and as
`resume.updated` push events, and are stored in `idx_resume`. Home's Recently Played block and the album page read them.

## Consequences

- The database grows to tens of MB for a 30 000-song library (whole JSON per song). The first snapshot is about 70
  requests (§12.3). Both are acceptable for one user on a phone.
- Freshness depends on push, or on the triggers while push is down: a phone that stays in front without push sees a
  library change only at the next trigger (pull-to-refresh, network back, the next start).

## Alternatives considered

- **Shadow tables plus a swap for a new snapshot:** doubles the schema; mark-and-sweep gives the same guarantee.
- **Dropping the index on `reset`:** blank screens for the length of a snapshot, with the same end state.
- **Sorting and lettering by name locally (an ICU root collator):** reconstructs BP-LET-01 and would drift from the
  server. Rejected by the "no client-side reconstruction" rule.
- **Stored ranks from `?sort=name&fields=id` per generation:** about 15 requests per scan and inexact between refreshes.
  The feed's `sortKey` replaces it.
- **Ordering the artist page from the index in SQL:** the same objection; Segno supplies the order.
- **Only columns, no JSON:** more mapping code for every field the screens read, for little space saved.
- **Rewriting album and playlist song lists on a delete:** joins make this unnecessary, and a song's return then needs no
  bookkeeping.
- **A `letters` table / a `sync_state.serverId` guard:** redundant with the runs of `letter` / the account-keyed file path.
