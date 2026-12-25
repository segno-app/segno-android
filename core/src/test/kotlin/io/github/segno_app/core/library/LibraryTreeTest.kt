package io.github.segno_app.core.library

import io.github.segno_app.core.model.Album
import io.github.segno_app.core.model.AlbumListPage
import io.github.segno_app.core.model.AlbumListType
import io.github.segno_app.core.model.AlbumPage
import io.github.segno_app.core.model.Artist
import io.github.segno_app.core.model.ArtistPage
import io.github.segno_app.core.model.Playlist
import io.github.segno_app.core.model.PlaylistPage
import io.github.segno_app.core.model.SearchResults
import io.github.segno_app.core.model.Song
import io.github.segno_app.core.model.LibraryError
import io.github.segno_app.core.testing.FakeSegnoServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/**
 * A [TreeSource] over lists in memory (the tree's structure, paging and playback, without a server). [albums] and
 * [artists] are in name order with their letters; [lists] records each `getAlbumList2` call as (offset, size, type).
 */
internal class MemoryTreeSource(
    val albums: List<Lettered<Album>> = emptyList(),
    val songs: Map<String, List<Song>> = emptyMap(),
    val artists: List<Lettered<Artist>> = emptyList(),
    val playlists: List<PlaylistPage> = emptyList(),
    val found: SearchResults = SearchResults(),
    var ready: Boolean = true,
    /** The Continue Listening shelf (the coordinator's items); null: no shelf. */
    val resume: List<io.github.segno_app.core.segno.AlbumResumeItem>? = null,
) : TreeSource {
    val lists = mutableListOf<Triple<Int, Int, AlbumListType>>()
    override suspend fun complete() = ready
    override suspend fun getAlbumList2(size: Int, offset: Int, type: AlbumListType): AlbumListPage {
        lists += Triple(offset, size, type)
        return AlbumListPage(albums.map { it.item }.drop(offset).take(size))
    }
    override suspend fun getArtist(id: String): ArtistPage = artists.firstOrNull { it.item.id == id }?.item
        ?.let { artist -> ArtistPage(artist, albums.map { it.item }.filter { it.artistId == id }) } ?: throw LibraryError.NotFound()
    override suspend fun getAlbum(id: String): AlbumPage = albums.firstOrNull { it.item.id == id }?.item
        ?.let { AlbumPage(it, songs[id].orEmpty()) } ?: throw LibraryError.NotFound()
    override suspend fun getPlaylists(): List<Playlist> = playlists.map { it.playlist }
    override suspend fun getPlaylist(id: String): PlaylistPage = playlists.firstOrNull { it.playlist.id == id } ?: throw LibraryError.NotFound()
    override val continueListening get() = resume != null
    override suspend fun resumeItems() = resume.orEmpty()
    override suspend fun search3(query: String, artistCount: Int, albumCount: Int, songCount: Int) =
        if (query.isBlank() || query.trim() != "synthetic") SearchResults() else found

    companion object {
        /** The synthetic library: album-1 (track-1, track-2), album-2 (track-3, no cover), artist-1, playlist-1 (track-1, track-3). */
        fun synthetic(): MemoryTreeSource {
            val a1 = Album("album-1", "Signal", artist = "Synthetic Artist", artistId = "artist-1", coverId = "album-1")
            val a2 = Album("album-2", "Static", artist = "Synthetic Artist", artistId = "artist-1")
            val t1 = Song("track-1", "One", albumId = "album-1", coverId = "album-1", artist = "Synthetic Artist", track = 1)
            val t2 = Song("track-2", "Two", albumId = "album-1", coverId = "album-1", artist = "Synthetic Artist", track = 2)
            val t3 = Song("track-3", "Three", albumId = "album-2", artist = "Synthetic Artist", track = 1)
            return MemoryTreeSource(listOf(Lettered(a1, "S"), Lettered(a2, "S")), mapOf("album-1" to listOf(t1, t2), "album-2" to listOf(t3)),
                listOf(Lettered(Artist("artist-1", "Synthetic Artist", 2), "S")),
                listOf(PlaylistPage(Playlist("playlist-1", "Mix", songCount = 2), listOf(t1, t3))),
                SearchResults(listOf(Artist("artist-1", "Synthetic Artist")), listOf(a1, a2), listOf(t1)))
        }

        /** [names] lettered by their first letter ("#" for anything else), in that order. */
        fun lettered(albums: List<Album>) = albums.map { Lettered(it, letterOf(it.name)) }
        fun letterOf(name: String) = name.firstOrNull()?.uppercaseChar()?.takeIf { it in 'A'..'Z' }?.toString() ?: "#"
    }
}

class LibraryTreeTest {
    private fun <T> withTree(block: suspend (LibraryTree) -> T): T = runBlocking { block(LibraryTree(MemoryTreeSource.synthetic())) }

    @Test fun rootHasFourTabsAndHomeHasTheMacShelves() = withTree { tree ->
        // The tabs themselves are CarTabsTreeTest's.
        assertEquals(listOf("home", "djs", "playlists", "queues"), tree.children("root", 0, 50)!!.map { it.id })
        // A source without a resume shelf (the phone's music) has no Continue Listening; its node ids still resolve.
        assertEquals(listOf("Recently Added", "Recent Releases", "Recently Played", "Playlists"),
            tree.children("home", 0, 50)!!.map { it.title })
        assertEquals(listOf("home/newest", "home/byYear", "home/recent", "playlists"),
            tree.children("home", 0, 50)!!.map { it.id })
        assertTrue(tree.children("root", 0, 50)!!.all { it.browsable && !it.playable })
    }

    @Test fun albumsAreBrowsableOnlyAndTracksAreLeaves() = withTree { tree ->
        val albums = tree.children("home/newest", 0, 50)!!
        assertEquals(listOf("album/album-1", "album/album-2"), albums.map { it.id })
        // Android Auto plays playable items on tap: albums must open their track list.
        assertTrue(albums.all { it.browsable && !it.playable && it.kind == LibraryNode.Kind.ALBUM })
        assertEquals("Synthetic Artist", albums[0].subtitle)
        assertEquals("album-1", albums[0].artworkId)
        val tracks = tree.children("album/album-1", 0, 50)!!
        assertEquals(listOf("track/track-1@album/album-1", "track/track-2@album/album-1"), tracks.map { it.id })
        assertTrue(tracks.all { it.playable && !it.browsable })
        assertNull(tree.children("track/track-1@album/album-1", 0, 50))
        assertNull(tree.children("nonsense", 0, 50))
    }

    @Test fun nodesWithoutACoverCarryNoArtworkId() = withTree { tree ->
        val albums = tree.children("home/newest", 0, 50)!!.associateBy { it.id }
        assertEquals("album-1", albums["album/album-1"]!!.artworkId)
        // Android Auto then shows its own default: no artwork URI is built for a null id.
        assertNull(albums["album/album-2"]!!.artworkId)
        assertNull(tree.item("album/album-2")!!.artworkId)
        assertTrue(tree.children("album/album-2", 0, 50)!!.all { it.artworkId == null })
        assertTrue(tree.children("album/album-1", 0, 50)!!.all { it.artworkId == "album-1" })
        val playlist = tree.children("playlist/playlist-1", 0, 50)!!.associateBy { it.song!!.id }
        assertEquals("album-1", playlist["track-1"]!!.artworkId)
        assertNull(playlist["track-3"]!!.artworkId)
    }

    @Test fun artistsLeadToAlbums() = withTree { tree ->
        val artist = tree.item("artist/artist-1")!!
        assertTrue(artist.browsable && !artist.playable)
        assertEquals(setOf("album/album-1", "album/album-2"), tree.children(artist.id, 0, 50)!!.map { it.id }.toSet())
    }

    @Test fun playlistsListTheirTracks() = withTree { tree ->
        val playlist = tree.children("playlists", 0, 50)!!.single()
        assertEquals("playlist/playlist-1", playlist.id)
        assertEquals("2 songs", playlist.subtitle)
        assertEquals(listOf("track/track-1@playlist/playlist-1", "track/track-3@playlist/playlist-1"),
            tree.children(playlist.id, 0, 50)!!.map { it.id })
        // No resume shelf: an empty Continue Listening for a car that still holds its id.
        assertEquals(emptyList<LibraryNode>(), tree.children("home/continue", 0, 50))
    }

    /** The car's Continue shelf is the coordinator's items, `continue/{albumId}@{resumeSongId}`. */
    @Test fun theContinueShelfListsTheResumeItemsAndPlaysFromTheResumeTrack() = runBlocking {
        val base = MemoryTreeSource.synthetic()
        val album = base.albums.first().item
        val source = MemoryTreeSource(base.albums, base.songs, base.artists, base.playlists,
            resume = listOf(io.github.segno_app.core.segno.AlbumResumeItem(album, "track-2", 1)))
        val tree = LibraryTree(source)
        assertTrue(tree.children("home", 0, 50)!!.any { it.id == "home/continue" })
        val shelf = tree.children("home/continue", 0, 50)!!
        assertEquals(listOf("continue/album-1@track-2"), shelf.map { it.id })
        assertEquals(LibraryNode.Kind.RESUME, shelf.single().kind)
        assertEquals(1, tree.playback(shelf.single().id)!!.startIndex)
    }

    @Test fun clientSidePagingSlicesAndPastTheEndIsEmpty() = withTree { tree ->
        assertEquals(listOf("home", "djs"), tree.children("root", 0, 2)!!.map { it.id })
        assertEquals(listOf("playlists", "queues"), tree.children("root", 1, 2)!!.map { it.id })
        assertEquals(emptyList<String>(), tree.children("root", 2, 2)!!.map { it.id })
        assertEquals(listOf("track/track-2@album/album-1"), tree.children("album/album-1", 1, 1)!!.map { it.id })
        // Negative pages and absurd sizes are clamped, never thrown.
        assertEquals(4, tree.children("root", -3, Int.MAX_VALUE)!!.size)
    }

    @Test fun shelfPagingForwardsOffsetSizeAndType() = runBlocking {
        val source = MemoryTreeSource(MemoryTreeSource.lettered((0 until 200).map { Album("a$it", "A $it") }))
        val tree = LibraryTree(source)
        for ((id, type) in listOf("home/newest" to AlbumListType.NEWEST, "home/byYear" to AlbumListType.RECENT_RELEASES,
            "home/recent" to AlbumListType.RECENTLY_PLAYED)) {
            source.lists.clear()
            assertEquals(listOf("album/a75"), tree.children(id, 3, 25)!!.map { it.id }.take(1))
            assertEquals(listOf(Triple(75, 25, type)), source.lists)
        }
    }

    @Test fun playingATrackQueuesItsContainerFromThatTrack() = withTree { tree ->
        val album = tree.playback("track/track-2@album/album-1")!!
        assertEquals(listOf("track-1", "track-2"), album.songs.map { it.id })
        assertEquals(1, album.startIndex)
        assertEquals("album-1", album.album!!.id)
        assertNull(album.continuationAlbumId)
        val playlist = tree.playback("track/track-3@playlist/playlist-1")!!
        assertEquals(listOf("track-1", "track-3"), playlist.songs.map { it.id })
        assertEquals(1, playlist.startIndex)
        assertNull(playlist.album)
        assertEquals(0, tree.playback("album/album-2")!!.startIndex)
        assertEquals(2, tree.playback("playlist/playlist-1")!!.songs.size)
        assertNull(tree.playback("track/track-9@album/album-1"))
        assertNull(tree.playback("track/malformed"))
        assertNull(tree.playback("artist/artist-1"))
    }

    @Test fun continueListeningResumesTheSavedTrackWithAnExplicitContinuationHint() = withTree { tree ->
        val resume = tree.playback("continue/album-1@track-2")!!
        assertEquals(listOf("track-1", "track-2"), resume.songs.map { it.id })
        assertEquals(1, resume.startIndex)
        assertEquals("album-1", resume.continuationAlbumId)
        assertEquals(0, tree.playback("continue/album-1@missing")!!.startIndex)
    }

    @Test fun searchReturnsAlbumsSongsAndArtistsAndPages() = withTree { tree ->
        val results = tree.search("synthetic", 0, 50)
        assertEquals(listOf("album/album-1", "album/album-2", "track/track-1@album/album-1", "artist/artist-1"), results.map { it.id })
        assertEquals(listOf("album/album-2"), tree.search("synthetic", 1, 1).map { it.id })
        assertTrue(tree.search("zzz", 0, 50).isEmpty())
        assertTrue(tree.search("  ", 0, 50).isEmpty())
    }

    @Test fun itemLookupResolvesEveryIdKind() = withTree { tree ->
        for (id in listOf("root", "home", "home/continue", "album/album-1", "artist/artist-1",
            "playlist/playlist-1", "track/track-2@album/album-1", "continue/album-1@track-2")) {
            assertEquals(id, tree.item(id)!!.id)
        }
        assertNull(tree.item("mystery"))
        assertNull(tree.item("playlist/nope"))
        assertTrue(LibraryTree.isTreeId("track/x@album/y"))
        assertFalse(LibraryTree.isTreeId("song/x"))
    }
    @Test fun largePagesPreserveOffsetsAndSplitRequestsAt500() = runBlocking {
        val source = MemoryTreeSource(MemoryTreeSource.lettered((0 until 2250).map { Album("a$it", "Album $it") }))
        val tree = LibraryTree(source)
        val page = tree.children("home/newest", 1, 1000)!!
        assertEquals(1000, page.size)
        assertEquals("album/a1000", page.first().id)
        assertEquals("album/a1999", page.last().id)
        assertEquals(listOf(1000 to 500, 1500 to 500), source.lists.map { it.first to it.second })
        source.lists.clear()
        val tail = tree.children("home/newest", 2, 1000)!!
        assertEquals(250, tail.size)
        assertEquals(listOf(2000 to 500), source.lists.map { it.first to it.second })
        assertTrue(tree.children("home/newest", Int.MAX_VALUE, 1000)!!.isEmpty())
        val visited = mutableListOf<String>()
        var parent = "home/newest"
        repeat(23) {
            val nodes = tree.children(parent, 0, Int.MAX_VALUE)!!
            assertTrue(nodes.size <= 101)
            visited += nodes.filter { it.kind != LibraryNode.Kind.FOLDER }.map { it.id }
            nodes.lastOrNull()?.takeIf { it.kind == LibraryNode.Kind.FOLDER }?.let {
                assertEquals(it.id, tree.item(it.id)!!.id)
                parent = it.id
            }
        }
        assertEquals((0 until 2250).map { "album/a$it" }, visited)
    }

    @Test fun largePlaylistsRemainReachableAndUseRequestedOffsets() = runBlocking {
        val songs = (0 until 1200).map { Song("s$it", "Song $it") }
        val tree = LibraryTree(MemoryTreeSource(playlists = listOf(PlaylistPage(Playlist("p", "Mix"), songs))))
        val modern = tree.children("playlist/p", 1, 1000)!!
        assertEquals(200, modern.size)
        assertTrue(modern.first().id.contains("1000"))
        val leaves = mutableListOf<LibraryNode>()
        var id = "playlist/p"
        repeat(12) {
            val nodes = tree.children(id, 0, Int.MAX_VALUE)!!
            assertTrue(nodes.size <= 101)
            leaves += nodes.filter { it.kind != LibraryNode.Kind.FOLDER }
            nodes.lastOrNull()?.takeIf { it.kind == LibraryNode.Kind.FOLDER }?.let { id = it.id }
        }
        assertEquals(1200, leaves.map { it.id }.distinct().size)
    }
}
