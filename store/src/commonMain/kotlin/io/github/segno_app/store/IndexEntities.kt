package io.github.segno_app.store

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Fts4
import androidx.room.FtsOptions
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert

// SG-2a (ADR-014 §1): the Segno library index, fed by the change feed (`LibrarySync` in `:core`). Every table is `idx_*`.
// Entity rows keep the whole Segno object as [json] beside the indexed columns. The user-data columns (`rating`,
// `starredAt`, `playCount`, `lastPlayedAt`; an album's and an artist's `lastStartedAt` too) are laid over the JSON by the
// readers. Timestamps are epoch milliseconds.
// `epoch` is the snapshot that last wrote the row (mark-and-sweep). `sortKey` and `letter` are Segno's (§4.5, §5.4):
// name order is `ORDER BY sortKey IS NULL, sortKey, id` (TEXT, BINARY collation = bytewise, as the
// contract requires; a row without one sorts last), and the letter sections are the runs of
// equal `letter`.

/** An artist (album artists, guests and compilation track artists alike; the Artists tab is those with `idx_album_artists` rows). */
@Entity(tableName = "idx_artists", indices = [Index("sortKey", "id")])
data class IdxArtistRow(
    @PrimaryKey val id: String,
    val name: String,
    val sortName: String,
    val sortKey: String?,
    val letter: String?,
    val folded: String,
    val coverId: String?,
    /** §6.7 accent as compact JSON (slice 4 reads it). */
    val accent: String?,
    val epoch: Long,
    val rating: Int,
    val starredAt: Long?,
    val playCount: Int,
    val lastPlayedAt: Long?,
    val json: String,
    /** SG-2b-2: the object's `albumCount`, for the Artists list's projection. */
    val albumCount: Int? = null,
    /**
     * BP-CONN-28: the newest start of the artist's own albums (§4.5 Artist `lastStartedAt`), kept as the feed sends
     * it; nothing reads it yet (the Artists faces stay on plays, `sort=played`).
     */
    val lastStartedAt: Long? = null,
)

/** An album. [releaseKey] is `releaseDate` as yyyymmdd (missing month or day 0); [songCount] is for display only. */
@Entity(tableName = "idx_albums", indices = [Index("sortKey", "id"), Index("createdAt"), Index("releaseKey"), Index("lastPlayedAt"), Index("lastStartedAt")])
data class IdxAlbumRow(
    @PrimaryKey val id: String,
    val name: String,
    val sortName: String,
    val sortKey: String?,
    val letter: String?,
    val artistName: String,
    val year: Int?,
    val releaseKey: Int?,
    val createdAt: Long?,
    val coverId: String?,
    val accent: String?,
    val songCount: Int,
    val durationMs: Long,
    val folded: String,
    val epoch: Long,
    val rating: Int,
    val starredAt: Long?,
    val playCount: Int,
    val lastPlayedAt: Long?,
    val json: String,
    /**
     * SG-2b-2: the year the tiles show (`originalReleaseDate`, else `releaseDate`, else `year`), for the lists'
     * projection; null when the album has none.
     */
    val releaseYear: Int? = null,
    /** SG-2b-2: Segno's `credit` (§4.5) as compact JSON, for the lists' projection. */
    val credit: String? = null,
    /**
     * BP-CONN-28: when the album was last started as an album (§4.5 `lastStartedAt`), Recently Played's order; null
     * when never started.
     */
    val lastStartedAt: Long? = null,
    /**
     * BP-LIST-02: Segno's album `releaseKey` (§4.5), opaque hex: Best New is the albums rated 4 or 5 by this, then
     * `id`, bytewise ([IndexDao.albumsByHighlights]). Not [releaseKey], the app's own yyyymmdd for Recent Releases.
     */
    val segnoReleaseKey: String? = null,
)

/** A song; [contentHash] is `file.contentHash` (slice 3 finds stale cached files by it). */
@Entity(tableName = "idx_songs", indices = [Index("albumId")])
data class IdxSongRow(
    @PrimaryKey val id: String,
    val albumId: String,
    val title: String,
    val sortTitle: String,
    val disc: Int?,
    val track: Int?,
    val durationMs: Long,
    val coverId: String?,
    val contentHash: String?,
    val folded: String,
    val epoch: Long,
    val rating: Int,
    val starredAt: Long?,
    val playCount: Int,
    val lastPlayedAt: Long?,
    val json: String,
)

@Entity(tableName = "idx_playlists")
data class IdxPlaylistRow(
    @PrimaryKey val id: String,
    val name: String,
    val readOnly: Boolean,
    val version: Long,
    val updatedAt: Long?,
    val songCount: Int,
    val coverId: String?,
    val accent: String?,
    val epoch: Long,
    val json: String,
)

/**
 * BP-CONN-28 (§5.1 resume items): the caller's album resume point, one per album (`resume:album:{albumId}` in the
 * feed, `resume.updated` live). [songIndex] is the point's `index` (the song's place in the album); [updatedAt] orders
 * Continue Listening. A point may name an album the index lacks: the readers JOIN `idx_albums`.
 */
@Entity(tableName = "idx_resume", indices = [Index("updatedAt")])
data class IdxResumeRow(
    @PrimaryKey val albumId: String,
    val songId: String,
    val songIndex: Int,
    val positionMs: Long,
    val songDurationMs: Long,
    val updatedAt: Long?,
    val epoch: Long,
)

/** The album's `artists` in order; owned by the album upsert (S1). */
@Entity(tableName = "idx_album_artists", primaryKeys = ["albumId", "position"], indices = [Index("artistId")])
data class IdxAlbumArtistRow(val albumId: String, val artistId: String, val position: Int)

/** The song's `artists`; owned by the song upsert (S1). */
@Entity(tableName = "idx_song_artists", primaryKeys = ["songId", "artistId"], indices = [Index("artistId")])
data class IdxSongArtistRow(val songId: String, val artistId: String)

/** The playlist's `songIds` exactly as its last upsert sent them; owned by the playlist upsert. Readers JOIN idx_songs. */
@Entity(tableName = "idx_playlist_songs", primaryKeys = ["playlistId", "position"], indices = [Index("songId")])
data class IdxPlaylistSongRow(val playlistId: String, val position: Int, val songId: String)

/** The server's discography order (`GET /artists/{id}?include=albums`), stored when an artist page opens online (2b). */
@Entity(tableName = "idx_artist_albums", primaryKeys = ["artistId", "position"])
data class IdxArtistAlbumRow(val artistId: String, val position: Int, val albumId: String, val appearsOn: Boolean, val generation: String)

/**
 * The feed position (one row, id 0). [complete]: a snapshot has finished at least once. [generation]: the last
 * `GET /library`. [sweptEpoch] (SG-2b-2): the epoch of the last snapshot sweep, the car's refresh mark (ADR-014 S8).
 */
@Entity(tableName = "idx_sync_state")
data class IdxSyncStateRow(
    @PrimaryKey val id: Int = 0,
    val cursor: String?,
    val phase: String?,
    val etag: String?,
    val epoch: Long,
    val complete: Boolean,
    val generation: String?,
    val sweptEpoch: Long? = null,
)

// Offline search (OF-1d) over the index, external content: write with @Upsert or UPDATE, never REPLACE.
@Fts4(contentEntity = IdxAlbumRow::class, tokenizer = FtsOptions.TOKENIZER_UNICODE61)
@Entity(tableName = "idx_albums_fts")
data class IdxAlbumFts(val folded: String)

@Fts4(contentEntity = IdxSongRow::class, tokenizer = FtsOptions.TOKENIZER_UNICODE61)
@Entity(tableName = "idx_songs_fts")
data class IdxSongFts(val folded: String)

@Fts4(contentEntity = IdxArtistRow::class, tokenizer = FtsOptions.TOKENIZER_UNICODE61)
@Entity(tableName = "idx_artists_fts")
data class IdxArtistFts(val folded: String)

/** SG-2b-1: an entity's stored object with the user-data columns the readers lay over it. */
data class IdxObjectRow(val json: String, val rating: Int, val playCount: Int, val lastPlayedAt: Long?)

/**
 * SG-2b-2 (ADR-014 §4): what an album tile and the lists' sections read, from columns only (no `json` decode): the list
 * screens, Home's shelves, the offline lists and the car. [letter] is §5.4's; [credit] is compact JSON.
 */
data class IdxAlbumTile(
    val id: String, val name: String, val artistName: String, val coverId: String?,
    val songCount: Int, val durationMs: Long, val createdAt: Long?, val year: Int?, val releaseYear: Int?, val rating: Int,
    val playCount: Int, val lastPlayedAt: Long?, val letter: String?, val credit: String?,
    /** The album's last start (BP-CONN-28), Recently Played's date (its order and sections). */
    val lastStartedAt: Long? = null,
    /**
     * The object's `releaseTypes` (a compact JSON array) and `isCompilation`, read with SQLite's `json_extract` (no column,
     * no Kotlin decode; null for an unreadable object): the "EP"/"Single" labels and Recently played's compilation skip
     * need them (SG-2b-2).
     */
    val releaseTypes: String? = null, val isCompilation: Boolean? = null,
    /** The year of `releaseDate` (from [IdxAlbumRow.releaseKey]); Best New's year headings read it first (§5.2). */
    val releaseDateYear: Int? = null,
)

/** SG-2b-2: what an artist row reads, from columns only. */
data class IdxArtistTile(val id: String, val name: String, val coverId: String?, val albumCount: Int?, val letter: String?)

/** SG-2b-2: a playlist's stored object. */
data class IdxPlaylistObject(val id: String, val json: String)

/** SG-3b (ADR-015 §4): a song's `file.contentHash` (null when the index has none). */
data class IdxSongHash(val id: String, val contentHash: String?)

/** SG-2b-2: a visible song (in `idx_songs`) and its album. */
data class IdxSongRef(val songId: String, val albumId: String)

/** SG-2b-2: an album's album artist (the artist in `idx_artists`), in position order. */
data class IdxAlbumArtistRef(val albumId: String, val artistId: String)

/** SG-2b-2: an album artist with the artist's name (the tiles' `artists`). */
data class IdxAlbumArtistName(val albumId: String, val artistId: String, val name: String)

/** SG-2b-2: an artist of a cached visible song. */
data class IdxSongArtistRef(val songId: String, val artistId: String, val albumId: String)

/** SG-2b-2: a playlist member that is visible (joined with `idx_songs`), in position order, with its cover id. */
data class IdxPlaylistMember(val playlistId: String, val songId: String, val coverId: String?)

/** An offline Search match: the row id and its display name (song title, album or artist name). */
data class SearchHit(val id: String, val name: String)

// The tile columns; the album artists come with a second read of `idx_album_artists` for the whole list.
private const val ALBUM_TILE = "a.id AS id, a.name AS name, a.artistName AS artistName, " +
    "a.coverId AS coverId, a.songCount AS songCount, a.durationMs AS durationMs, a.createdAt AS createdAt, a.year AS year, " +
    "a.releaseYear AS releaseYear, a.rating AS rating, a.playCount AS playCount, a.lastPlayedAt AS lastPlayedAt, " +
    "a.lastStartedAt AS lastStartedAt, a.letter AS letter, a.releaseKey / 10000 AS releaseDateYear, " +
    "a.credit AS credit, CASE WHEN json_valid(a.json) THEN json_extract(a.json, '$.releaseTypes') END AS releaseTypes, " +
    "CASE WHEN json_valid(a.json) THEN json_extract(a.json, '$.isCompilation') END AS isCompilation"
private const val ARTIST_TILE = "r.id AS id, r.name AS name, r.coverId AS coverId, " +
    "r.albumCount AS albumCount, r.letter AS letter"
private const val NAME_ORDER = "sortKey IS NULL, sortKey, id"
/** The albums with a visible song on the phone (ADR-014 §5: `songs` joined with `cache_tracks`). */
private const val ALBUMS_HERE = "(SELECT h.albumId FROM idx_songs h JOIN cache_tracks c ON c.songId = h.id)"

/** SG-2b-1: one row of the stored artist order with its album's object (the album still in the index). */
data class IdxArtistOrderRow(val appearsOn: Boolean, val json: String, val rating: Int, val playCount: Int, val lastPlayedAt: Long?)

/** SG-2a: the sync engine's writes to the index. Run inside one `LibraryStore.transact` per feed page. */
@Dao
interface IndexDao {
    @Query("SELECT * FROM idx_sync_state WHERE id = 0") suspend fun syncState(): IdxSyncStateRow?

    // ---- SG-4 §6.7: the stored `accent` objects of a cover (read by IndexReader.accent; no index on coverId: small tables) ----
    @Query("SELECT accent FROM idx_albums WHERE coverId = :coverId AND accent IS NOT NULL LIMIT 4") suspend fun albumAccents(coverId: String): List<String>
    @Query("SELECT accent FROM idx_playlists WHERE coverId = :coverId AND accent IS NOT NULL LIMIT 4") suspend fun playlistAccents(coverId: String): List<String>
    @Query("SELECT accent FROM idx_artists WHERE coverId = :coverId AND accent IS NOT NULL LIMIT 4") suspend fun artistAccents(coverId: String): List<String>

    // ---- SG-2c (ADR-014 §6): the app's own writes ----
    /** The album's rating column; null for an unknown id. */
    @Query("SELECT rating FROM idx_albums WHERE id = :id") suspend fun albumRating(id: String): Int?
    /** SG-3a (ADR-015 §3): the song's `file.contentHash`; null without a row or without a hash. */
    @Query("SELECT contentHash FROM idx_songs WHERE id = :id") suspend fun songContentHash(id: String): String?
    /** SG-3b (ADR-015 §4): the hashes of those of [ids] the index has (absent: hidden or removed). At most 500 ids. */
    @Query("SELECT id, contentHash FROM idx_songs WHERE id IN (:ids)") suspend fun songHashes(ids: List<String>): List<IdxSongHash>
    /** SG-3b (ADR-015 §4, ADR-014 S5): those of [ids] the index has. At most 500 ids. */
    @Query("SELECT id FROM idx_songs WHERE id IN (:ids)") suspend fun presentSongIds(ids: List<String>): List<String>
    /** Sets only the rating column (the other user-data columns stay). */
    @Query("UPDATE idx_albums SET rating = :rating WHERE id = :id") suspend fun setAlbumRating(id: String, rating: Int)
    /** The whole playlist row (its `version` is the `If-Match` of the next write). */
    @Query("SELECT * FROM idx_playlists WHERE id = :id") suspend fun playlistRow(id: String): IdxPlaylistRow?
    /**
     * The playlist's visible `songIds` (the stored list joined with `idx_songs`, as the playlist page shows it) in position
     * order, duplicates kept: the list a remove sends (ADR-014 §6; a hidden song drops out, BP-PL-01).
     */
    @Query("SELECT ps.songId FROM idx_playlist_songs ps JOIN idx_songs s ON s.id = ps.songId WHERE ps.playlistId = :id ORDER BY ps.position")
    suspend fun playlistSongIds(id: String): List<String>
    /** The last position of the stored list (hidden songs included); -1 when empty. An append goes after it. */
    @Query("SELECT COALESCE(MAX(position), -1) FROM idx_playlist_songs WHERE playlistId = :id") suspend fun lastPlaylistPosition(id: String): Int
    @Upsert suspend fun putSyncState(row: IdxSyncStateRow)

    @Upsert suspend fun upsertArtist(row: IdxArtistRow)
    @Upsert suspend fun upsertAlbum(row: IdxAlbumRow)
    @Upsert suspend fun upsertSong(row: IdxSongRow)
    @Upsert suspend fun upsertPlaylist(row: IdxPlaylistRow)
    @Upsert suspend fun putAlbumArtists(rows: List<IdxAlbumArtistRow>)
    @Upsert suspend fun putSongArtists(rows: List<IdxSongArtistRow>)
    @Upsert suspend fun putPlaylistSongs(rows: List<IdxPlaylistSongRow>)

    @Query("DELETE FROM idx_artists WHERE id = :id") suspend fun deleteArtist(id: String)
    @Query("DELETE FROM idx_albums WHERE id = :id") suspend fun deleteAlbum(id: String)
    @Query("DELETE FROM idx_songs WHERE id = :id") suspend fun deleteSong(id: String)
    @Query("DELETE FROM idx_playlists WHERE id = :id") suspend fun deletePlaylist(id: String)
    @Query("DELETE FROM idx_album_artists WHERE albumId = :albumId") suspend fun deleteAlbumArtists(albumId: String)
    @Query("DELETE FROM idx_song_artists WHERE songId = :songId") suspend fun deleteSongArtists(songId: String)
    @Query("DELETE FROM idx_playlist_songs WHERE playlistId = :playlistId") suspend fun deletePlaylistSongs(playlistId: String)

    // ---- BP-CONN-28: album resume points, from the feed's `resume` items and `resume.updated` / `resume.deleted` ----
    @Upsert suspend fun upsertResume(row: IdxResumeRow)
    @Query("SELECT * FROM idx_resume WHERE albumId = :albumId") suspend fun resume(albumId: String): IdxResumeRow?
    @Query("DELETE FROM idx_resume WHERE albumId = :albumId") suspend fun deleteResume(albumId: String)
    @Query("DELETE FROM idx_resume WHERE epoch < :epoch") suspend fun sweepResume(epoch: Long)
    /** Continue Listening: the points whose album is in the index, the last moved first. */
    @Query("SELECT r.* FROM idx_resume r JOIN idx_albums a ON a.id = r.albumId ORDER BY r.updatedAt IS NULL, r.updatedAt DESC, r.albumId LIMIT :limit")
    suspend fun continueListening(limit: Int): List<IdxResumeRow>
    /** The points of [ids] (at most 500): Recently Played's progress. */
    @Query("SELECT * FROM idx_resume WHERE albumId IN (:ids)") suspend fun resumeIn(ids: List<String>): List<IdxResumeRow>

    // A `userdata` upsert changes only these columns; an unknown id changes nothing.
    @Query("UPDATE idx_songs SET rating = :rating, starredAt = :starredAt, playCount = :playCount, lastPlayedAt = :lastPlayedAt WHERE id = :id")
    suspend fun songUserData(id: String, rating: Int, starredAt: Long?, playCount: Int, lastPlayedAt: Long?)
    @Query("UPDATE idx_albums SET rating = :rating, starredAt = :starredAt, playCount = :playCount, lastPlayedAt = :lastPlayedAt, " +
        "lastStartedAt = :lastStartedAt WHERE id = :id")
    suspend fun albumUserData(id: String, rating: Int, starredAt: Long?, playCount: Int, lastPlayedAt: Long?, lastStartedAt: Long?)
    /** A live play's `userdata.updated` (no `lastStartedAt` in it): the stored start stays. */
    @Query("UPDATE idx_albums SET rating = :rating, starredAt = :starredAt, playCount = :playCount, lastPlayedAt = :lastPlayedAt WHERE id = :id")
    suspend fun albumPlayData(id: String, rating: Int, starredAt: Long?, playCount: Int, lastPlayedAt: Long?)
    /** BP-CONN-28: a live album start (`userdata.updated` with `lastStartedAt`). */
    @Query("UPDATE idx_albums SET lastStartedAt = :lastStartedAt WHERE id = :id") suspend fun setAlbumStarted(id: String, lastStartedAt: Long)
    @Query("UPDATE idx_artists SET rating = :rating, starredAt = :starredAt, playCount = :playCount, lastPlayedAt = :lastPlayedAt, " +
        "lastStartedAt = :lastStartedAt WHERE id = :id")
    suspend fun artistUserData(id: String, rating: Int, starredAt: Long?, playCount: Int, lastPlayedAt: Long?, lastStartedAt: Long?)
    /** A live play's `userdata.updated` for an artist: the stored start stays. */
    @Query("UPDATE idx_artists SET rating = :rating, starredAt = :starredAt, playCount = :playCount, lastPlayedAt = :lastPlayedAt WHERE id = :id")
    suspend fun artistPlayData(id: String, rating: Int, starredAt: Long?, playCount: Int, lastPlayedAt: Long?)

    // The sweep after a snapshot: rows the snapshot did not write, then the join rows whose owner is gone.
    @Query("DELETE FROM idx_artists WHERE epoch < :epoch") suspend fun sweepArtists(epoch: Long)
    @Query("DELETE FROM idx_albums WHERE epoch < :epoch") suspend fun sweepAlbums(epoch: Long)
    @Query("DELETE FROM idx_songs WHERE epoch < :epoch") suspend fun sweepSongs(epoch: Long)
    @Query("DELETE FROM idx_playlists WHERE epoch < :epoch") suspend fun sweepPlaylists(epoch: Long)
    @Query("DELETE FROM idx_album_artists WHERE albumId NOT IN (SELECT id FROM idx_albums)") suspend fun sweepAlbumArtists()
    @Query("DELETE FROM idx_song_artists WHERE songId NOT IN (SELECT id FROM idx_songs)") suspend fun sweepSongArtists()
    @Query("DELETE FROM idx_playlist_songs WHERE playlistId NOT IN (SELECT id FROM idx_playlists)") suspend fun sweepPlaylistSongs()
    /** SG-2b-1: the stored artist order goes with its artist. */
    @Query("DELETE FROM idx_artist_albums WHERE artistId NOT IN (SELECT id FROM idx_artists)") suspend fun sweepArtistAlbums()

    // ---- SG-2b-1 (ADR-014 §4): the screens' reads. Name order is `sortKey IS NULL, sortKey, id` (bytewise); every other
    // album sort breaks ties the same way. Lists read the object plus the user-data columns; the mapper lays them over.

    @Query("SELECT complete FROM idx_sync_state WHERE id = 0") suspend fun complete(): Boolean?

    // SG-2b-2: the lists read the tile columns only (ADR-014 §4 projection); the letter comes with each row.
    @Query("SELECT $ALBUM_TILE FROM idx_albums a ORDER BY $NAME_ORDER")
    suspend fun albumsByName(): List<IdxAlbumTile>
    @Query("SELECT $ALBUM_TILE FROM idx_albums a ORDER BY createdAt IS NULL, createdAt DESC, $NAME_ORDER LIMIT :limit OFFSET :offset")
    suspend fun albumsByAdded(limit: Int, offset: Int = 0): List<IdxAlbumTile>
    @Query("SELECT $ALBUM_TILE FROM idx_albums a ORDER BY releaseKey IS NULL, releaseKey DESC, $NAME_ORDER LIMIT :limit OFFSET :offset")
    suspend fun albumsByReleased(limit: Int, offset: Int = 0): List<IdxAlbumTile>
    /**
     * Best New (§4.5/§5.1/§5.2 `releaseKey`, BP-LIST-02): the albums rated 4 or 5 by Segno's key, then id, bytewise (TEXT,
     * BINARY collation), exactly `sort=highlights`; a row without a key last.
     */
    @Query("SELECT $ALBUM_TILE FROM idx_albums a WHERE rating >= 4 ORDER BY segnoReleaseKey IS NULL, segnoReleaseKey, id LIMIT :limit")
    suspend fun albumsByHighlights(limit: Int): List<IdxAlbumTile>
    /** §5.2 `recent` (BP-CONN-28): only albums started as an album, the last start first (Recently Played). */
    @Query("SELECT $ALBUM_TILE FROM idx_albums a WHERE lastStartedAt IS NOT NULL ORDER BY lastStartedAt DESC, $NAME_ORDER LIMIT :limit OFFSET :offset")
    suspend fun albumsByStarted(limit: Int, offset: Int = 0): List<IdxAlbumTile>
    /** §5.2 `played`: only played albums, the last play first (the Artists tab's "Recently played" faces, N-1). */
    @Query("SELECT $ALBUM_TILE FROM idx_albums a WHERE lastPlayedAt IS NOT NULL ORDER BY lastPlayedAt DESC, $NAME_ORDER LIMIT :limit OFFSET :offset")
    suspend fun albumsByPlayed(limit: Int, offset: Int = 0): List<IdxAlbumTile>
    @Query("SELECT $ALBUM_TILE FROM idx_albums a WHERE a.id IN (:ids)") suspend fun albumTiles(ids: List<String>): List<IdxAlbumTile>
    /** Every album's album artists with their names, in position order (one read for a whole list's tiles). */
    @Query("SELECT aa.albumId AS albumId, aa.artistId AS artistId, r.name AS name FROM idx_album_artists aa JOIN idx_artists r ON r.id = aa.artistId ORDER BY aa.albumId, aa.position")
    suspend fun albumArtistNames(): List<IdxAlbumArtistName>
    @Query("SELECT aa.albumId AS albumId, aa.artistId AS artistId, r.name AS name FROM idx_album_artists aa JOIN idx_artists r ON r.id = aa.artistId WHERE aa.albumId IN (:ids) ORDER BY aa.albumId, aa.position")
    suspend fun albumArtistNamesIn(ids: List<String>): List<IdxAlbumArtistName>

    /** The Artists tab: album artists only (§4.5 `GET /artists` lists artists with albums of their own). */
    @Query("SELECT $ARTIST_TILE FROM idx_artists r WHERE EXISTS (SELECT 1 FROM idx_album_artists aa WHERE aa.artistId = r.id) ORDER BY $NAME_ORDER")
    suspend fun albumArtists(): List<IdxArtistTile>
    @Query("SELECT $ARTIST_TILE FROM idx_artists r WHERE r.id = :id") suspend fun artistTile(id: String): IdxArtistTile?
    @Query("SELECT $ARTIST_TILE FROM idx_artists r WHERE r.id IN (:ids)") suspend fun artistTiles(ids: List<String>): List<IdxArtistTile>

    @Query("SELECT json FROM idx_playlists") suspend fun playlists(): List<String>
    @Query("SELECT json FROM idx_playlists WHERE id = :id") suspend fun playlist(id: String): String?
    @Query("SELECT s.json, s.rating, s.playCount, s.lastPlayedAt FROM idx_playlist_songs ps JOIN idx_songs s ON s.id = ps.songId WHERE ps.playlistId = :id ORDER BY ps.position")
    suspend fun playlistSongs(id: String): List<IdxObjectRow>

    @Query("SELECT json, rating, playCount, lastPlayedAt FROM idx_albums WHERE id = :id") suspend fun album(id: String): IdxObjectRow?
    /** §5.2 album tracks in Segno's order (`catalog.Album`): disc, unnumbered songs after the numbered, track, title, id. */
    @Query("SELECT json, rating, playCount, lastPlayedAt FROM idx_songs WHERE albumId = :id ORDER BY disc, track IS NULL, track, sortTitle, id")
    suspend fun albumSongs(id: String): List<IdxObjectRow>
    @Query("SELECT json, rating, playCount, lastPlayedAt FROM idx_songs WHERE id = :id") suspend fun song(id: String): IdxObjectRow?

    @Query("SELECT json FROM idx_artists WHERE id = :id") suspend fun artist(id: String): String?
    /** The stored `include=albums` order, albums no longer in the index left out. */
    @Query("SELECT aa.appearsOn, al.json, al.rating, al.playCount, al.lastPlayedAt FROM idx_artist_albums aa JOIN idx_albums al ON al.id = aa.albumId WHERE aa.artistId = :id ORDER BY aa.position")
    suspend fun storedArtistAlbums(id: String): List<IdxArtistOrderRow>
    /** The stored `include=albums` order as album ids only (the offline artist page orders the phone's albums by it). */
    @Query("SELECT albumId FROM idx_artist_albums WHERE artistId = :id ORDER BY position") suspend fun storedArtistAlbumIds(id: String): List<String>
    /** The artist's own albums (`idx_album_artists`), by name. */
    @Query("SELECT json, rating, playCount, lastPlayedAt FROM idx_albums WHERE id IN (SELECT albumId FROM idx_album_artists WHERE artistId = :id) ORDER BY sortKey IS NULL, sortKey, id")
    suspend fun ownAlbums(id: String): List<IdxObjectRow>
    /** Albums the artist is only on the tracks of (`idx_song_artists`), by name. */
    @Query("""SELECT json, rating, playCount, lastPlayedAt FROM idx_albums WHERE id IN (SELECT s.albumId FROM idx_song_artists sa JOIN idx_songs s ON s.id = sa.songId WHERE sa.artistId = :id)
        AND id NOT IN (SELECT albumId FROM idx_album_artists WHERE artistId = :id) ORDER BY sortKey IS NULL, sortKey, id""")
    suspend fun appearsOnAlbums(id: String): List<IdxObjectRow>
    @Query("SELECT generation FROM idx_artist_albums WHERE artistId = :id LIMIT 1") suspend fun artistOrderGeneration(id: String): String?
    @Query("DELETE FROM idx_artist_albums WHERE artistId = :id") suspend fun deleteArtistAlbums(id: String)
    @Upsert suspend fun putArtistAlbums(rows: List<IdxArtistAlbumRow>)

    // ---- SG-2b-2 (ADR-014 §5): the offline views and the car's phone tree, from the index plus `cache_tracks`. ----

    /** Every visible song of the albums with a song on the phone (the offline counts: index `songs` rows, never `songCount`). */
    @Query("SELECT s.id AS songId, s.albumId AS albumId FROM idx_songs s WHERE s.albumId IN $ALBUMS_HERE")
    suspend fun songsOfAlbumsHere(): List<IdxSongRef>
    /** Those albums' tiles, in name order. */
    @Query("SELECT $ALBUM_TILE FROM idx_albums a WHERE a.id IN $ALBUMS_HERE ORDER BY $NAME_ORDER")
    suspend fun albumsHere(): List<IdxAlbumTile>
    /** Their album artists (artists in the index only), in position order. */
    @Query("SELECT aa.albumId AS albumId, aa.artistId AS artistId FROM idx_album_artists aa JOIN idx_artists r ON r.id = aa.artistId " +
        "WHERE aa.albumId IN $ALBUMS_HERE ORDER BY aa.albumId, aa.position")
    suspend fun albumArtistsHere(): List<IdxAlbumArtistRef>
    /** Those album artists' rows, in name order (the offline Artists tab). */
    @Query("SELECT $ARTIST_TILE FROM idx_artists r WHERE r.id IN (SELECT aa.artistId FROM idx_album_artists aa WHERE aa.albumId IN $ALBUMS_HERE) ORDER BY $NAME_ORDER")
    suspend fun artistsOfAlbumsHere(): List<IdxArtistTile>
    /** The artists of the cached visible songs (track artists too). */
    @Query("SELECT sa.songId AS songId, sa.artistId AS artistId, s.albumId AS albumId FROM idx_song_artists sa " +
        "JOIN idx_songs s ON s.id = sa.songId JOIN cache_tracks c ON c.songId = sa.songId JOIN idx_artists r ON r.id = sa.artistId")
    suspend fun songArtistsHere(): List<IdxSongArtistRef>
    /** The albums with a visible song by [id] (an artist's "Appears on" offline). */
    @Query("SELECT DISTINCT s.albumId FROM idx_song_artists sa JOIN idx_songs s ON s.id = sa.songId WHERE sa.artistId = :id")
    suspend fun albumIdsWithSongsBy(id: String): List<String>
    /** Every playlist's visible members (`idx_playlist_songs JOIN idx_songs`), in position order. */
    @Query("SELECT ps.playlistId AS playlistId, ps.songId AS songId, s.coverId AS coverId FROM idx_playlist_songs ps " +
        "JOIN idx_songs s ON s.id = ps.songId ORDER BY ps.playlistId, ps.position")
    suspend fun playlistMembers(): List<IdxPlaylistMember>
    @Query("SELECT id, json FROM idx_playlists") suspend fun playlistObjects(): List<IdxPlaylistObject>

    // Search over the index (OF-1d offline, the car): each kind's FTS matches, ids and names only.
    @Query("SELECT s.id AS id, s.title AS name FROM idx_songs s JOIN idx_songs_fts ON s.rowid = idx_songs_fts.rowid WHERE idx_songs_fts MATCH :match")
    suspend fun songHits(match: String): List<SearchHit>
    @Query("SELECT a.id AS id, a.name AS name FROM idx_albums a JOIN idx_albums_fts ON a.rowid = idx_albums_fts.rowid WHERE idx_albums_fts MATCH :match")
    suspend fun albumHits(match: String): List<SearchHit>
    @Query("SELECT r.id AS id, r.name AS name FROM idx_artists r JOIN idx_artists_fts ON r.rowid = idx_artists_fts.rowid WHERE idx_artists_fts MATCH :match")
    suspend fun artistHits(match: String): List<SearchHit>
    @Query("SELECT json, rating, playCount, lastPlayedAt FROM idx_songs WHERE id IN (:ids)") suspend fun songsIn(ids: List<String>): List<IdxObjectRow>
}
