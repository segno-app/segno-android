package io.github.segno_app.core.sync

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.github.segno_app.core.library.LibraryStore
import io.github.segno_app.core.playback.FakeAudioEngine
import io.github.segno_app.core.playback.PlaybackController
import io.github.segno_app.core.segno.FakeSegnoFeed
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.album
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.artist
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.page
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.problem
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.song
import io.github.segno_app.core.segno.IndexReader
import io.github.segno_app.core.segno.LibrarySync
import io.github.segno_app.store.LibraryDatabase
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * ADR-015 §4, ADR-014 S5: where the local queue copy becomes the player's queue, the
 * songs a complete index does not have are left out; the saved copy is never rewritten by the filter, and an incomplete
 * index filters nothing. Synthetic ids only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LocalQueueFilterTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun copy(vararg ids: String, current: Int, positionMs: Long) =
        LocalQueueCopy(ids.map { LocalQueueCopy.Entry(it, title = "Song $it") }, current, positionMs)

    // ---- the filter (memory only) ----

    @Test fun missingSongsAreLeftOutAndTheCurrentEntryKeepsItsPosition() {
        val own = copy("a", "b", "c", "d", current = 2, positionMs = 7_000).toOwnQueue(present = setOf("b", "c", "d"))!!
        assertEquals(listOf("b", "c", "d"), own.entries.map { it.songId })
        assertEquals("still on c", 1, own.currentIndex)
        assertEquals(7_000L, own.positionMs)
        assertEquals("the entries keep their metadata", "Song c", own.entries[1].title)
    }

    @Test fun aMissingCurrentEntryMovesToTheNextRemainingOneAtTheStart() {
        val own = copy("a", "b", "c", "d", current = 1, positionMs = 5_000).toOwnQueue(present = setOf("a", "c", "d"))!!
        assertEquals(listOf("a", "c", "d"), own.entries.map { it.songId })
        assertEquals("b went: c is next", 1, own.currentIndex)
        assertEquals("a different song starts from 0", 0L, own.positionMs)
    }

    @Test fun anIncompleteIndexFiltersNothing() {
        val own = copy("a", "b", "c", current = 1, positionMs = 4_321).toOwnQueue(present = null)!!
        assertEquals(listOf("a", "b", "c"), own.entries.map { it.songId })
        assertEquals(1, own.currentIndex)
        assertEquals(4_321L, own.positionMs)
    }

    @Test fun nothingLeftIsNothingToResume() {
        assertNull(copy("a", "b", current = 0, positionMs = 10).toOwnQueue(present = emptySet()))
    }

    @Test fun theSavedFileIsByteIdenticalAfterAFilteredRestore() {
        val store = LocalQueueStore(File(tmp.root, "queue.json"))
        store.write(copy("a", "b", "c", current = 1, positionMs = 2_000))
        val before = store.file.readBytes()
        val own = store.read()!!.toOwnQueue(present = setOf("a", "c"))!!
        assertEquals(listOf("a", "c"), own.entries.map { it.songId })
        assertArrayEquals(before, store.file.readBytes())
    }

    // ---- the coordinator's restore at start ----

    private class Writes { val local = mutableListOf<LocalQueueCopy>() }

    @Test fun aStartRestoresTheFilteredQueueAndWritesNoFilteredCopy() = runTest {
        val saved = copy("a", "gone", "c", current = 2, positionMs = 4_321)
        val player = PlaybackController(FakeAudioEngine())
        val writes = Writes()
        val asked = mutableListOf<Collection<String>>()
        val coordinator = QueueSync(player, backgroundScope,
            saveLocal = { writes.local += it }, loadLocal = { saved },
            presentSongs = { ids -> asked += ids; ids.filter { it != "gone" }.toSet() })
        advanceTimeBy(2_000); runCurrent()
        assertEquals(listOf("a", "c"), player.queue.map { it.songId })
        assertEquals(1, player.currentIndex)
        assertEquals(4_321L, player.positionMs)
        assertEquals(setOf("a", "gone", "c"), asked.single().toSet())
        advanceTimeBy(60_000); runCurrent()
        assertTrue("no filtered copy replaces the saved one: ${writes.local}", writes.local.all { it == saved })
        coordinator.close()
    }

    @Test fun aStartWithAnIncompleteIndexRestoresEverything() = runTest {
        val saved = copy("a", "b", current = 1, positionMs = 100)
        val player = PlaybackController(FakeAudioEngine())
        val coordinator = QueueSync(player, backgroundScope,
            loadLocal = { saved }, presentSongs = { null })
        advanceTimeBy(2_000); runCurrent()
        assertEquals(listOf("a", "b"), player.queue.map { it.songId })
        assertEquals(1, player.currentIndex)
        coordinator.close()
    }

    // ---- which songs the index has ----

    private fun store(): LibraryStore = LibraryStore(File(tmp.root, "library.db"), build = { path ->
        LibraryDatabase.open(Room.databaseBuilder<LibraryDatabase>(path), BundledSQLiteDriver(), Dispatchers.IO)
    })

    @Test fun theIndexAnswersWhichSongsItHasOnlyOnceComplete() = runBlocking {
        val store = store()
        val fake = FakeSegnoFeed()
        try {
            fake.pages[""] = { page("snapshot", "c_1", true, artist("ar_1"), album("al_1", songCount = 2), song("s1", "al_1", 1)) }
            fake.pages["c_1"] = { problem(500, "internal") }
            LibrarySync(fake.client(), store, 500).run()
            val reader = IndexReader(store)
            assertNull("the first snapshot is not complete: no filter", reader.presentSongs(listOf("s1", "s2", "x")))
            fake.pages["c_1"] = { page("changes", "c_2", false, song("s2", "al_1", 2)) }
            assertTrue(LibrarySync(fake.client(), store, 500).run())
            assertEquals(setOf("s1", "s2"), reader.presentSongs(listOf("s1", "s2", "x")))
            assertEquals(emptySet<String>(), reader.presentSongs(emptyList()))
        } finally { store.close(); fake.close() }
    }
}
