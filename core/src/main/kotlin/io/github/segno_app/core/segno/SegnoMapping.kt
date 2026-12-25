package io.github.segno_app.core.segno

import io.github.segno_app.core.model.Album
import io.github.segno_app.core.model.Artist
import io.github.segno_app.core.model.ArtistReference
import io.github.segno_app.core.model.CreditPiece
import io.github.segno_app.core.model.ItemDate
import io.github.segno_app.core.model.Playlist
import io.github.segno_app.core.model.Song
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

// ADR-014 §4: the one mapping from Segno's §4.5 objects into today's Album, Song, Artist and Playlist, used by
// the index reads (with the user-data columns laid over) and by the online reads (search, include=albums). The cover key
// is the object's `coverId` (§6.5); `credit` is Segno's. The §4.5 DTOs are in SegnoLibraryModels.kt.

/** The user-data columns of an index row, laid over the (possibly older) object. */
internal data class UserColumns(val rating: Int, val playCount: Int, val lastPlayedAt: Long?)

internal object SegnoMapping {
    val json = Json { ignoreUnknownKeys = true; explicitNulls = false; coerceInputValues = true }

    private fun refs(list: List<Ref>) = list.map { ArtistReference(it.id, it.name.orEmpty()) }
    private fun date(parts: DateParts?) = parts?.let { ItemDate(it.year, it.month, it.day) }
    private fun seconds(ms: Long) = (ms / 1000).toInt()
    private fun iso(ms: Long?) = ms?.let { Instant.ofEpochMilli(it).toString() }

    fun album(a: SegnoAlbum, user: UserColumns? = null) = Album(
        id = a.id, name = a.name, artist = a.artistName, artists = refs(a.artists),
        isCompilation = a.isCompilation, artistId = a.artists.firstOrNull()?.id, coverId = a.cover?.id,
        songCount = a.songCount, duration = seconds(a.durationMs), created = a.createdAt, year = a.year,
        originalReleaseDate = date(a.originalReleaseDate), releaseDate = date(a.releaseDate),
        playCount = user?.playCount ?: a.playCount, userRating = user?.rating ?: a.userRating,
        releaseTypes = a.releaseTypes,
        played = if (user != null) iso(user.lastPlayedAt) else a.lastPlayedAt,
        credit = a.credit?.let { json.decodeFromJsonElement(creditList, it) }.orEmpty(),
        progress = a.progress, resume = a.resume?.album,
        // Keyed as AlbumSections numbers discs (none or 0 is disc 1); entries that fold together add up.
        discLengthsMs = a.discs.filter { it.durationMs > 0 }.groupingBy { maxOf(1, it.disc ?: 1) }.fold(0L) { sum, d -> sum + d.durationMs },
    )

    /** §2.10: Segno's bitrates are bit/s; [Song.bitRate] is kbps (the format line, `AudioDetails`). */
    fun kbps(bitPerSecond: Int): Int? = ((bitPerSecond + 500) / 1000).takeIf { it > 0 }

    fun song(s: SegnoSong) = Song(
        id = s.id, title = s.title, album = s.albumName, artist = s.artistName, artists = refs(s.artists),
        displayAlbumArtist = s.albumArtistName, albumId = s.albumId,
        artistId = s.artists.firstOrNull()?.id, coverId = s.cover?.id, track = s.track, discNumber = s.disc,
        discSubtitle = s.discSubtitle, duration = seconds(s.durationMs), durationMs = s.durationMs.takeIf { it > 0 }, year = s.year, suffix = s.file?.suffix,
        bitRate = s.file?.bitRate?.let(::kbps), size = s.file?.sizeBytes, bitDepth = s.file?.bitDepth,
        samplingRate = s.file?.sampleRate, credit = s.credit.orEmpty(),
        replayGain = s.replayGain?.let(::replayGain),
    )

    /** ADR-015 §7: a member that is null or not a finite number is absent; all four absent is no gain. */
    fun replayGain(g: SegnoReplayGain): io.github.segno_app.core.playback.ReplayGainMetadata? {
        fun value(e: JsonElement?) = (e as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.takeIf { it.isFinite() }
        val gain = io.github.segno_app.core.playback.ReplayGainMetadata(trackGain = value(g.trackGainDb), albumGain = value(g.albumGainDb),
            trackPeak = value(g.trackPeak), albumPeak = value(g.albumPeak))
        return gain.takeIf { it != io.github.segno_app.core.playback.ReplayGainMetadata() }
    }

    /**
     * ADR-014 §4: a list tile from the index's columns (no `json` decode here). It carries what tiles, menus and the
     * lists' sections read (release types and the compilation flag too). The dates hold years only
     * (pages decode the whole object): `releaseDate` its own year, `originalReleaseDate` the tile's year where that differs,
     * so [Album.releaseYear] is the tile's year and [Album.highlightsYear] Best New's (§5.2: `releaseDate` first).
     */
    fun album(t: io.github.segno_app.store.IdxAlbumTile, artists: List<ArtistReference> = emptyList()) = Album(
        id = t.id, name = t.name, artist = t.artistName, artists = artists,
        artistId = artists.firstOrNull()?.id, coverId = t.coverId, songCount = t.songCount,
        duration = seconds(t.durationMs), created = iso(t.createdAt), year = t.year,
        releaseDate = t.releaseDateYear?.let { ItemDate(it, null, null) },
        originalReleaseDate = t.releaseYear?.takeIf { it != t.releaseDateYear }?.let { ItemDate(it, null, null) },
        playCount = t.playCount, userRating = t.rating,
        played = iso(t.lastPlayedAt), credit = t.credit?.let(::credit).orEmpty(),
        releaseTypes = t.releaseTypes?.let(::strings), isCompilation = t.isCompilation,
    )

    private val stringList = kotlinx.serialization.serializer<List<String>>()
    private fun strings(text: String): List<String>? = runCatching { json.decodeFromString(stringList, text) }.getOrNull()

    private val creditList = kotlinx.serialization.builtins.ListSerializer(CreditPiece.serializer())
    private fun credit(text: String): List<CreditPiece> = runCatching { json.decodeFromString(creditList, text) }.getOrDefault(emptyList())

    /** [rows] as tiles with their album artists, read in one query (all of them for a long list, by id for a short one). */
    suspend fun albums(dao: io.github.segno_app.store.IndexDao, rows: List<io.github.segno_app.store.IdxAlbumTile>): List<Album> {
        if (rows.isEmpty()) return emptyList()
        val names = if (rows.size <= SHORT_LIST) dao.albumArtistNamesIn(rows.map { it.id }) else dao.albumArtistNames()
        val byAlbum = names.groupBy({ it.albumId }, { ArtistReference(it.artistId, it.name) })
        return rows.map { album(it, byAlbum[it.id].orEmpty()) }
    }

    /**
     * BP-CONN-28: [rows] of Recently Played (`albumsByStarted`), each carrying its last start as [Album.played], so the
     * list's sections read the start, not the last play (as the offline list carries the phone's play date).
     */
    suspend fun startedAlbums(dao: io.github.segno_app.store.IndexDao, rows: List<io.github.segno_app.store.IdxAlbumTile>): List<Album> =
        albums(dao, rows).zip(rows) { album, row -> album.copy(played = iso(row.lastStartedAt)) }

    /**
     * BP-CONN-28: [albums] with their open resume points (`idx_resume`): those with one are [AlbumProgress.UNFINISHED].
     * Without a point the progress stays null: the feed carries no `progress`, and a missing point is never read as
     * finished (§4.5).
     */
    suspend fun withPoints(dao: io.github.segno_app.store.IndexDao, albums: List<Album>): List<Album> {
        if (albums.isEmpty()) return albums
        val points = albums.map { it.id }.chunked(500).flatMap { dao.resumeIn(it) }.associateBy { it.albumId }
        return albums.map { album ->
            points[album.id]?.let { album.copy(progress = io.github.segno_app.core.model.AlbumProgress.UNFINISHED, resume = resume(it)) } ?: album
        }
    }

    /** An `idx_resume` row as the tile's point. */
    fun resume(row: io.github.segno_app.store.IdxResumeRow) =
        io.github.segno_app.core.model.AlbumResume(row.songId, row.songIndex, row.positionMs, row.songDurationMs)

    private const val SHORT_LIST = 200

    /** An artist row from the index's columns only. */
    fun artist(t: io.github.segno_app.store.IdxArtistTile) = Artist(t.id, t.name, t.albumCount, t.coverId, null)

    fun artist(a: SegnoArtist) = Artist(a.id, a.name, a.albumCount, a.cover?.id, a.genres.firstOrNull())

    fun playlist(p: SegnoPlaylist) = Playlist(p.id, p.name, p.songCount, seconds(p.durationMs), p.updatedAt, p.cover?.id,
        p.createdAt, p.readOnly, p.mosaic.map { it.id }, p.cover?.generated == true)
}
