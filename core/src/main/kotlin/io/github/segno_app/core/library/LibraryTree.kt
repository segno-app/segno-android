package io.github.segno_app.core.library

import io.github.segno_app.core.model.*

/** Browse-tree node, independent of Media3 so structure and paging are JVM-testable. */
data class LibraryNode(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val artworkId: String? = null,
    val kind: Kind,
    val browsable: Boolean,
    val playable: Boolean,
    /** How a host should lay out this node's children. */
    val childStyle: ChildStyle? = null,
    val song: Song? = null,
) {
    enum class Kind { FOLDER, ALBUM, ARTIST, PLAYLIST, TRACK, RESUME, /** A playable `station/{id}` row (the DJs tab). */ STATION,
        /** A `queue/{id}` row of the Queues tab. */ QUEUE }
    enum class ChildStyle { GRID, LIST }
}

/** What to queue for a playable node. `album` supplies per-queue-entry artwork and rating, as the phone UI does. */
data class PlaybackRequest(
    val songs: List<Song>,
    val startIndex: Int,
    val album: Album? = null,
    val continuationAlbumId: String? = null,
    /** wide-layouts §2: where the song at [startIndex] starts (a Continue row: the album's saved point), else 0:00. */
    val startPositionMs: Long = 0,
)

/**
 * What the browse tree reads: the whole Segno index ([IndexTreeSource]) or the phone's offline catalogue
 * ([PhoneTreeSource]). A missing item throws [LibraryError.NotFound].
 */
interface TreeSource {
    /** ADR-014 S8: false until the index has completed a snapshot once; the car's root is empty until then. */
    suspend fun complete(): Boolean
    /** Home's shelves: [type]'s order, [size] from [offset]. */
    suspend fun getAlbumList2(size: Int, offset: Int, type: AlbumListType): AlbumListPage
    suspend fun getArtist(id: String): ArtistPage
    suspend fun getAlbum(id: String): AlbumPage
    suspend fun getPlaylists(): List<Playlist>
    suspend fun getPlaylist(id: String): PlaylistPage
    suspend fun search3(query: String, artistCount: Int, albumCount: Int, songCount: Int): SearchResults
    /** ADR-015 §9: a song a recent server search named, for a tapped result not in the index yet. */
    fun searchedSong(songId: String): Song? = null
    /** Such a result was played (the app asks the library sync for a run). */
    fun unindexedPlayed() {}
    /**
     * Home offers Continue Listening (Segno's resume points). The phone has none offline, so it hides the shelf, as
     * its Home does.
     */
    val continueListening: Boolean get() = false
    /** The Continue Listening shelf, newest first: the index's album points (BP-CONN-28). */
    suspend fun resumeItems(): List<io.github.segno_app.core.segno.AlbumResumeItem> = emptyList()
    /**
     * The stations the DJs tab lists as playable `station/{id}` rows ("<Name> DJ", "<n> albums"),
     * in the server's order. Only the live tree with `autodj` has any; the phone tree none; a failed read none.
     */
    suspend fun stations(): List<io.github.segno_app.core.model.Station> = emptyList()
    /**
     * The Queues tab: the phone's Queues list rows ([io.github.segno_app.core.queues.QueueWords.rows], last played first).
     * Only the live tree has any; a failed read none.
     */
    suspend fun queues(): List<io.github.segno_app.core.queues.QueueRow> = emptyList()
    /** A playlist's subtitle. */
    fun playlistSongs(playlist: Playlist): String? = playlist.songCount?.let(::songsLine)
}

internal fun songsLine(n: Int) = if (n == 1) "1 song" else "$n songs"

/** Architecture §13. IDs: `home`, `home/{newest,byYear,recent,continue}`, `djs`, `playlists`, `queues`,
 * `artist/{id}`, `album/{id}`, `playlist/{id}`, `track/{songId}@album/{albumId}`, `track/{songId}@playlist/{id}`,
 * `continue/{albumId}@{resumeSongId}`, `station/{id}`, `queue/{id}`. Albums and Artists are not car tabs:
 * their old ids, and the A–Z buckets, are unknown ids. */
class LibraryTree(
    private val client: TreeSource,
    /** Largest list a host may show; a longer list ends in a "More" folder. */
    limit: Int = DEFAULT_LIMIT,
) {
    private val limit = limit.coerceAtLeast(MIN_LIMIT)

    companion object {
        const val ROOT = "root"
        const val HOME = "home"
        const val PLAYLISTS = "playlists"
        /** The DJs tab (station rows) and the Queues tab. */
        const val DJS = "djs"
        const val QUEUES = "queues"
        private const val NEWEST = "home/newest"
        private const val BY_YEAR = "home/byYear"
        const val RECENT = "home/recent"
        const val CONTINUE = "home/continue"
        const val MAX_PAGE_SIZE = 500
        /** The hosts' default list limit, and the smallest a root hint may set. */
        const val DEFAULT_LIMIT = 100
        const val MIN_LIMIT = 10
        private const val CONTINUE_LIMIT = 20
        private const val SEARCH_ARTISTS = 10
        private const val SEARCH_ALBUMS = 20
        private const val SEARCH_SONGS = 40

        /** Items an Auto controller may hand back to the session as playable requests (as opposed to queue items). */
        fun isTreeId(id: String): Boolean = id.startsWith("album/") || id.startsWith("playlist/") ||
            id.startsWith("track/") || id.startsWith("continue/")

        fun trackId(songId: String, containerId: String): String = "track/$songId@$containerId"
        fun albumId(id: String) = "album/$id"
        fun playlistId(id: String) = "playlist/$id"
        fun artistId(id: String) = "artist/$id"
        fun continueId(albumId: String, resumeSongId: String) = "continue/$albumId@$resumeSongId"
        /** A playable station row on Home; the car's play request starts that station. */
        fun stationId(id: String) = "$STATION_PREFIX$id"
        /** The station id of a [stationId] row, else null. */
        fun stationOf(id: String): String? = id.takeIf { it.startsWith(STATION_PREFIX) }?.removePrefix(STATION_PREFIX)?.takeIf { it.isNotEmpty() }
        private const val STATION_PREFIX = "station/"
        /** A Queues tab row; the car's play request opens that queue here. */
        fun queueId(id: String) = "$QUEUE_PREFIX$id"
        /** The queue id of a [queueId] row, else null. */
        fun queueOf(id: String): String? = id.takeIf { it.startsWith(QUEUE_PREFIX) }?.removePrefix(QUEUE_PREFIX)?.takeIf { it.isNotEmpty() }
        private const val QUEUE_PREFIX = "queue/"

        private fun folder(id: String, title: String, style: LibraryNode.ChildStyle?, browsable: Boolean = true) =
            LibraryNode(id, title, kind = LibraryNode.Kind.FOLDER, browsable = browsable, playable = false, childStyle = style)

        val root = folder(ROOT, "Segno", LibraryNode.ChildStyle.LIST)
        /** The four root tabs, in order (Auto shows at most four). */
        val tabs = listOf(
            folder(HOME, "Home", LibraryNode.ChildStyle.LIST),
            folder(DJS, "DJs", LibraryNode.ChildStyle.LIST),
            folder(PLAYLISTS, "Playlists", LibraryNode.ChildStyle.GRID),
            folder(QUEUES, "Queues", LibraryNode.ChildStyle.LIST),
        )
        /** No tabs any more, still served by id (a host may have kept them). */
        /** macOS order (the app has no handoff card). */
        val homeShelves = listOf(
            folder(NEWEST, "Recently Added", LibraryNode.ChildStyle.GRID),
            folder(BY_YEAR, "Recent Releases", LibraryNode.ChildStyle.GRID),
            folder(RECENT, "Recently Played", LibraryNode.ChildStyle.GRID),
            folder(CONTINUE, "Continue Listening", LibraryNode.ChildStyle.GRID),
            folder(PLAYLISTS, "Playlists", LibraryNode.ChildStyle.GRID),
        )
        private val shelfTypes = mapOf(NEWEST to AlbumListType.NEWEST, BY_YEAR to AlbumListType.RECENT_RELEASES,
            RECENT to AlbumListType.RECENTLY_PLAYED)

        private fun page(list: List<LibraryNode>, page: Int, pageSize: Int): List<LibraryNode> {
            val size = pageSize.coerceAtLeast(1)
            return list.drop(offset(page, size)).take(size)
        }
        private fun offset(page: Int, size: Int): Int =
            page.coerceAtLeast(0).toLong().times(size).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    // Albums and playlists are browsable only: Android Auto plays any item flagged playable when it is tapped, even a
    // browsable one, so a playable album could never show its tracks (AA-2, DHU walk). Their tracks play the container
    // from that track; `playback()` still accepts album and playlist ids (voice, resume, other controllers).
    fun albumNode(album: Album) = LibraryNode(albumId(album.id), album.name,
        listOfNotNull(album.artistName.takeIf { it.isNotEmpty() }, album.releaseYear?.toString()).joinToString(" · ").ifEmpty { null },
        album.artworkId, LibraryNode.Kind.ALBUM, browsable = true, playable = false, childStyle = LibraryNode.ChildStyle.LIST)

    fun playlistNode(playlist: Playlist) = LibraryNode(playlistId(playlist.id), playlist.name,
        client.playlistSongs(playlist), playlist.coverArt,
        LibraryNode.Kind.PLAYLIST, browsable = true, playable = false, childStyle = LibraryNode.ChildStyle.LIST)

    private fun artistNode(artist: Artist) = LibraryNode(artistId(artist.id), artist.name,
        artist.albumCount?.let { if (it == 1) "1 album" else "$it albums" }, artist.coverArt,
        LibraryNode.Kind.ARTIST, browsable = true, playable = false, childStyle = LibraryNode.ChildStyle.GRID)

    fun trackNode(song: Song, containerId: String) = LibraryNode(trackId(song.id, containerId), song.title,
        song.artistName.takeIf { it.isNotEmpty() }, song.albumArtworkId, LibraryNode.Kind.TRACK,
        browsable = false, playable = true, song = song)

    private fun stationNode(station: io.github.segno_app.core.model.Station) = LibraryNode(stationId(station.id), "${station.name} DJ",
        if (station.albumCount == 1) "1 album" else "${station.albumCount} albums", null, LibraryNode.Kind.STATION,
        browsable = false, playable = true)

    /** The source's stations; a failed read is none (an empty DJs tab). */
    private suspend fun stations(): List<LibraryNode> = try {
        client.stations().map(::stationNode)
    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { emptyList() }

    /**
     * A Queues tab row as on the phone: the queue's title, its detail line ("Playing on Mac · 31 songs"), the cover
     * it resumes in. Playable only where the phone's row opens the queue ([RowTap.OPEN]): not the current queue, not one
     * another device plays, not offline.
     */
    private fun queueNode(row: io.github.segno_app.core.queues.QueueRow) = LibraryNode(queueId(row.queueId), row.title, row.detail,
        (row.strip.firstOrNull { it.resume } ?: row.strip.firstOrNull())?.coverId, LibraryNode.Kind.QUEUE, browsable = false,
        playable = row.tap == io.github.segno_app.core.queues.RowTap.OPEN)

    private suspend fun queues(): List<LibraryNode> = try {
        client.queues().map(::queueNode)
    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { emptyList() }

    private fun resumeNode(item: io.github.segno_app.core.segno.AlbumResumeItem) = LibraryNode(
        continueId(item.album.id, item.resumeSongId), item.album.name, item.album.artistName.takeIf { it.isNotEmpty() },
        item.album.artworkId, LibraryNode.Kind.RESUME, browsable = false, playable = true)

    /** One node for onGetItem; null when the ID is unknown or no longer exists on the server. */
    suspend fun item(id: String): LibraryNode? = when {
        id == ROOT -> root
        id.startsWith("range/") -> range(id)?.let { folder(id, "More", LibraryNode.ChildStyle.LIST) }
        else -> tabs.find { it.id == id } ?: homeShelves.find { it.id == id } ?: when {
            id.startsWith("album/") -> client.getAlbum(id.removePrefix("album/")).let { albumNode(it.album) }
            id.startsWith("artist/") -> client.getArtist(id.removePrefix("artist/")).let { artistNode(it.artist) }
            id.startsWith("playlist/") -> client.getPlaylists().find { it.id == id.removePrefix("playlist/") }?.let(::playlistNode)
            id.startsWith("track/") -> splitTrack(id)?.let { (songId, container) ->
                playback(id)?.songs?.find { it.id == songId }?.let { trackNode(it, container) }
            }
            id.startsWith("continue/") -> client.getAlbum(id.removePrefix("continue/").substringBeforeLast('@')).let {
                resumeNode(io.github.segno_app.core.segno.AlbumResumeItem(it.album, id.substringAfterLast('@'), 0))
            }
            else -> null
        }
    }

    /** Children for onGetChildren, 0-based `page`. Null means the ID has no children (unknown or a leaf). */
    suspend fun children(id: String, page: Int, pageSize: Int): List<LibraryNode>? {
        val (parent, base) = if (id.startsWith("range/")) range(id) ?: return null else id to 0
        val size = pageSize.coerceAtLeast(1)
        val start = base.toLong() + page.coerceAtLeast(0).toLong() * size
        if (start >= Int.MAX_VALUE) return emptyList()
        // Legacy subscriptions are unpaged. Keep each binder reply bounded, with an explicit way forward.
        val unpaged = size == Int.MAX_VALUE
        val nodes = childrenRange(parent, start.toInt(), if (unpaged) limit + 1 else size) ?: return null
        return if (unpaged && nodes.size > limit) nodes.take(limit) +
            folder("range/${start + limit}/$parent", "More", LibraryNode.ChildStyle.LIST)
        else nodes
    }

    private fun range(id: String): Pair<String, Int>? {
        val parts = id.split('/', limit = 3)
        val start = parts.getOrNull(1)?.toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val parent = parts.getOrNull(2)?.takeIf { it.isNotEmpty() && !it.startsWith("range/") } ?: return null
        return parent to start
    }

    private suspend fun childrenRange(id: String, start: Int, size: Int): List<LibraryNode>? {
        shelfTypes[id]?.let { type ->
            val result = mutableListOf<LibraryNode>()
            while (result.size < size) {
                val next = start.toLong() + result.size
                if (next >= Int.MAX_VALUE) break
                val batchSize = minOf(MAX_PAGE_SIZE, size - result.size, Int.MAX_VALUE - next.toInt())
                val batch = client.getAlbumList2(batchSize, next.toInt(), type).albums
                result += batch.map(::albumNode)
                if (batch.size < batchSize) break
            }
            return result
        }
        val nodes = when {
            // S8: an index without a completed snapshot shows nothing, as the signed-out tree does.
            id == ROOT -> if (client.complete()) tabs else emptyList()
            id == HOME -> if (client.continueListening) homeShelves else homeShelves.filter { it.id != CONTINUE }
            id == DJS -> stations()
            id == QUEUES -> queues()
            id == CONTINUE -> client.resumeItems().take(CONTINUE_LIMIT).map(::resumeNode)
            id == PLAYLISTS -> client.getPlaylists().map(::playlistNode)
            id.startsWith("artist/") -> client.getArtist(id.removePrefix("artist/")).albums.map(::albumNode)
            id.startsWith("album/") -> client.getAlbum(id.removePrefix("album/")).songs.map { trackNode(it, id) }
            id.startsWith("playlist/") -> client.getPlaylist(id.removePrefix("playlist/")).songs.map { trackNode(it, id) }
            else -> return null
        }
        return nodes.drop(start).take(size)
    }

    /** Albums, then songs, then artists; songs play from their album so the queue keeps the canonical album order. */
    suspend fun search(query: String, page: Int, pageSize: Int): List<LibraryNode> {
        val results = client.search3(query, SEARCH_ARTISTS, SEARCH_ALBUMS, SEARCH_SONGS)
        return page(results.albums.map(::albumNode) +
            results.songs.mapNotNull { song -> song.albumId?.takeIf { it.isNotBlank() }?.let { trackNode(song, albumId(it)) } } +
            results.artists.map(::artistNode), page, pageSize)
    }

    /** Selecting a track plays its container from that track; an album or playlist plays from the top. */
    suspend fun playback(id: String): PlaybackRequest? = when {
        id.startsWith("album/") -> client.getAlbum(id.removePrefix("album/")).let { PlaybackRequest(it.songs, 0, it.album) }
        id.startsWith("playlist/") -> client.getPlaylist(id.removePrefix("playlist/")).let { PlaybackRequest(it.songs, 0) }
        id.startsWith("continue/") -> {
            val albumId = id.removePrefix("continue/").substringBeforeLast('@')
            val page = client.getAlbum(albumId)
            val start = page.songs.indexOfFirst { it.id == id.substringAfterLast('@') }.coerceAtLeast(0)
            // wide-layouts §2: the album's point as it stands now; it moved to another song since the row was
            // listed: the row's song starts at 0:00.
            PlaybackRequest(page.songs, start, page.album, continuationAlbumId = albumId,
                startPositionMs = page.album.resume?.startMs(page.songs.getOrNull(start)?.id) ?: 0)
        }
        id.startsWith("track/") -> splitTrack(id)?.let { (songId, container) ->
            when {
                container.startsWith("album/") -> {
                    val albumId = container.removePrefix("album/")
                    // A search result whose album, or whose song within the album, is not in the index yet plays
                    // alone from the kept search answer. Without one, a missing album stays NotFound.
                    val page = try { client.getAlbum(albumId) } catch (e: LibraryError.NotFound) {
                        unindexed(songId, albumId) ?: throw e
                        null
                    }
                    page?.songs?.indexOfFirst { it.id == songId }?.takeIf { it >= 0 }?.let { PlaybackRequest(page.songs, it, page.album) }
                        ?: unindexed(songId, albumId)?.let { song -> PlaybackRequest(listOf(song), 0).also { client.unindexedPlayed() } }
                }
                container.startsWith("playlist/") -> client.getPlaylist(container.removePrefix("playlist/")).let { page ->
                    page.songs.indexOfFirst { it.id == songId }.takeIf { it >= 0 }?.let { PlaybackRequest(page.songs, it) }
                }
                else -> null
            }
        }
        else -> null
    }

    private fun unindexed(songId: String, albumId: String): Song? = client.searchedSong(songId)?.takeIf { it.albumId == albumId }

    /** `track/{songId}@{container}` -> songId to container. */
    private fun splitTrack(id: String): Pair<String, String>? {
        val body = id.removePrefix("track/")
        val at = body.indexOf('@').takeIf { it > 0 && it < body.lastIndex } ?: return null
        return body.substring(0, at) to body.substring(at + 1)
    }
}
