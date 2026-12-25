package io.github.segno_app.core.library

import io.github.segno_app.core.library.OfflineIndex.Companion.STANDARD
import io.github.segno_app.core.library.OfflineIndex.Companion.hide
import io.github.segno_app.core.library.OfflineIndex.Companion.songOf
import io.github.segno_app.core.segno.FakeSegnoFeed
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.album
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.artist
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.page
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.resume
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.userdata
import io.github.segno_app.core.segno.IndexReader
import io.github.segno_app.core.segno.LibrarySync
import io.github.segno_app.core.model.SearchResults
import io.github.segno_app.core.model.Song
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * ADR-014 §4, §5: Android Auto's [LibraryTree] reads the index, through [IndexTreeSource] (the
 * whole library) and [PhoneTreeSource] (what is on the phone). The A–Z buckets are the runs of equal `letter` in
 * `sortKey` order (§5.4), not a local fold of the name; while `complete` is false the root is empty (S8), and the car's
 * refresh mark ([IndexReader.treeMark]) changes when `complete` turns true and after each sweep. BP-CONN-28: Recently
 * Played is the index's album starts, Continue Listening its resume points (once the server's features are known).
 */
class IndexTreeTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var index: OfflineIndex

    @After fun close() { if (::index.isInitialized) index.close() }

    private fun open() = OfflineIndex(tmp.root).also { index = it }
    private fun tree(limit: Int = 100) = LibraryTree(IndexTreeSource(index.store), limit)
    private suspend fun phoneTree(limit: Int = 100) =
        LibraryTree(PhoneTreeSource(index.catalogue(), index.onPhone(), index.playedAt()), limit)
    private suspend fun LibraryTree.ids(id: String) = children(id, 0, 50)!!.map { it.id }

    // ---- the whole library ----

    @Test(timeout = 30_000) fun theIndexTreeListsTheWholeLibrary() = runBlocking {
        open().snapshot(*STANDARD)
        val tree = tree()
        assertEquals(listOf("home", "djs", "playlists", "queues"), tree.ids("root"))
        assertEquals("no Continue Listening", listOf("home/newest", "home/byYear", "home/recent", "playlists"), tree.ids("home"))
        assertEquals(listOf("track/so_11@album/al_1", "track/so_12@album/al_1", "track/so_13@album/al_1", "track/so_14@album/al_1"),
            tree.ids("album/al_1"))
        assertEquals("by name", listOf("playlist/pl_2", "playlist/pl_3", "playlist/pl_4", "playlist/pl_1"), tree.ids("playlists"))
        assertEquals(listOf("track/so_11@playlist/pl_1", "track/so_31@playlist/pl_1", "track/so_41@playlist/pl_1"), tree.ids("playlist/pl_1"))
        val play = tree.playback("track/so_13@album/al_1")!!
        assertEquals(listOf("so_11", "so_12", "so_13", "so_14"), play.songs.map { it.id })
        assertEquals(2, play.startIndex)
        // A hidden song is gone from its album and every playlist.
        index.change(hide("so_31"))
        assertEquals(listOf("track/so_11@playlist/pl_1", "track/so_41@playlist/pl_1"), tree().ids("playlist/pl_1"))
        assertEquals(listOf("track/so_32@album/al_3"), tree().ids("album/al_3"))
    }

    /** BP-CONN-28: the car's Recently Played is one index read by the last album start; Continue is the index's points. */
    @Test(timeout = 30_000) fun theCarsRecentlyPlayedIsTheLastStartFirstAndContinueTheIndexPoints() = runBlocking {
        open().snapshot(*STANDARD)
        index.change(
            userdata("album:al_3", rating = 0, playCount = 1, lastStartedAt = "2026-12-01T10:00:00.000Z"),
            userdata("album:al_1", rating = 0, playCount = 2, lastStartedAt = "2026-12-03T10:00:00.000Z"),
            userdata("album:al_4", rating = 0, playCount = 1, lastStartedAt = "2026-12-02T10:00:00.000Z"),
            resume("al_3", "so_32", 1, updatedAt = "2026-12-01T10:05:00.000Z"),
            resume("al_2", "so_21", 0, updatedAt = "2026-12-02T09:00:00.000Z"))
        val withoutResume = tree()
        assertEquals("features not known: no Continue", listOf("home/newest", "home/byYear", "home/recent", "playlists"),
            withoutResume.ids("home"))
        assertEquals("the last start first; al_2 has a point but no start", listOf("album/al_1", "album/al_4", "album/al_3"),
            withoutResume.ids("home/recent"))
        val car = LibraryTree(IndexTreeSource(index.store, resumeListed = true), 100)
        assertEquals(listOf("home/newest", "home/byYear", "home/recent", "home/continue", "playlists"), car.ids("home"))
        assertEquals("the newest point first", listOf("continue/al_2@so_21", "continue/al_3@so_32"), car.ids("home/continue"))
        index.change(FakeSegnoFeed.delete("resume", "album:al_2"))
        assertEquals(listOf("continue/al_3@so_32"), car.ids("home/continue"))
    }

    /** wide-layouts §2: the car's Continue starts the resume song at the point the album page reads. */
    @Test(timeout = 30_000) fun theCarsContinueStartsTheResumeSongAtItsSavedPoint() = runBlocking {
        open().snapshot(*STANDARD)
        index.change(resume("al_1", "so_13", 2, positionMs = 69_000))
        val source = IndexTreeSource(index.store, resumeListed = true)
        assertEquals("the car's album carries its point, as the album page's", io.github.segno_app.core.model.AlbumResume("so_13", 2, 69_000, 180_000),
            source.getAlbum("al_1").album.resume)
        val car = LibraryTree(source, 100)
        val play = car.playback("continue/al_1@so_13")!!
        assertEquals(2, play.startIndex); assertEquals(69_000L, play.startPositionMs)
        // The point moved on to the next song since the car listed the row: the row's song starts at 0:00.
        index.change(resume("al_1", "so_14", 3, positionMs = 12_000))
        val moved = car.playback("continue/al_1@so_13")!!
        assertEquals(2, moved.startIndex); assertEquals(0L, moved.startPositionMs)
        assertEquals("a plain album start is 0:00", 0L, car.playback("album/al_1")!!.startPositionMs)
        assertEquals("no point: none", null, source.getAlbum("al_2").album.resume)
    }

    // ---- search (ADR-014 §4) ----

    @Test(timeout = 30_000) fun onlineSearchAsksTheServerAndFallsBackToTheIndex() = runBlocking {
        open().snapshot(*STANDARD)
        val asked = mutableListOf<String>()
        // The server's ranking: Arc Song before Light One (the index's name order would be the other way round).
        val server = IndexTreeSource(index.store, { query, artists, albums, songs ->
            asked += "$query $artists $albums $songs"
            SearchResults(songs = listOf(Song("so_21", "Arc Song"), Song("so_11", "Light One")))
        })
        assertEquals(listOf("so_21", "so_11"), server.search3("song", 2, 3, 4).songs.map { it.id })
        assertEquals("query and limits passed on", listOf("song 2 3 4"), asked)
        // A failure or a server slower than the bound: the index's FTS answers.
        val local = OfflineCatalogue.searchIndex(index.store, "light", { true }, { true }, { true }, 5, 5, 5).songs.map { it.id }
        assertEquals(listOf("so_14", "so_11", "so_13", "so_12"), local)
        val failing = IndexTreeSource(index.store, { _, _, _, _ -> throw java.io.IOException("down") })
        assertEquals(local, failing.search3("light", 5, 5, 5).songs.map { it.id })
        val slow = IndexTreeSource(index.store, { _, _, _, _ -> kotlinx.coroutines.delay(10_000); SearchResults() }, searchMs = 100)
        assertEquals(local, slow.search3("light", 5, 5, 5).songs.map { it.id })
        assertEquals("without a server: the index", local, IndexTreeSource(index.store).search3("light", 5, 5, 5).songs.map { it.id })
    }

    // ---- the incomplete index (S8) ----

    @Test(timeout = 30_000) fun theRootIsEmptyWhileTheIndexIsIncomplete() = runBlocking {
        open()
        val fake = index.fake
        // The snapshot's first page lands, the second fails: rows are there, the index is not complete.
        fake.pages[""] = { page("snapshot", "c_1", true, *STANDARD) }
        assertFalse(LibrarySync(fake.client(), index.store, 500).run())
        index.cachedStandard()
        assertEquals(emptyList<String>(), tree().ids("root"))
        assertEquals(emptyList<String>(), phoneTree().ids("root"))
        fake.pages["c_1"] = { page("changes", "c_2", false) }
        assertTrue(LibrarySync(fake.client(), index.store, 500).run())
        assertEquals(listOf("home", "djs", "playlists", "queues"), tree().ids("root"))
        assertEquals(listOf("home", "djs", "playlists", "queues"), phoneTree().ids("root"))
    }

    @Test(timeout = 30_000) fun theRefreshMarkChangesWhenCompleteTurnsTrueAndAfterEachSweep() = runBlocking {
        open()
        val fake = index.fake
        val reader = IndexReader(index.store)
        assertNull("empty index", reader.treeMark.first())
        fake.pages[""] = { page("snapshot", "c_1", true, *STANDARD) }
        assertFalse(LibrarySync(fake.client(), index.store, 500).run())
        assertNull("snapshot not complete yet", reader.treeMark.first())
        fake.pages["c_1"] = { page("changes", "c_2", false) }
        assertTrue(LibrarySync(fake.client(), index.store, 500).run())
        val first = reader.treeMark.first()
        assertNotNull("complete turned true", first)
        // An ordinary changes page: no sweep, the mark stays.
        fake.pages["c_2"] = { page("changes", "c_3", false, hide("so_41")) }
        assertTrue(LibrarySync(fake.client(), index.store, 500).run())
        assertEquals(first, reader.treeMark.first())
        // 410: a new snapshot runs; after its sweep the mark changes.
        fake.pages["c_3"] = { FakeSegnoFeed.problem(410, "cursor_expired") }
        fake.pages[""] = { page("snapshot", "d_1", true, *STANDARD) }
        assertFalse("the new snapshot's second page fails", LibrarySync(fake.client(), index.store, 500).run())
        assertEquals("no sweep yet: the mark stays", first, reader.treeMark.first())
        fake.pages["d_1"] = { page("changes", "d_2", false) }
        assertTrue(LibrarySync(fake.client(), index.store, 500).run())
        val second = reader.treeMark.first()
        assertNotNull(second)
        assertNotEquals("the sweep changed the mark", first, second)
    }
}
