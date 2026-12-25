package io.github.segno_app.core.library

import io.github.segno_app.core.segno.IndexReader
import io.github.segno_app.core.segno.SegnoMapping
import io.github.segno_app.core.model.Album
import io.github.segno_app.core.model.AlbumListType
import io.github.segno_app.core.model.AlbumPage
import io.github.segno_app.core.model.Artist
import io.github.segno_app.core.model.ArtistPage
import io.github.segno_app.core.model.Playlist
import io.github.segno_app.core.model.PlaylistPage
import io.github.segno_app.core.model.SearchResults
import io.github.segno_app.core.model.Song
import io.github.segno_app.store.IdxPlaylistMember
import io.github.segno_app.store.LibraryDatabase
import io.github.segno_app.store.SearchHit
import io.github.segno_app.store.prefixMatch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneOffset

/**
 * ADR-014 §5: the views offline, read from the Segno index plus the music cache. Only what's on the
 * phone: an album is here when at least one of its visible songs (`idx_songs`) is cached (partial albums
 * too, with "7 of 12"); the Artists tab lists their album artists (`idx_album_artists`); playlists are the kept ones and
 * those with enough of their visible songs here ([playlistShown]). [onPhone] is the caller's set of cached song
 * ids (its read of the cache); the SQL narrows to `cache_tracks` and the counts follow [onPhone]. A hidden song (a feed
 * `delete`) has no `idx_songs` row, so it counts nowhere, and a cached file the index has no song for is never offered.
 * Totals count index `songs` rows (visible songs), never the album's display `songCount`. Lists read the tile columns;
 * pages decode the stored objects. Never throws: a database problem reads as nothing on the phone.
 */
class OfflineCatalogue(
    private val store: LibraryStore,
    /** AA-4c: whether the artwork store has a usable copy of a cover id; null leaves playlist covers as saved. */
    private val storedCover: ((String) -> Boolean)? = null,
) {
    /** How much of an album or playlist is on the phone. [partial]: "7 of 12" is shown. */
    data class Count(val onPhone: Int, val total: Int) {
        val partial: Boolean get() = onPhone < total
        /** Every visible track is here: what "Only complete albums" keeps. */
        val complete: Boolean get() = !partial
        val label: String get() = "$onPhone of $total"
    }

    /**
     * The albums on the phone (index name order, `sortKey` then id) with their counts and, for those played on the phone,
     * the latest play of one of their tracks here ([played], wall-clock ms: the phone's play dates, OF-1f). [artistIds]:
     * every artist with an album or a track here (album artists and the cached songs' artists), for Search.
     * [albumArtistIds]: the same per album, so [completeOnly] keeps only the artists of the albums that stay. [owners]: each
     * album's album artists in order (the Artists tab). [letters]: each album's §5.4 letter (sections, the car's buckets).
     */
    data class Shelf(val albums: List<Album>, val counts: Map<String, Count>, val played: Map<String, Long> = emptyMap(),
        val artistIds: Set<String> = emptySet(), val albumArtistIds: Map<String, Set<String>> = emptyMap(),
        val owners: Map<String, List<String>> = emptyMap(), val letters: Map<String, String?> = emptyMap()) {
        /**
         * The Albums tab in [type]'s order. Name order is the index's (Segno's
         * `sortKey`, BP-LET-01), never a local fold. Recently Played (OF-1f): the albums played on this phone by its own
         * play dates, each carrying that date as [Album.played] so the sections read it too. Recently Added and Recent
         * Releases compute each album's key (a parsed date, a lowercase name) once, not per comparison: a comparator that
         * parsed its dates took ~4 s for 1,800 albums on the emulator.
         */
        fun ordered(type: AlbumListType): List<Album> = when (type) {
            AlbumListType.ALPHABETICAL -> albums
            AlbumListType.RECENTLY_PLAYED -> recentlyPlayed(Int.MAX_VALUE).map { it.copy(played = Instant.ofEpochMilli(played.getValue(it.id)).toString()) }
            AlbumListType.NEWEST -> albums.map { Keyed(it, utc(it.created)) }
                .sortedWith(compareByDescending<Keyed<Instant?>, Instant?>(nullsFirst()) { it.key }.thenBy { it.album.id }).map { it.album }
            AlbumListType.RECENT_RELEASES -> albums.map { Keyed(it, it.releaseYear to it.name.lowercase()) }
                .sortedWith(compareByDescending<Keyed<Pair<Int?, String>>, Int?>(nullsFirst()) { it.key.first }
                    .thenBy { it.key.second }.thenBy { it.album.id }).map { it.album }
        }
        /** Home's and the Artists tab's Recently Played offline: the albums played on this phone, latest first. */
        fun recentlyPlayed(limit: Int): List<Album> = albums.filter { it.id in played }
            .sortedWith(compareByDescending<Album> { played.getValue(it.id) }.thenBy { it.id }).take(limit)
        val ids: Set<String> get() = counts.keys

        /** The albums in name order with their letters (the runs are the Title sections and the car's A–Z buckets). */
        fun lettered(): List<Lettered<Album>> = albums.map { Lettered(it, letters[it.id] ?: OTHER_LETTER) }

        /**
         * "Only complete albums": only the albums with every visible track on the phone (kept or just cached, e.g.
         * played), so the lists, the Artists tab and Search drop the partial "7 of 12" ones and their counts follow.
         * [artistIds] are those of the albums that stay (album and track artists): Search and "Go to artist" never offer an
         * artist whose page would be empty.
         */
        fun completeOnly(): Shelf {
            val keep = counts.filterValues { it.complete }
            val artists = albumArtistIds.filterKeys { it in keep }
            return Shelf(albums.filter { it.id in keep }, keep, played.filterKeys { it in keep }, artists.values.flatten().toSet(), artists,
                owners.filterKeys { it in keep }, letters.filterKeys { it in keep })
        }
    }

    /** [playedAt]: song id to its last play on the phone (wall clock, `cache_tracks.lastPlayedAt`), for [Shelf.played]. */
    suspend fun shelf(onPhone: Set<String>, playedAt: Map<String, Long> = emptyMap()): Shelf =
        store.use(Shelf(emptyList(), emptyMap())) { db -> shelf(db, onPhone, playedAt) }

    /**
     * Best New from the phone (BP-LIST-02): the albums of [shelf] in the index's Best New order (rated 4 or 5, by Segno's
     * `releaseKey`), each as the shelf has it (its count and play date go with it), at most [limit].
     */
    suspend fun highlights(shelf: Shelf, limit: Int = -1): List<Album> {
        val here = shelf.albums.associateBy { it.id }
        return store.use(emptyList()) { db -> db.index().albumsByHighlights(-1).mapNotNull { here[it.id] } }
            .let { if (limit < 0) it else it.take(limit) }
    }

    /** Whether the index has completed a snapshot once (the car's tree is empty until then, ADR-014 §5). */
    suspend fun complete(): Boolean = store.use(false) { db -> db.index().complete() == true }

    /**
     * Album artists of the albums on the phone, each with the number of its own albums here, in the index's name order
     * with their §5.4 letters; from a shelf already read (the albums are read once per reload).
     */
    suspend fun letteredArtists(shelf: Shelf): List<Lettered<Artist>> {
        val owned = HashMap<String, Int>()
        for (album in shelf.albums) for (id in shelf.owners[album.id].orEmpty()) owned[id] = (owned[id] ?: 0) + 1
        if (owned.isEmpty()) return emptyList()
        return store.use(emptyList()) { db ->
            db.index().artistsOfAlbumsHere().mapNotNull { row ->
                owned[row.id]?.let { count -> Lettered(SegnoMapping.artist(row).copy(albumCount = count), row.letter ?: OTHER_LETTER) }
            }
        }
    }

    /** One album with all its visible tracks (missing ones are dimmed by the page), or null when none of it is on the phone. */
    suspend fun album(id: String, onPhone: Set<String>): Pair<AlbumPage, Count>? = store.use(null) { db ->
        val row = db.index().album(id) ?: return@use null
        // §5.2 order (disc, track, title) from SQL; hidden songs have no row.
        val songs = db.index().albumSongs(id).map { IndexReader.toSong(it) }
        val count = Count(songs.count { it.id in onPhone }, songs.size).takeIf { it.onPhone > 0 } ?: return@use null
        AlbumPage(IndexReader.toAlbum(row), songs) to count
    }

    /**
     * An artist's page from the phone: own albums (the artist is an album artist) plus "Appears on" (another artist's
     * album with a visible song by this one). Null when nothing of theirs is here. Each part follows ADR-014 §4's rule, as
     * [IndexReader.artist]: the stored server order (`idx_artist_albums`, chronological) first, then by name. So the
     * Timeline, its year labels, "newest first" and the sheet's Play / Play newest keep the server's order for an artist
     * opened online once; one never opened online is in name order. From a shelf already read.
     */
    suspend fun artist(id: String, shelf: Shelf): Pair<ArtistPage, List<Album>>? = store.use(null) { db ->
        val position = db.index().storedArtistAlbumIds(id).withIndex().associate { it.value to it.index }
        // A stable sort: albums without a stored position keep the shelf's name order, after the stored ones.
        fun storedFirst(albums: List<Album>) = if (position.isEmpty()) albums else albums.sortedBy { position[it.id] ?: Int.MAX_VALUE }
        val own = storedFirst(shelf.albums.filter { id in shelf.owners[it.id].orEmpty() })
        val ownIds = own.mapTo(HashSet()) { it.id }
        val withSongs = db.index().albumIdsWithSongsBy(id).toHashSet()
        val appears = storedFirst(shelf.albums.filter { it.id in withSongs && it.id !in ownIds })
        if (own.isEmpty() && appears.isEmpty()) return@use null
        val artist = db.index().artistTile(id)?.let(SegnoMapping::artist) ?: Artist(id, "")
        ArtistPage(artist.copy(albumCount = own.size), own) to appears
    }

    /**
     * The playlists shown offline, by name, with their counts: the kept ones and the others by [playlistShown]
     * under "Only complete albums" ([completeOnly]).
     */
    suspend fun playlists(onPhone: Set<String>, completeOnly: Boolean = false): Pair<List<Playlist>, Map<String, Count>> =
        store.use(emptyList<Playlist>() to emptyMap()) { db ->
            val counts = HashMap<String, Count>()
            val list = shownPlaylists(db, onPhone, completeOnly).map { shown ->
                counts[shown.playlist.id] = shown.count
                cover(shown.playlist.copy(songCount = shown.members.size), shown.members)
            }.sortedWith(compareBy({ it.name.lowercase() }, { it.id }))
            list to counts
        }

    /**
     * What of the playlists the on-phone track set alone can change, for the car's reloads: each playlist
     * shown without "Only complete albums", with whether it is shown with it too. A song more or less that moves no
     * playlist across a threshold changes nothing here.
     */
    suspend fun playlistPlaces(onPhone: Set<String>): Map<String, Boolean> = store.use(emptyMap()) { db ->
        val all = shownPlaylists(db, onPhone, completeOnly = false)
        val kept = keptPlaylists(db)
        all.associate { it.playlist.id to playlistShown("playlist/${it.playlist.id}" in kept, it.count, completeOnly = true) }
    }

    private class Shown(val playlist: Playlist, val members: List<IdxPlaylistMember>, val count: Count)

    private suspend fun keptPlaylists(db: LibraryDatabase): Set<String> =
        db.cache().setKeys().filterTo(HashSet()) { it.startsWith("playlist/") }

    /** The index's playlists that [playlistShown] keeps; members are `idx_playlist_songs JOIN idx_songs` (visible only). */
    private suspend fun shownPlaylists(db: LibraryDatabase, onPhone: Set<String>, completeOnly: Boolean): List<Shown> {
        val objects = db.index().playlistObjects()
        if (objects.isEmpty()) return emptyList()
        val kept = keptPlaylists(db)
        val members = db.index().playlistMembers().groupBy { it.playlistId }
        return objects.mapNotNull { row ->
            val list = members[row.id].orEmpty()
            val count = Count(list.count { it.songId in onPhone }, list.size)
            if (!playlistShown("playlist/${row.id}" in kept, count, completeOnly)) return@mapNotNull null
            Shown(IndexReader.toPlaylist(row.json), list, count)
        }
    }

    /**
     * A playlist shown offline with every visible member (missing ones dimmed by the page), in position order:
     * [completeOnly] false by default, as a partial album's page opens by id whatever "Only complete albums" says.
     */
    suspend fun playlist(id: String, onPhone: Set<String>, completeOnly: Boolean = false): Pair<PlaylistPage, Count>? = store.use(null) { db ->
        val json = db.index().playlist(id) ?: return@use null
        val songs = db.index().playlistSongs(id).map { IndexReader.toSong(it) }
        val count = Count(songs.count { it.id in onPhone }, songs.size)
        if (!playlistShown("playlist/$id" in keptPlaylists(db), count, completeOnly)) return@use null
        val playlist = IndexReader.toPlaylist(json)
        val covered = storedCover?.let { stored -> playlist.copy(coverArt = PlaylistCover.offline(playlist.coverArt, songs.asSequence(), stored)) } ?: playlist
        PlaylistPage(covered, songs) to count
    }

    /**
     * A playlist page's header offline: ONE picture, the one the tile shows ([PlaylistCover.offline]: its own
     * stored cover, else its first stored song cover), else none (the placeholder). Null without a store.
     */
    fun headerCovers(page: PlaylistPage): List<String>? = storedCover?.let { listOfNotNull(page.playlist.coverArt) }

    /** Every playlist's own cover id in the index (Segno's picture or an upload): what the cover store may keep. */
    suspend fun playlistCoverIds(): Set<String> = store.use(emptySet()) { db ->
        db.index().playlists().mapNotNullTo(HashSet()) { IndexReader.toPlaylist(it).coverArt }
    }

    /** The Playlists tab's and the car's cover ([PlaylistCover]): its own stored cover, else its first member's stored one. */
    private fun cover(playlist: Playlist, members: List<IdxPlaylistMember>): Playlist {
        val stored = storedCover ?: return playlist
        val songs = members.asSequence().map { Song(it.songId, "", coverId = it.coverId) }
        return playlist.copy(coverArt = PlaylistCover.offline(playlist.coverArt, songs, stored))
    }

    /**
     * Search offline (OF-1 §2, OF-1d): the index's FTS4 tables (word prefix on core's fold), restricted to what's on the
     * phone: songs that are here, albums with a track here ([shelf]), and artists with an album or a track here
     * ([Shelf.artistIds]). The restriction comes before the limit: per kind one FTS read of the
     * matches' ids and names, filtered and ordered here, then one read of the first rows.
     */
    suspend fun search(query: String, shelf: Shelf, onPhone: Set<String>, artistCount: Int = 16, albumCount: Int = 24,
        songCount: Int = 40): SearchResults = searchIndex(store, query, shelf.artistIds::contains, shelf.ids::contains,
            onPhone::contains, artistCount, albumCount, songCount)

    private suspend fun shelf(db: LibraryDatabase, onPhone: Set<String>, playedAt: Map<String, Long>): Shelf {
        val dao = db.index()
        val total = HashMap<String, Int>()
        val here = HashMap<String, Int>()
        val played = HashMap<String, Long>()
        for (ref in dao.songsOfAlbumsHere()) {
            total[ref.albumId] = (total[ref.albumId] ?: 0) + 1
            if (ref.songId !in onPhone) continue
            here[ref.albumId] = (here[ref.albumId] ?: 0) + 1
            playedAt[ref.songId]?.let { at -> if (at > (played[ref.albumId] ?: Long.MIN_VALUE)) played[ref.albumId] = at }
        }
        val rows = dao.albumsHere().filter { it.id in here }
        val albums = SegnoMapping.albums(dao, rows)
        val counts = HashMap<String, Count>()
        val letters = HashMap<String, String?>()
        for (row in rows) {
            counts[row.id] = Count(here.getValue(row.id), total.getValue(row.id))
            letters[row.id] = row.letter
        }
        val owners = HashMap<String, MutableList<String>>()
        val byAlbum = HashMap<String, MutableSet<String>>()
        for (ref in dao.albumArtistsHere()) if (ref.albumId in counts) {
            owners.getOrPut(ref.albumId) { ArrayList() } += ref.artistId
            byAlbum.getOrPut(ref.albumId) { HashSet() } += ref.artistId
        }
        // The cached songs' own artists (track-only artists too).
        for (ref in dao.songArtistsHere()) if (ref.songId in onPhone && ref.albumId in counts) byAlbum.getOrPut(ref.albumId) { HashSet() } += ref.artistId
        return Shelf(albums, counts, played.filterKeys { it in counts }, byAlbum.values.flatten().toSet(), byAlbum, owners, letters)
    }

    companion object {
        /** With "Only complete albums", a playlist not kept needs this many of its songs on the phone (and half). */
        const val MIN_PLAYLIST_SONGS = 3

        /** §5.4: the letter of a row without one. */
        const val OTHER_LETTER = "#"

        private class Keyed<K>(val album: Album, val key: K)

        private fun utc(value: String?): Instant? = AlbumSectioner.parseDate(value, ZoneOffset.UTC)?.toInstant()

        /**
         * The one offline playlist rule (the Playlists tab, the playlist page, Home's shelf and the
         * car): a [kept] ("Prefer offline") playlist always shows. Another shows without [completeOnly] with at least one
         * song on the phone; with it, with at least half of its songs and at least [MIN_PLAYLIST_SONGS] on the phone.
         * Every playlist in the index knows its songs (the feed's `songIds`), so no playlist is left out as unknown.
         */
        fun playlistShown(kept: Boolean, count: Count, completeOnly: Boolean): Boolean = when {
            kept -> true
            completeOnly -> count.onPhone >= MIN_PLAYLIST_SONGS && count.onPhone * 2 >= count.total
            else -> count.onPhone >= 1
        }


        /**
         * Search over the index's FTS4 tables: each kind's matches (ids and names), kept by [artist]/[album]/[song], ordered
         * by name, then id, and the first rows of each read. The filtering and ordering run off the caller's thread.
         */
        internal suspend fun searchIndex(store: LibraryStore, query: String, artist: (String) -> Boolean, album: (String) -> Boolean,
            song: (String) -> Boolean, artistCount: Int, albumCount: Int, songCount: Int): SearchResults = withContext(Dispatchers.Default) {
            val match = prefixMatch(ArtistFilter.fold(query))
            if (match.isEmpty()) return@withContext SearchResults()
            suspend fun first(limit: Int, keep: (String) -> Boolean, hits: suspend (LibraryDatabase) -> List<SearchHit>): List<String> {
                if (limit <= 0) return emptyList()
                return store.use(emptyList()) { hits(it) }.filter { keep(it.id) }
                    .sortedWith(compareBy<SearchHit> { it.name }.thenBy { it.id }).take(limit).map { it.id }
            }
            val artistIds = first(artistCount, artist) { it.index().artistHits(match) }
            val albumIds = first(albumCount, album) { it.index().albumHits(match) }
            val songIds = first(songCount, song) { it.index().songHits(match) }
            store.use(SearchResults()) { db ->
                val dao = db.index()
                val artists = if (artistIds.isEmpty()) emptyMap() else dao.artistTiles(artistIds).associateBy { it.id }
                val albums = if (albumIds.isEmpty()) emptyMap() else SegnoMapping.albums(dao, dao.albumTiles(albumIds)).associateBy { it.id }
                val songs = if (songIds.isEmpty()) emptyMap() else dao.songsIn(songIds).map { IndexReader.toSong(it) }.associateBy { it.id }
                SearchResults(artists = artistIds.mapNotNull { artists[it] }.map(SegnoMapping::artist),
                    albums = albumIds.mapNotNull { albums[it] }, songs = songIds.mapNotNull { songs[it] })
            }
        }
    }
}

/** An item of a list in the index's name order with its §5.4 letter (the car's A–Z buckets are the runs). */
data class Lettered<T>(val item: T, val letter: String)
