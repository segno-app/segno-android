package io.github.segno_app.core.segno

import io.github.segno_app.core.library.LibrarySection
import io.github.segno_app.core.library.LibraryStore
import io.github.segno_app.core.library.toLibrarySections
import io.github.segno_app.core.model.Album
import io.github.segno_app.core.model.AlbumPage
import io.github.segno_app.core.model.Artist
import io.github.segno_app.core.model.Playlist
import io.github.segno_app.core.model.PlaylistPage
import io.github.segno_app.core.model.Song
import io.github.segno_app.store.IndexDao
import io.github.segno_app.store.IdxArtistAlbumRow
import io.github.segno_app.store.IdxObjectRow
import io.github.segno_app.store.LibraryDatabase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf

/**
 * ADR-014 §4: the library screens' reads from the index (`idx_*`), as Room `Flow`s that follow every sync
 * write. Index rows are mapped here, in one place, into today's [Album], [Song], [Artist] and [Playlist]: the cover key
 * is the row's `coverId`, `credit` comes from the stored object, and the user-data columns are laid over it. The
 * list reads (Albums, Artists, Home's album shelves) map the tile columns only and never decode `json`.
 */
open class IndexReader(
    private val store: LibraryStore,
    /** True while the current sync's last run failed (`LibrarySync.Status.Failed`); see [gate]. */
    private val syncFailed: Flow<Boolean> = flowOf(false),
) {
    /** The first loading state ends only when a snapshot has completed once (`idx_sync_state.complete`). */
    open val complete: Flow<Boolean> get() = store.observe(*SYNC) { it.index().complete() == true }.distinctUntilChanged()

    /**
     * ADR-014 §5: the car tree's refresh mark. Null while no snapshot has completed (the car's root is
     * empty); then it changes when `complete` turns true and after each later snapshot's sweep, and stays the same for
     * ordinary `changes` pages. The car reloads its lists when the mark changes (not for its first value).
     */
    open val treeMark: Flow<Long?> get() = store.observe(*SYNC) { db ->
        db.index().syncState()?.takeIf { it.complete }?.let { it.sweptEpoch ?: it.epoch }
    }.distinctUntilChanged()

    /**
     * The screens' loading gate: loading until the first snapshot has completed, unless the sync failed before that:
     * then the screens show their failed state, whose retry asks for a sync. Once complete, a failed
     * sync changes nothing (the index stays on screen).
     */
    val gate: Flow<IndexGate> get() = combine(complete, syncFailed) { complete, failed -> IndexGate(complete, !complete && failed) }
        .distinctUntilChanged()

    /**
     * The Albums tab. [IndexSort.NAME]: `sortKey`, then `id`. Every other sort by its column, newest first, missing values
     * last, ties by `sortKey`, then `id`. RECENT lists only albums started as an album (§5.2 `recent`, BP-CONN-28), each with
     * its last start as [Album.played]. HIGHLIGHTS is Best New, Segno's `sort=highlights` from the index ([IndexDao.albumsByHighlights]).
     * With, for [IndexSort.NAME], its letter sections: the runs of equal `letter` (§5.4 shape). Both come from
     * the same rows of one read, so the runs always cover exactly the list; other sorts have no runs.
     */
    open fun albumList(sort: IndexSort): Flow<AlbumList> = store.observe(*ALBUMS) { db ->
        val dao = db.index()
        // The tile columns only, no `json` decode (ADR-014 §4). Every sort is named in each `when` (no `else`), so a
        // new one must say its query, its mapping and whether it has letter runs.
        val rows = when (sort) {
            IndexSort.NAME -> dao.albumsByName()
            IndexSort.ADDED -> dao.albumsByAdded(-1)
            IndexSort.RELEASED -> dao.albumsByReleased(-1)
            IndexSort.RECENT -> dao.albumsByStarted(-1)
            IndexSort.HIGHLIGHTS -> dao.albumsByHighlights(-1)
        }
        val albums = when (sort) {
            IndexSort.RECENT -> SegnoMapping.startedAlbums(dao, rows)
            IndexSort.NAME, IndexSort.ADDED, IndexSort.RELEASED, IndexSort.HIGHLIGHTS -> SegnoMapping.albums(dao, rows)
        }
        AlbumList(albums, when (sort) {
            IndexSort.NAME -> letterRuns(rows.map { it.letter })
            IndexSort.ADDED, IndexSort.RELEASED, IndexSort.RECENT, IndexSort.HIGHLIGHTS -> emptyList()
        })
    }

    /**
     * The Artists tab: album artists only (rows in `idx_album_artists`), by `sortKey`, then `id`, with its letter runs,
     * from the same rows of one read (as [albumList]).
     */
    fun artistList(): Flow<ArtistList> = store.observe(*ARTISTS) { db ->
        val rows = db.index().albumArtists()
        ArtistList(rows.map(SegnoMapping::artist), letterRuns(rows.map { it.letter }))
    }

    /** The Playlists tab and Home's Playlists shelf: by name (case-insensitive, as the app ordered them), then id. */
    fun playlists(): Flow<List<Playlist>> = store.observe(*PLAYLISTS) { db -> playlistsOf(db) }

    /**
     * Home: Recently Added, Recently Played, Continue Listening, Best New, Playlists. Recently Played (BP-CONN-28)
     * is every album started as an album, the last start first, each with its open point (progress); Continue Listening
     * the open points ([continueItems]); Best New the HIGHLIGHTS order (BP-LIST-02). [IndexHome.played] is the last played
     * albums (plays) for the Artists tab's faces (N-1). Recently Played reads [recentLimit] (Home asks for enough to fill
     * its pages), Best New [bestNewLimit], the rest [limit].
     */
    fun home(limit: Int = HOME_LIMIT, recentLimit: Int = limit, bestNewLimit: Int = limit): Flow<IndexHome> =
        store.observe(*(ALBUMS + PLAYLISTS + RESUME)) { db ->
            val dao = db.index()
            IndexHome(SegnoMapping.albums(dao, dao.albumsByAdded(limit)),
                SegnoMapping.withPoints(dao, SegnoMapping.startedAlbums(dao, dao.albumsByStarted(recentLimit))), playlistsOf(db),
                SegnoMapping.albums(dao, dao.albumsByPlayed(limit)), continueItems(dao),
                SegnoMapping.albums(dao, dao.albumsByHighlights(bestNewLimit)))
        }

    /**
     * BP-CONN-28: the car's Continue (each album with its resume song) and Recently Played (album
     * ids, last start first, at most [recentLimit]) as they stand. They move with ordinary feed pages and live resume
     * events, which [treeMark] does not follow, so the car reloads those two shelves on a change of this.
     */
    fun carShelves(recentLimit: Int): Flow<CarShelves> = store.observe(*(ALBUMS + RESUME)) { db ->
        val dao = db.index()
        CarShelves(dao.continueListening(ALBUM_RESUME_SHELF_LIMIT).map { it.albumId to it.songId },
            dao.albumsByStarted(recentLimit).map { it.id })
    }.distinctUntilChanged()

    /**
     * The album page: its visible songs (`idx_songs`) by disc, track, then title, and the album's own resume point
     * (`idx_resume`, §4.5/§8, wide-layouts §2) as [Album.resume], whatever its age (Continue Listening holds only the newest 20).
     * No point: [Album.resume] null. Null when the album is not in the index. Distinct: a point of another album moving
     * (every live `resume.updated`) does not redraw this page.
     */
    open fun album(id: String): Flow<AlbumPage?> = store.observe("idx_albums", "idx_songs", *RESUME) { db ->
        val dao = db.index()
        dao.album(id)?.let { row -> AlbumPage(resumed(dao, id, row), dao.albumSongs(id).map(::toSong)) }
    }.distinctUntilChanged()

    /** The playlist page: the stored `songIds` joined with `idx_songs` (a hidden song is left out), in position order. */
    fun playlist(id: String): Flow<PlaylistPage?> = store.observe("idx_playlists", "idx_playlist_songs", "idx_songs") { db ->
        db.index().playlist(id)?.let { json -> PlaylistPage(toPlaylist(json), db.index().playlistSongs(id).map(::toSong)) }
    }

    /**
     * The artist page: the stored `include=albums` order (albums still in the index), then the artist's other albums: its
     * own (`idx_album_artists`), then those it only appears on (`idx_song_artists`), each by `sortKey`, then `id`
     * (not mixed, as the server groups them). Without a stored order, the second part alone.
     */
    fun artist(id: String): Flow<IndexArtistPage?> = store.observe(*ARTIST_PAGE) { db ->
        val dao = db.index()
        val artist = dao.artist(id)?.let(::toArtist) ?: return@observe null
        val stored = dao.storedArtistAlbums(id)
        val albums = LinkedHashMap<String, Album>()
        val appearsOn = HashSet<String>()
        for (row in stored) {
            val album = toAlbum(IdxObjectRow(row.json, row.rating, row.playCount, row.lastPlayedAt))
            if (albums.putIfAbsent(album.id, album) == null && row.appearsOn) appearsOn += album.id
        }
        for (row in dao.ownAlbums(id)) toAlbum(row).let { albums.putIfAbsent(it.id, it) }
        for (row in dao.appearsOnAlbums(id)) toAlbum(row).let { if (albums.putIfAbsent(it.id, it) == null) appearsOn += it.id }
        IndexArtistPage(artist, albums.values.toList(), appearsOn)
    }

    /**
     * §6.7: the accent of [coverId] from the index: `idx_albums.accent`, then `idx_playlists`, then `idx_artists`
     * (by `coverId`), through [SegnoAccent.parse]; null when the index has none for it. IO.
     */
    suspend fun accent(coverId: String): io.github.segno_app.core.accent.AccentPalette? = store.use(null) { db ->
        val index = db.index()
        listOf<suspend (String) -> List<String>>(index::albumAccents, index::playlistAccents, index::artistAccents)
            .firstNotNullOfOrNull { rows -> rows(coverId).firstNotNullOfOrNull { SegnoAccent.parse(it, coverId) } }
    }

    /** Stores the server's discography order ([SegnoClient.artist]) in `idx_artist_albums` with the index [generation]. */
    suspend fun storeArtistOrder(answer: ArtistAlbums, generation: String) {
        val artistId = answer.artist.id
        store.transact { db ->
            db.index().deleteArtistAlbums(artistId)
            db.index().putArtistAlbums(answer.albums.distinctBy { it.album.id }.mapIndexed { i, entry ->
                IdxArtistAlbumRow(artistId, i, entry.album.id, entry.appearsOn, generation)
            })
        }
    }

    /** True when the artist page should ask the server again: nothing stored, or stored for another `generation`. */
    suspend fun needsArtistOrder(artistId: String): Boolean = store.use(true) { db ->
        val stored = db.index().artistOrderGeneration(artistId) ?: return@use true
        stored != db.index().syncState()?.generation
    }

    /**
     * ADR-015 §4: which of [ids] the index has, for the local queue filter; null while the index is
     * not complete, or when it cannot be read (nothing is filtered then). IO.
     */
    /** Segno Connect: the songs of [ids] the index knows (the viewer's live queue, offline too). IO. */
    suspend fun songs(ids: Collection<String>): Map<String, Song> = store.use(emptyMap()) { db ->
        val dao = db.index()
        ids.distinct().chunked(500).flatMap { dao.songsIn(it) }.map(::toSong).associateBy { it.id }
    }

    suspend fun presentSongs(ids: Collection<String>): Set<String>? = store.use(null) { db ->
        val dao = db.index()
        if (dao.complete() != true) return@use null
        ids.distinct().chunked(500).flatMapTo(HashSet()) { dao.presentSongIds(it) }
    }

    /**
     * Album [id] as its tile (Now Playing's header: the release types, the album page's year, the song count and length);
     * null when the index does not know the album. IO.
     */
    suspend fun albumTile(id: String): Album? = store.use(null) { db ->
        db.index().albumTiles(listOf(id)).firstOrNull()?.let { SegnoMapping.album(it) }
    }

    /** The index's `generation` (the last `GET /library`), for [storeArtistOrder]; null before the first sync. */
    suspend fun generation(): String? = store.use(null) { it.index().syncState()?.generation }

    private suspend fun playlistsOf(db: LibraryDatabase): List<Playlist> =
        db.index().playlists().map(::toPlaylist).sortedWith(compareBy({ it.name.lowercase() }, { it.id }))

    companion object {
        const val HOME_LIMIT = 24
        internal val SYNC = arrayOf("idx_sync_state")
        private val ALBUMS = arrayOf("idx_albums")
        private val ARTISTS = arrayOf("idx_artists", "idx_album_artists")
        private val PLAYLISTS = arrayOf("idx_playlists")
        private val RESUME = arrayOf("idx_resume")
        private val ARTIST_PAGE = arrayOf("idx_artists", "idx_albums", "idx_album_artists", "idx_song_artists", "idx_songs", "idx_artist_albums")

        /**
         * Continue Listening (BP-CONN-28, §8): the open album points whose album is in the index, the last moved first, at
         * most [limit]; the tile is the index's album row with its point. Home and the car read it, offline too.
         */
        suspend fun continueItems(dao: IndexDao, limit: Int = ALBUM_RESUME_SHELF_LIMIT): List<AlbumResumeItem> {
            val points = dao.continueListening(limit)
            if (points.isEmpty()) return emptyList()
            val albums = SegnoMapping.albums(dao, dao.albumTiles(points.map { it.albumId })).associateBy { it.id }
            return points.mapNotNull { p ->
                albums[p.albumId]?.let { AlbumResumeItem(it.copy(progress = io.github.segno_app.core.model.AlbumProgress.UNFINISHED,
                    resume = SegnoMapping.resume(p)), p.songId, p.songIndex) }
            }
        }

        /**
         * Album [id]'s [row] with its own resume point (`idx_resume`, wide-layouts §2) as [Album.resume], whatever its age; no
         * point: null. The album page and the car's album ([io.github.segno_app.core.library.IndexTreeSource.getAlbum]) read it.
         */
        internal suspend fun resumed(dao: IndexDao, id: String, row: IdxObjectRow): Album {
            val album = toAlbum(row)
            return dao.resume(id)?.let { album.copy(progress = io.github.segno_app.core.model.AlbumProgress.UNFINISHED, resume = SegnoMapping.resume(it)) }
                ?: album.copy(resume = null)
        }

        private fun user(row: IdxObjectRow) = UserColumns(row.rating, row.playCount, row.lastPlayedAt)
        internal fun toAlbum(row: IdxObjectRow): Album =
            SegnoMapping.album(SegnoMapping.json.decodeFromString(SegnoAlbum.serializer(), row.json), user(row))
        internal fun toSong(row: IdxObjectRow): Song =
            SegnoMapping.song(SegnoMapping.json.decodeFromString(SegnoSong.serializer(), row.json))
        internal fun toArtist(json: String): Artist = SegnoMapping.artist(SegnoMapping.json.decodeFromString(SegnoArtist.serializer(), json))
        internal fun toPlaylist(json: String): Playlist =
            SegnoMapping.playlist(SegnoMapping.json.decodeFromString(SegnoPlaylist.serializer(), json))

        /** The runs of equal letters in list order; a missing letter counts as "#". */
        private fun letterRuns(letters: List<String?>): List<LibrarySection> = letters.map { it ?: "#" }.toLibrarySections()
    }
}

/**
 * §5.2 album sorts the Albums tab offers (ADR-014 §4); RECENT is Recently Played (`recent`, BP-CONN-28), HIGHLIGHTS Best
 * New (`highlights` by `releaseKey`, BP-LIST-02).
 */
enum class IndexSort { NAME, ADDED, RELEASED, RECENT, HIGHLIGHTS }

/** [IndexReader.carShelves]: what the car's Continue and Recently Played show, in order. */
data class CarShelves(val continueListening: List<Pair<String, String>>, val recentlyPlayed: List<String>)

/** The first loading state ([IndexReader.gate]): [failed] only while no snapshot has completed. */
data class IndexGate(val complete: Boolean, val failed: Boolean = false) {
    val loading: Boolean get() = !complete && !failed
}

/** An Albums tab list and its §5.4 letter runs (name order only), read together. */
data class AlbumList(val albums: List<Album>, val runs: List<LibrarySection> = emptyList())

/** The Artists tab list and its §5.4 letter runs, read together. */
data class ArtistList(val artists: List<Artist>, val runs: List<LibrarySection>)

data class IndexHome(
    val recentlyAdded: List<Album> = emptyList(),
    val recentlyPlayed: List<Album> = emptyList(),
    val playlists: List<Playlist> = emptyList(),
    /** N-1: the last played albums (plays, not starts), for the Artists tab's faces only. */
    val played: List<Album> = emptyList(),
    /** BP-CONN-28: Continue Listening from the index's points ([IndexReader.continueItems]). */
    val continueListening: List<AlbumResumeItem> = emptyList(),
    /** BP-LIST-02: Best New, the albums rated 4 or 5 in Segno's `releaseKey` order. */
    val bestNew: List<Album> = emptyList(),
)

/** The artist page; [appearsOn]: the ids of [albums] the artist is only on the tracks of. */
data class IndexArtistPage(val artist: Artist, val albums: List<Album>, val appearsOn: Set<String>)
