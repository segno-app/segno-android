package io.github.segno_app.core.library

import io.github.segno_app.core.segno.IndexReader
import io.github.segno_app.core.segno.SegnoMapping
import io.github.segno_app.core.model.Album
import io.github.segno_app.core.model.AlbumListPage
import io.github.segno_app.core.model.AlbumListType
import io.github.segno_app.core.model.AlbumPage
import io.github.segno_app.core.model.ArtistPage
import io.github.segno_app.core.model.Playlist
import io.github.segno_app.core.model.PlaylistPage
import io.github.segno_app.core.model.SearchResults
import io.github.segno_app.core.model.Song
import io.github.segno_app.core.segno.SegnoError
import io.github.segno_app.core.model.LibraryError
import io.github.segno_app.store.IdxAlbumTile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/**
 * ADR-014 §4, §5: the car's tree over the whole Segno index (it replaced the server's tree). Lists read the
 * tile columns in Segno's order (`sortKey`, then id) with their §5.4 letters; album and playlist pages decode the stored
 * objects, songs in §5.2 order and playlists through `idx_playlist_songs JOIN idx_songs` (a hidden song is gone at once).
 * Search asks the server ([search], `GET /search`: matching and ranking are Segno's, ADR-014 §4) within [searchMs]; without
 * it, or when it fails or does not answer in time, it runs over the index's FTS tables. A missing item throws
 * [LibraryError.NotFound], as the server's tree did.
 */
class IndexTreeSource(
    private val store: LibraryStore,
    /** §5 `GET /search` (`SegnoClient.search`): query, artist, album and song limits. Null: the index's FTS only. */
    private val search: (suspend (query: String, artistCount: Int, albumCount: Int, songCount: Int) -> SearchResults)? = null,
    private val searchMs: Long = SEARCH_MS,
    /** ADR-015 §9: the session's kept `/search` answers, shared by every tree built for that session. */
    private val answers: CarSearchAnswers? = null,
    /** A search result not yet in the index was asked for (the app asks for a sync). */
    private val onUnindexed: () -> Unit = {},
    /**
     * Home offers Continue Listening, read from the index's points (BP-CONN-28); false without
     * `features.resume`.
     */
    private val resumeListed: Boolean = false,
    /**
     * `GET /autodj/stations` for the station rows on Home; null when the server is offline or does not
     * list `autodj` ([io.github.segno_app.core.sync.PlayMusic.stationsOffered]). A failed read is no rows ([LibraryTree]).
     */
    private val readStations: (suspend () -> List<io.github.segno_app.core.model.Station>)? = null,
    /** The Queues tab's rows (the phone's Queues list); a failed read is no rows ([LibraryTree]). */
    private val readQueues: (suspend () -> List<io.github.segno_app.core.queues.QueueRow>)? = null,
) : TreeSource {
    override suspend fun complete(): Boolean = store.use(false) { it.index().complete() == true }

    override suspend fun stations(): List<io.github.segno_app.core.model.Station> = readStations?.invoke().orEmpty()

    override suspend fun queues(): List<io.github.segno_app.core.queues.QueueRow> = readQueues?.invoke().orEmpty()

    override suspend fun getAlbumList2(size: Int, offset: Int, type: AlbumListType): AlbumListPage {
        val limit = size.coerceAtLeast(0)
        val from = offset.coerceAtLeast(0)
        val albums: List<Album> = store.use(emptyList()) { db ->
            val dao = db.index()
            val rows: List<IdxAlbumTile> = when (type) {
                AlbumListType.NEWEST -> dao.albumsByAdded(limit, from)
                AlbumListType.RECENT_RELEASES -> dao.albumsByReleased(limit, from)
                AlbumListType.RECENTLY_PLAYED -> dao.albumsByStarted(limit, from)
                AlbumListType.ALPHABETICAL -> dao.albumsByName().drop(from).take(limit)
            }
            // BP-CONN-28: Recently Played by the last start, which its albums carry as `played` (the phone's one sorted read).
            if (type == AlbumListType.RECENTLY_PLAYED) SegnoMapping.startedAlbums(dao, rows) else SegnoMapping.albums(dao, rows)
        }
        return AlbumListPage(albums)
    }

    /** The artist's own albums by name (`idx_album_artists`), as the server's artist list was. */
    override suspend fun getArtist(id: String): ArtistPage = store.use(null) { db ->
        val artist = db.index().artistTile(id)?.let(SegnoMapping::artist) ?: return@use null
        val albums = db.index().ownAlbums(id).map { IndexReader.toAlbum(it) }
        ArtistPage(artist, albums)
    } ?: throw LibraryError.NotFound()

    /** The album with its resume point, as the phone's album page reads it (wide-layouts §2: the car's Continue starts there). */
    override suspend fun getAlbum(id: String): AlbumPage = store.use(null) { db ->
        db.index().album(id)?.let { row -> AlbumPage(IndexReader.resumed(db.index(), id, row), db.index().albumSongs(id).map { IndexReader.toSong(it) }) }
    } ?: throw LibraryError.NotFound()

    override suspend fun getPlaylists(): List<Playlist> = store.use(emptyList()) { db ->
        db.index().playlists().map { IndexReader.toPlaylist(it) }.sortedWith(compareBy({ it.name.lowercase() }, { it.id }))
    }

    override suspend fun getPlaylist(id: String): PlaylistPage = store.use(null) { db ->
        db.index().playlist(id)?.let { json -> PlaylistPage(IndexReader.toPlaylist(json), db.index().playlistSongs(id).map { IndexReader.toSong(it) }) }
    } ?: throw LibraryError.NotFound()

    /** BP-CONN-28: the shelf is the index's points, as Home's ([IndexReader.continueItems]). */
    override val continueListening: Boolean get() = resumeListed
    override suspend fun resumeItems(): List<io.github.segno_app.core.segno.AlbumResumeItem> =
        if (!resumeListed) emptyList() else store.use(emptyList()) { db -> IndexReader.continueItems(db.index()) }

    /**
     * ADR-015 §9: a Segno `401` reaches the caller (the car signs out); any other failure or no answer within
     * [searchMs] falls back to the index's FTS. A server answer is kept in [answers] for a later tap.
     */
    override suspend fun search3(query: String, artistCount: Int, albumCount: Int, songCount: Int): SearchResults =
        search?.let { server ->
            withTimeoutOrNull(searchMs) {
                try { server(query, artistCount, albumCount, songCount).also { answers?.keep(it.songs) } }
                catch (e: CancellationException) { throw e }
                catch (e: SegnoError.Problem) { if (e.status == 401) throw e else null }
                catch (e: Exception) { null }
            }
        } ?: OfflineCatalogue.searchIndex(store, query, { true }, { true }, { true }, artistCount, albumCount, songCount)

    override fun searchedSong(songId: String): Song? = answers?.song(songId)

    override fun unindexedPlayed() = onUnindexed()

    companion object {
        /** How long the car's search waits for `GET /search` before the index answers. */
        const val SEARCH_MS = 3_000L
    }
}

/**
 * ADR-015 §9: the songs of the car's recent `/search` answers for one session, so a tapped result whose song is
 * not in the index yet plays from the answer (the stream needs no index row). One per session: the app builds a new
 * [IndexTreeSource] per car request. Bounded: the newest [MAX] songs stay.
 */
class CarSearchAnswers {
    private val songs = object : LinkedHashMap<String, Song>(16, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Song>?) = size > MAX
    }

    @Synchronized fun keep(answer: List<Song>) {
        answer.forEach { songs.remove(it.id); songs[it.id] = it }
    }

    @Synchronized fun song(id: String): Song? = songs[id]

    private companion object {
        const val MAX = 200
    }
}
