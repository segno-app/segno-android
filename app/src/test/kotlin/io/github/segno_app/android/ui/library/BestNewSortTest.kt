package io.github.segno_app.android.ui.library

import io.github.segno_app.core.library.AlbumSectionKind
import io.github.segno_app.core.library.LibraryStore
import io.github.segno_app.core.model.Album
import io.github.segno_app.core.model.ItemDate
import io.github.segno_app.core.segno.AlbumList
import io.github.segno_app.core.segno.IndexReader
import io.github.segno_app.core.segno.IndexSort
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Best New as an Albums sort (the Mac's `AlbumCollectionKind.highlights`), from the index (BP-LIST-02):
 * the index's HIGHLIGHTS list in its order, under the year it is ordered by, redrawn with every index write. The index
 * reads are stand-ins (app unit tests have no SQLite driver); the order itself is `IndexReaderTest`'s.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BestNewSortTest {
    private val store = LibraryStore(File("build/tmp/best-new-unused.db"), { error("no SQLite in app unit tests") })
    private val complete = MutableStateFlow(true)
    private val highlights = MutableStateFlow(AlbumList(emptyList()))
    private val asked = mutableListOf<IndexSort>()
    private val index = object : IndexReader(store, MutableStateFlow(false)) {
        override val complete: Flow<Boolean> get() = this@BestNewSortTest.complete
        override fun albumList(sort: IndexSort): Flow<AlbumList> {
            asked += sort
            return if (sort == IndexSort.HIGHLIGHTS) highlights else flowOf(AlbumList(emptyList()))
        }
    }

    @Before fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun reset() { Dispatchers.resetMain(); store.close() }

    private fun album(i: Int, year: Int?) = Album("al$i", "Album $i", releaseDate = year?.let { ItemDate(it) })
    /** [total] albums, newest release first (the index's order), [perYear] per year from 2026 down. */
    private fun ordered(total: Int, perYear: Int = 100) = List(total) { album(it, 2026 - it / perYear) }

    @Test fun readsTheIndexsListInItsOrderWithYearSections() = runTest {
        val all = ordered(700)
        highlights.value = AlbumList(all)
        var syncs = 0
        val model = CollectionViewModel(index, { syncs++ }, UnconfinedTestDispatcher(testScheduler))
        model.albums(AlbumSort.BEST_NEW)
        assertEquals("the index's Best New, nothing asked of Segno", listOf(IndexSort.HIGHLIGHTS), asked)
        assertEquals(0, syncs)
        val state = model.state.value
        assertEquals("the index's order, not re-sorted", all.map { it.id }, state.albums.map { it.id })
        assertFalse(state.loading)
        assertEquals("a completed index's read is an answer", 1, state.answers)
        assertEquals(listOf("2026", "2025", "2024", "2023", "2022", "2021", "2020"), state.sections.map { it.label })
        assertEquals(listOf(100, 100, 100, 100, 100, 100, 100), state.sections.map { it.count })
        assertEquals("year sections: caps headings", AlbumSectionKind.HIGHLIGHTS, state.sectionKind)
    }

    @Test fun theYearIsTheOneSegnoOrdersBy() {
        val album = Album("x", "X", year = 2001, originalReleaseDate = ItemDate(1999), releaseDate = ItemDate(2024))
        assertEquals("releaseDate first (§5.2), not the original release", 2024, album.highlightsYear)
        assertEquals(1999, album.copy(releaseDate = null).highlightsYear)
        assertEquals(2001, album.copy(releaseDate = null, originalReleaseDate = null).highlightsYear)
    }

    /** A rating written here or elsewhere reaches the index (feed or own write), and the list follows it live. */
    @Test fun anIndexWriteRedrawsTheListAndARefreshAsksOnlyForASync() = runTest {
        highlights.value = AlbumList(ordered(2))
        var syncs = 0
        val model = CollectionViewModel(index, { syncs++ }, UnconfinedTestDispatcher(testScheduler))
        model.albums(AlbumSort.BEST_NEW)
        highlights.value = AlbumList(ordered(3))
        assertEquals(listOf("al0", "al1", "al2"), model.state.value.albums.map { it.id })
        highlights.value = AlbumList(ordered(3).drop(1))
        assertEquals("an album rated down leaves", listOf("al1", "al2"), model.state.value.albums.map { it.id })
        model.albums(AlbumSort.BEST_NEW, refresh = true)
        assertEquals(1, syncs)
        assertEquals("the same list, followed once", 1, asked.size)
        assertEquals(listOf("al1", "al2"), model.state.value.albums.map { it.id })
    }

    /** Offline or with Segno away, the index still answers: no failed state once a snapshot completed. */
    @Test fun aFailedSyncKeepsTheIndexsList() = runTest {
        highlights.value = AlbumList(ordered(2))
        val failing = object : IndexReader(store, MutableStateFlow(true)) {
            override val complete: Flow<Boolean> get() = this@BestNewSortTest.complete
            override fun albumList(sort: IndexSort): Flow<AlbumList> = highlights
        }
        val model = CollectionViewModel(failing, {}, UnconfinedTestDispatcher(testScheduler))
        model.albums(AlbumSort.BEST_NEW)
        assertFalse(model.state.value.failed)
        assertEquals(2, model.state.value.albums.size)
    }

    @Test fun anotherSortLeavesBestNewAndComesBackWithoutALoadingFlash() = runTest {
        highlights.value = AlbumList(ordered(2))
        val model = CollectionViewModel(index, {}, UnconfinedTestDispatcher(testScheduler))
        model.albums(AlbumSort.BEST_NEW)
        model.albums(AlbumSort.TITLE)
        assertEquals(listOf(IndexSort.HIGHLIGHTS, IndexSort.NAME), asked)
        assertTrue(model.state.value.albums.isEmpty())
        model.albums(AlbumSort.BEST_NEW)
        assertEquals(2, model.state.value.albums.size)
        assertFalse(model.state.value.loading)
    }
}
