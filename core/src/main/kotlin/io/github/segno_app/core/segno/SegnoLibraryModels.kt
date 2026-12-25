package io.github.segno_app.core.segno

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** §5.1 `GET /library`: the library's `generation` and counts. */
@Serializable
data class LibraryInfo(
    val generation: String,
    val counts: Counts = Counts(),
    val lastScanAt: String? = null,
    val scanning: Boolean = false,
    val libraries: List<Me.LibraryRef> = emptyList(),
) {
    @Serializable data class Counts(val artists: Int = 0, val albums: Int = 0, val songs: Int = 0, val playlists: Int = 0)
}

/**
 * §5.1 one change: `upsert`, `delete` or `reset`; `type` artist, album, song, playlist, userdata or resume. Unknown `op` and
 * `type` values are kept as they came and skipped by the engine (§2.6). [data] is the whole Segno object (or the userdata
 * record), undecoded.
 */
@Serializable
data class FeedChange(val op: String, val type: String? = null, val id: String? = null, val data: JsonObject? = null)

/** §5.1 one page of `GET /library/changes`. */
@Serializable
data class FeedPage(val phase: String, val changes: List<FeedChange> = emptyList(), val cursor: String, val hasMore: Boolean)

/** §5.1 / §2.7 the answer to `GET /library/changes`: a page with its `ETag`, or `304` for `If-None-Match`. */
sealed interface FeedAnswer {
    data class Page(val page: FeedPage, val etag: String?) : FeedAnswer
    data object NotModified : FeedAnswer
}

// §4.5 objects: the one set of DTOs for the feed (LibrarySync's index columns), the stored index JSON and the online
// reads (SegnoMapping). Lenient on purpose: a member the app does not need may be missing without failing the object (§2.6).

@Serializable internal data class Ref(val id: String, val name: String? = null)
/** [generated]: Segno's own playlist picture (Shelf/Fan, api-v1 Cover object); absent for uploads and album covers. */
@Serializable internal data class CoverRef(val id: String, val generated: Boolean = false)
@Serializable internal data class DateParts(val year: Int? = null, val month: Int? = null, val day: Int? = null)

/** §4.5 Artist, with [sortKey] and [letter] (§5.4). */
@Serializable
internal data class SegnoArtist(
    val id: String, val name: String, val sortName: String? = null, val sortKey: String? = null, val letter: String? = null,
    val genres: List<String> = emptyList(), val cover: CoverRef? = null, val accent: JsonObject? = null,
    val userRating: Int = 0, val starredAt: String? = null, val playCount: Int = 0, val lastPlayedAt: String? = null,
    val albumCount: Int? = null, val lastStartedAt: String? = null,
)

/**
 * §4.5 Album. [credit] stays JSON: the sync stores it as sent (`idx_albums.credit`), [SegnoMapping.album] decodes the
 * pieces.
 */
@Serializable
internal data class SegnoAlbum(
    val id: String, val name: String, val sortName: String? = null, val sortKey: String? = null, val letter: String? = null,
    val artistName: String = "", val artists: List<Ref> = emptyList(), val isCompilation: Boolean = false,
    val year: Int? = null, val releaseDate: DateParts? = null, val originalReleaseDate: DateParts? = null,
    val releaseTypes: List<String>? = null, val credit: JsonArray? = null,
    val createdAt: String? = null, val cover: CoverRef? = null, val accent: JsonObject? = null, val songCount: Int = 0,
    val durationMs: Long = 0, val userRating: Int = 0, val starredAt: String? = null, val playCount: Int = 0,
    val lastPlayedAt: String? = null, val lastStartedAt: String? = null,
    /** BP-LIST-02 (§4.5): the album's `sort=highlights` position, opaque; Best New's order from the index. */
    val releaseKey: String? = null,
    /** Only in `GET /artists/{id}?include=albums` (§5.2). */
    val appearsOn: Boolean = false,
    /** BP-CONN-28: live REST answers only (an unknown value reads as null). */
    val progress: io.github.segno_app.core.model.AlbumProgress? = null,
    val resume: ResumePoint? = null,
    val discs: List<SegnoDisc> = emptyList(),
)

/** §4.5 Album `discs`: one disc's length (the title and count are read from the songs). */
@Serializable internal data class SegnoDisc(val disc: Int? = null, val durationMs: Long = 0)

/** §4.5 Song `file`. */
@Serializable internal data class SegnoFile(
    val suffix: String? = null, val bitRate: Int? = null, val bitDepth: Int? = null,
    val sampleRate: Int? = null, val sizeBytes: Long? = null, val contentHash: String? = null,
)

/**
 * ADR-015 §7, §4.5 `replayGain`: members kept as JSON so a value that is not a finite number (`1e999`) costs only
 * itself, never the song (kotlinx rejects non-finite doubles).
 */
@Serializable internal data class SegnoReplayGain(
    val trackGainDb: JsonElement? = null, val trackPeak: JsonElement? = null,
    val albumGainDb: JsonElement? = null, val albumPeak: JsonElement? = null,
)

/** §4.5 Song. [albumId] is optional here; the sync requires it (`LibrarySync`). */
@Serializable
internal data class SegnoSong(
    val id: String, val title: String, val sortTitle: String? = null, val albumId: String? = null, val albumName: String? = null,
    val artistName: String? = null, val artists: List<Ref> = emptyList(), val albumArtistName: String? = null,
    val track: Int? = null, val disc: Int? = null, val discSubtitle: String? = null, val durationMs: Long = 0, val year: Int? = null,
    val file: SegnoFile? = null, val cover: CoverRef? = null, val userRating: Int = 0, val starredAt: String? = null,
    val playCount: Int = 0, val lastPlayedAt: String? = null,
    val credit: List<io.github.segno_app.core.model.CreditPiece>? = null, val replayGain: SegnoReplayGain? = null,
)

/** §4.5 Playlist; [songIds] only in the feed and with `include=songs`. */
@Serializable
internal data class SegnoPlaylist(
    val id: String, val name: String, val readOnly: Boolean = false, val version: Long = 0, val songCount: Int = 0,
    val durationMs: Long = 0, val cover: CoverRef? = null, val accent: JsonObject? = null,
    val createdAt: String? = null, val updatedAt: String? = null, val songIds: List<String> = emptyList(),
    /** Segno Connect spec §2.14: up to 4 album covers for a 2×2 tile, sent next to `cover: null` (no picture yet). */
    val mosaic: List<CoverRef> = emptyList(),
)

/** §5.1 userdata record; [lastStartedAt] (BP-CONN-28) for an album and an artist. */
@Serializable
internal data class FeedUserData(val rating: Int = 0, val starredAt: String? = null, val playCount: Int = 0, val lastPlayedAt: String? = null,
    val lastStartedAt: String? = null)

/** §5.2 `GET /artists/{id}?include=albums`: the server's discography order, mapped into today's types. */
data class ArtistAlbums(val artist: io.github.segno_app.core.model.Artist, val albums: List<ArtistAlbum>)

/** One album of [ArtistAlbums]; [appearsOn]: the artist is only on its tracks, not an album artist. */
data class ArtistAlbum(val album: io.github.segno_app.core.model.Album, val appearsOn: Boolean)

/** §5.3 the body of a playlist `PUT` (whole replacement). */
@Serializable
data class PlaylistBody(val name: String, val comment: String? = null, val public: Boolean = false, val songIds: List<String>)
