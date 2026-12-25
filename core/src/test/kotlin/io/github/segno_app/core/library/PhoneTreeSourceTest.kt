package io.github.segno_app.core.library

import io.github.segno_app.core.library.OfflineIndex.Companion.hide
import io.github.segno_app.core.model.LibraryError
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * ADR-014 §5: the car's tree from the phone ([PhoneTreeSource] over [OfflineCatalogue]), from the index plus
 * `cache_tracks`. Continue Listening is absent. Library: [OfflineIndex] (on the phone: al_1 3 of 4,
 * al_2 1 of 1, al_3 1 of 2).
 */
class PhoneTreeSourceTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var index: OfflineIndex

    @After fun close() { if (::index.isInitialized) index.close() }

    private suspend fun tree(completeOnly: Boolean = false, setup: suspend (OfflineIndex) -> Unit = {}): LibraryTree {
        if (!::index.isInitialized) index = OfflineIndex(tmp.root).standard()
        setup(index)
        return LibraryTree(PhoneTreeSource(index.catalogue(), index.onPhone(), index.playedAt(), completeOnly))
    }

    private suspend fun LibraryTree.ids(id: String) = children(id, 0, 50)!!.map { it.id }

    @Test(timeout = 30_000) fun rootAndHomeWithoutContinueListening() = runBlocking {
        val tree = tree()
        assertEquals(listOf("home", "djs", "playlists", "queues"), tree.ids("root"))
        assertEquals(listOf("home/newest", "home/byYear", "home/recent", "playlists"), tree.ids("home"))
        assertEquals("a car still holding the shelf's id gets an empty list", emptyList<String>(), tree.ids("home/continue"))
    }

    @Test(timeout = 30_000) fun anArtistListsOnlyItsAlbumsOnThePhone() = runBlocking {
        val tree = tree()
        assertEquals(setOf("album/al_1", "album/al_2"), tree.ids("artist/ar_n").toSet())
    }

    @Test(timeout = 30_000) fun recentlyPlayedComesFromThePhonesPlayDates() = runBlocking {
        assertEquals(listOf("album/al_1", "album/al_3"), tree().ids("home/recent"))
    }

    @Test(timeout = 30_000) fun aPartialAlbumListsItsTracksOnThePhone() = runBlocking {
        val tree = tree()
        assertEquals(listOf("track/so_11@album/al_1", "track/so_12@album/al_1", "track/so_14@album/al_1"), tree.ids("album/al_1"))
        assertThrows(LibraryError.NotFound::class.java) { runBlocking { tree.children("album/al_4", 0, 50) } }
        Unit
    }

    @Test(timeout = 30_000) fun playlistSubtitlesFollowThePhonesOfflineRule() = runBlocking {
        val tree = tree { it.keep("playlist/pl_4", "so_31") }
        val lines = tree.children("playlists", 0, 50)!!.associate { it.id to it.subtitle }
        assertEquals(listOf("playlist/pl_2", "playlist/pl_4", "playlist/pl_1"), lines.keys.toList())
        assertEquals("3 of 6 songs", lines["playlist/pl_2"])
        assertEquals("0 of 1 songs", lines["playlist/pl_4"])
        assertEquals("1 of 3 songs", lines["playlist/pl_1"])
        assertEquals(listOf("track/so_11@playlist/pl_2", "track/so_12@playlist/pl_2", "track/so_14@playlist/pl_2"), tree.ids("playlist/pl_2"))
    }

    @Test(timeout = 30_000) fun playingQueuesOnlyTheSongsOnThePhone() = runBlocking {
        val tree = tree()
        val track = tree.playback("track/so_14@album/al_1")!!
        assertEquals(listOf("so_11", "so_12", "so_14"), track.songs.map { it.id })
        assertEquals(2, track.startIndex)
        assertNull("a track not on the phone starts no queue", tree.playback("track/so_13@album/al_1"))
    }

    @Test(timeout = 30_000) fun aHiddenSongLeavesTheCarsListsAtOnce() = runBlocking {
        val tree = tree { it.change(hide("so_14")) }
        assertEquals(listOf("track/so_11@album/al_1", "track/so_12@album/al_1"), tree.ids("album/al_1"))
        assertEquals(listOf("track/so_11@playlist/pl_2", "track/so_12@playlist/pl_2"), tree.ids("playlist/pl_2"))
        assertTrue(tree.search("four", 0, 50).isEmpty())
    }

    @Test(timeout = 30_000) fun searchFindsOnlyWhatIsOnThePhone() = runBlocking {
        val ids = tree().search("light", 0, 50).map { it.id }
        assertTrue(ids.containsAll(listOf("track/so_11@album/al_1", "track/so_12@album/al_1", "track/so_14@album/al_1")))
        assertTrue(ids.none { it.startsWith("track/so_13@") })
    }

    /** "Complete albums only" in the car (al_2 is the only complete album). */
    @Test(timeout = 30_000) fun completeOnlyHidesPartialAlbumsFromTheLists() = runBlocking {
        val tree = tree(completeOnly = true)
        assertEquals(listOf("album/al_2"), tree.ids("artist/ar_n"))
        assertThrows(LibraryError.NotFound::class.java) { runBlocking { tree.children("artist/ar_z", 0, 50) } }
        // A partial album's page still opens by id.
        assertEquals(listOf("track/so_11@album/al_1", "track/so_12@album/al_1", "track/so_14@album/al_1"), tree.ids("album/al_1"))
    }
}
