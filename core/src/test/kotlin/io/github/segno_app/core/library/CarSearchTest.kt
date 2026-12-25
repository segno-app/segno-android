package io.github.segno_app.core.library

import io.github.segno_app.core.library.OfflineIndex.Companion.STANDARD
import io.github.segno_app.core.segno.SegnoError
import io.github.segno_app.core.model.SearchResults
import io.github.segno_app.core.model.Song
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * ADR-015 §9 "Car search": a Segno `401` from the car's `/search` reaches the
 * caller (it ends the session) instead of the index's FTS answering; a tapped result whose song is not in the index yet
 * plays from the kept search answer and asks for one sync. The app builds a new [IndexTreeSource] per car request, so the
 * answers live in [CarSearchAnswers] (one per session) and the tap goes through a second tree.
 */
class CarSearchTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var index: OfflineIndex

    @After fun close() { if (::index.isInitialized) index.close() }

    private fun open() = OfflineIndex(tmp.root).also { index = it }

    @Test(timeout = 30_000) fun aSegno401FromSearchReachesTheCaller() = runBlocking {
        open().snapshot(*STANDARD)
        val revoked = IndexTreeSource(index.store, { _, _, _, _ -> throw SegnoError.Problem(401, SegnoError.UNAUTHORIZED) })
        try {
            revoked.search3("light", 5, 5, 5)
            fail("a revoked token must not be answered from the index")
        } catch (e: SegnoError.Problem) {
            assertEquals(401, e.status)
        }
        // Through the car's tree too (LibraryTree.search → libraryCall, which signs out).
        try {
            LibraryTree(revoked, 100).search("light", 0, 20)
            fail("the tree passes the 401 on")
        } catch (e: SegnoError.Problem) {
            assertEquals(401, e.status)
        }
        // Any other failure still falls back to the index.
        val down = IndexTreeSource(index.store, { _, _, _, _ -> throw SegnoError.Problem(503, "unavailable") })
        assertEquals(listOf("so_14", "so_11", "so_13", "so_12"), down.search3("light", 5, 5, 5).songs.map { it.id })
    }

    @Test(timeout = 30_000) fun aResultNotYetInTheIndexPlaysFromTheSearchAnswer() = runBlocking {
        open().snapshot(*STANDARD)
        val answers = CarSearchAnswers()
        var syncs = 0
        val fresh = Song("so_99", "Brand New", album = "Fresh", albumId = "al_9")      // its album is not in the index yet
        val added = Song("so_15", "Light Five", album = "Bright", albumId = "al_1")    // its album is, without this song
        val server: suspend (String, Int, Int, Int) -> SearchResults = { _, _, _, _ -> SearchResults(songs = listOf(fresh, added)) }
        fun tree() = LibraryTree(IndexTreeSource(index.store, server, answers = answers, onUnindexed = { syncs++ }), 100)

        val found = tree().search("new", 0, 20).map { it.id }
        assertEquals(listOf("track/so_99@album/al_9", "track/so_15@album/al_1"), found)

        // The tap is a new car request: a new tree over the same session's answers.
        val play = tree().playback("track/so_99@album/al_9")!!
        assertEquals(listOf("so_99"), play.songs.map { it.id })
        assertEquals(0, play.startIndex)
        val second = tree().playback("track/so_15@album/al_1")!!
        assertEquals(listOf("so_15"), second.songs.map { it.id })
        assertEquals("one sync asked per tap of an unindexed result", 2, syncs)

        // An indexed result still plays its album from that track, and asks for nothing.
        val indexed = tree().playback("track/so_13@album/al_1")!!
        assertEquals(listOf("so_11", "so_12", "so_13", "so_14"), indexed.songs.map { it.id })
        assertEquals(2, syncs)
    }

    @Test(timeout = 30_000) fun anIdNeverAnsweredIsStillNotFound() = runBlocking {
        open().snapshot(*STANDARD)
        val tree = LibraryTree(IndexTreeSource(index.store, answers = CarSearchAnswers()), 100)
        try {
            val request = tree.playback("track/so_77@album/al_7")
            if (request != null) fail("nothing to play for an id no answer named, got ${request.songs.map { it.id }}")
        } catch (_: io.github.segno_app.core.model.LibraryError.NotFound) {
            // as before: the trees' own "missing"
        }
    }
}
