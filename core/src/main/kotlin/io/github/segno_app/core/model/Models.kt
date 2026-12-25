package io.github.segno_app.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName

data class ItemDate(val year: Int? = null, val month: Int? = null, val day: Int? = null)

data class ArtistReference(val id: String, val name: String)

/**
 * §4.5 `credit`: one piece of the artist credit to display, in order. A piece with [artistId] is a link, the
 * others are plain text (" & "), so screens never parse names.
 */
@Serializable
data class CreditPiece(val text: String, val artistId: String? = null)

/**
 * BP-CONN-28 (§4.5 Album `progress`): where the caller stands with an album. [PLAYING]: the now-playing album;
 * [UNFINISHED]: an open album resume point; [FINISHED]: no point and a listen at or after the last start.
 */
@Serializable
enum class AlbumProgress {
    @SerialName("playing") PLAYING, @SerialName("unfinished") UNFINISHED, @SerialName("finished") FINISHED
}

/**
 * BP-CONN-28 (§8): the caller's album resume point as a tile reads it: the song at [index] of the album, [positionMs] into
 * it ([songDurationMs] long).
 */
data class AlbumResume(val songId: String, val index: Int, val positionMs: Long = 0, val songDurationMs: Long = 0) {
    /** How far into the album, 0…1 (the Mac's `AlbumProgress`): whole songs before it plus the part of this one. */
    fun fraction(songCount: Int?): Float {
        val at = index.coerceAtLeast(0)
        val song = if (songDurationMs > 0) (positionMs.coerceAtLeast(0).toFloat() / songDurationMs).coerceAtMost(1f) else 0f
        val count = maxOf(songCount ?: 0, at + 1)
        return ((at + song) / count).coerceAtMost(1f)
    }

    /** wide-layouts §2: where a Continue that starts on [startSongId] begins (see the companion's rule). */
    fun startMs(startSongId: String?): Long = startMs(songId, positionMs, startSongId)

    companion object {
        /**
         * wide-layouts §2, the one rule for the phone and the car: only the resume
         * song [resumeSongId] itself starts at its saved [positionMs]; a start on any other song (offline the pick moved
         * on, or the point moved since the car listed its row) starts at 0:00.
         */
        fun startMs(resumeSongId: String, positionMs: Long, startSongId: String?): Long =
            if (startSongId == resumeSongId) positionMs.coerceAtLeast(0) else 0
    }
}

data class Album(
    val id: String,
    val name: String,
    val artist: String? = null,
    val artists: List<ArtistReference>? = null,
    val isCompilation: Boolean? = null,
    val artistId: String? = null,
    val songCount: Int? = null,
    val duration: Int? = null,
    val created: String? = null,
    val year: Int? = null,
    val originalReleaseDate: ItemDate? = null,
    val releaseDate: ItemDate? = null,
    val playCount: Int? = null,
    val userRating: Int? = null,
    val releaseTypes: List<String>? = null,
    /** When the album was last played (ISO 8601), for the Recently Played sections. */
    val played: String? = null,
    /** Segno's `credit` (§4.5); null when it sends none. */
    val credit: List<CreditPiece>? = null,
    /**
     * Segno's `cover.id` (§6.5, `cv_…`), the album's one cover key: the picture cache, the kept-cover store, the
     * accent store and the artwork provider all key by it. Null when the album has no cover (AV-4: our own picture).
     */
    val coverId: String? = null,
    /**
     * BP-CONN-28: Segno's `progress` in a live REST answer; on the index's Recently Played rows [AlbumProgress.UNFINISHED]
     * with an open point, else null (the feed has no progress).
     */
    val progress: AlbumProgress? = null,
    /** BP-CONN-28: the caller's resume point (a live REST answer's `resume`, or the index's `idx_resume` row). */
    val resume: AlbumResume? = null,
    /** Segno's `discs` (§4.5): each disc number's exact length in milliseconds; empty for a list tile. */
    val discLengthsMs: Map<Int, Long> = emptyMap(),
) {
    val artistName: String get() = artist.orEmpty()
    /** The key to request this album's cover with: [coverId]; null means "show our own picture" (AV-4). */
    val artworkId: String? get() = coverId
    val releaseYear: Int? get() = originalReleaseDate?.year ?: releaseDate?.year ?: year
    /** The year Segno orders `sort=highlights` (Best New) by: `releaseDate`, else `originalReleaseDate`, else `year` (§5.2; Mac `highlightsYear`). */
    val highlightsYear: Int? get() = releaseDate?.year ?: originalReleaseDate?.year ?: year
}

data class Song(
    val id: String,
    val title: String,
    val album: String? = null,
    val artist: String? = null,
    val artists: List<ArtistReference>? = null,
    val displayAlbumArtist: String? = null,
    val isCompilation: Boolean? = null,
    val albumId: String? = null,
    val artistId: String? = null,
    val track: Int? = null,
    val discNumber: Int? = null,
    val discSubtitle: String? = null,
    val duration: Int? = null,
    /** Segno's exact `durationMs` (§4.5); [duration] is its whole seconds. Lengths add these up and round once ([lengthMs]). */
    val durationMs: Long? = null,
    val year: Int? = null,
    val suffix: String? = null,
    val bitRate: Int? = null,
    /** Bytes of the original file as stored on the server (§4.5 `file.size`). */
    val size: Long? = null,
    val bitDepth: Int? = null,
    val samplingRate: Int? = null,
    val replayGain: io.github.segno_app.core.playback.ReplayGainMetadata? = null,
    /** Segno's `credit` (§4.5); null when it sends none. */
    val credit: List<CreditPiece>? = null,
    /** Segno's `cover.id` (§6.5), the song's album cover key; null when the album has no cover. */
    val coverId: String? = null,
) {
    val artistName: String get() = artist.orEmpty()
    /** The song's length in milliseconds for a sum: the exact [durationMs], else [duration]'s seconds; 0 when unknown. */
    val lengthMs: Long get() = durationMs ?: ((duration ?: 0) * 1000L)
    val albumArtistName: String get() = displayAlbumArtist?.nonEmpty() ?: artistName
    /** The id to request the album cover for this song with: [coverId]; null draws our own picture (AV-4). */
    val albumArtworkId: String? get() = coverId
}

private fun String.nonEmpty(): String? = takeIf { it.isNotEmpty() }

data class AlbumPage(val album: Album, val songs: List<Song>)
data class PlaylistPage(val playlist: Playlist, val songs: List<Song>)
data class AlbumListPage(val albums: List<Album>)

/** Home query semantics from macOS AlbumCollectionKind. */
enum class AlbumListType {
    NEWEST, RECENT_RELEASES, RECENTLY_PLAYED, ALPHABETICAL
}

data class Playlist(val id: String, val name: String, val songCount: Int? = null,
    val duration: Int? = null, val changed: String? = null, val coverArt: String? = null,
    val created: String? = null,
    /** §4.5: true when not owned (no edit actions). */
    val readOnly: Boolean = false,
    /**
     * Segno makes the playlist's picture (Shelf for album lists, Fan for track lists) and serves it as [coverArt] (an
     * upload always wins). Without one, [mosaic]: up to 4 album covers Segno names for a plain 2×2 tile.
     */
    val mosaic: List<String> = emptyList(),
    /** [coverArt] is Segno's generated picture (transparent covers with shadows): drawn straight on the page. */
    val coverGenerated: Boolean = false)

data class Artist(val id: String, val name: String, val albumCount: Int? = null,
    val coverArt: String? = null, val genre: String? = null)

data class ArtistPage(val artist: Artist, val albums: List<Album>)

data class SearchResults(
    val artists: List<Artist> = emptyList(),
    val albums: List<Album> = emptyList(),
    val songs: List<Song> = emptyList(),
)

/**
 * §10.1 `GET /autodj/stations`: one Auto-DJ station as the server lists it, in its order. [summary] is Segno's one
 * line for the station's row (BP-DJ-02, at most 45 characters; empty when the server sends none). [icon] is the semantic
 * keyword (`radio`, `sparkle`, `heart`, `leaf`, `bolt`); a missing or unknown one reads as [RADIO]. [albumCount] is per
 * user (dislikes left out).
 */
data class Station(val id: String, val name: String, val summary: String = "", val icon: String = RADIO, val albumCount: Int = 0) {
    companion object {
        const val RADIO = "radio"
        /** The §10.1 icon vocabulary; anything else is [RADIO]. */
        val ICONS = setOf(RADIO, "sparkle", "heart", "leaf", "bolt")
    }
}
