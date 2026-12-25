package io.github.segno_app.core.library

import io.github.segno_app.core.library.OfflineIndex.Companion.hide
import io.github.segno_app.core.library.OfflineIndex.Companion.songOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * ADR-014 §5: offline playlists from `idx_playlist_songs JOIN idx_songs` (every playlist in the index carries its
 * `songIds`): kept ("Prefer offline") always shows; else without "Only complete albums" at least one song here,
 * with it at least half and at least [OfflineCatalogue.MIN_PLAYLIST_SONGS]. A hidden song leaves every playlist at once. Library: [OfflineIndex] (pl_1 1 of 3 here, pl_2 3 of 6, pl_3 0 of 1,
 * pl_4 0 of 1 and kept).
 */
class OfflinePlaylistsTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var index: OfflineIndex

    @After fun close() { if (::index.isInitialized) index.close() }

    private suspend fun standard() = OfflineIndex(tmp.root).also { index = it }.standard().also { it.keep("playlist/pl_4", "so_31") }

    private suspend fun shown(completeOnly: Boolean) = index.catalogue().playlists(index.onPhone(), completeOnly)

    @Test(timeout = 30_000) fun everyPlaylistIsKnownAndOneSongHereIsEnoughWithoutCompleteOnly() = runBlocking {
        standard()
        val (lists, counts) = shown(completeOnly = false)
        // By name: Big, Kept, Road. pl_1 was never opened online: the feed's songIds make it known.
        assertEquals(listOf("pl_2", "pl_4", "pl_1"), lists.map { it.id })
        assertEquals(OfflineCatalogue.Count(1, 3), counts["pl_1"])
        assertEquals(OfflineCatalogue.Count(3, 6), counts["pl_2"])
        assertEquals(OfflineCatalogue.Count(0, 1), counts["pl_4"])
        assertNull("nothing of pl_3 here, not kept", counts["pl_3"])
    }

    @Test(timeout = 30_000) fun withCompleteOnlyHalfAndAtLeastThreeOrKept() = runBlocking {
        standard()
        assertEquals(listOf("pl_2", "pl_4"), shown(completeOnly = true).first.map { it.id })
        assertEquals(mapOf("pl_1" to false, "pl_2" to true, "pl_4" to true), index.catalogue().playlistPlaces(index.onPhone()))
    }

    @Test(timeout = 30_000) fun aHiddenSongLeavesEveryPlaylistAtOnceAndComesBack() = runBlocking {
        standard()
        index.change(hide("so_14"))
        assertEquals(OfflineCatalogue.Count(2, 5), shown(completeOnly = false).second["pl_2"])
        assertEquals("2 of 5 is under half: only the kept one", listOf("pl_4"), shown(completeOnly = true).first.map { it.id })
        val (page, count) = index.catalogue().playlist("pl_2", index.onPhone())!!
        assertEquals(listOf("so_11", "so_12", "so_13", "so_31", "so_41"), page.songs.map { it.id })
        assertEquals(OfflineCatalogue.Count(2, 5), count)
        // Back at its stored position (the playlist's songIds still list it).
        index.change(songOf("so_14", "al_1", 4, "Light Four", listOf("ar_n")))
        assertEquals(listOf("so_11", "so_12", "so_14", "so_13", "so_31", "so_41"),
            index.catalogue().playlist("pl_2", index.onPhone())!!.first.songs.map { it.id })
        assertEquals(listOf("pl_2", "pl_4"), shown(completeOnly = true).first.map { it.id })
    }

    @Test(timeout = 30_000) fun thePlaylistPageListsEveryVisibleMemberInOrder() = runBlocking {
        standard()
        val catalogue = index.catalogue()
        val (page, count) = catalogue.playlist("pl_1", index.onPhone())!!
        assertEquals("Road", page.playlist.name)
        assertEquals(listOf("so_11", "so_31", "so_41"), page.songs.map { it.id })
        assertEquals("1 of 3", count.label)
        assertEquals(listOf("so_31"), catalogue.playlist("pl_4", index.onPhone())!!.first.songs.map { it.id })
        assertNull("not shown: no song here, not kept", catalogue.playlist("pl_3", index.onPhone()))
    }

    /** A playlist without a stored cover of its own shows its first song with a stored cover. */
    @Test(timeout = 30_000) fun aPlaylistWithoutAStoredCoverTakesItsFirstStoredSongCover() = runBlocking {
        standard()
        val stored = setOf("cv_al_3")
        assertEquals("cv_al_3", index.catalogue { it in stored }.playlists(index.onPhone()).first.first { it.id == "pl_1" }.coverArt)
        assertNull(index.catalogue { false }.playlists(index.onPhone()).first.first { it.id == "pl_1" }.coverArt)
    }

    /** The car lists the same playlists and plays only what is here. */
    @Test(timeout = 30_000) fun theCarListsTheSamePlaylistsAndQueuesOnlyWhatIsHere() = runBlocking {
        standard()
        val tree = LibraryTree(PhoneTreeSource(index.catalogue(), index.onPhone(), index.playedAt(), completeOnly = true))
        assertEquals(listOf("playlist/pl_2", "playlist/pl_4"), tree.children("playlists", 0, 50)!!.map { it.id })
        assertEquals(listOf("so_11", "so_12", "so_14"), tree.playback("playlist/pl_2")!!.songs.map { it.id })
    }
}
