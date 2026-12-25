package io.github.segno_app.android.ui.library

import io.github.segno_app.android.ui.album.AlbumViewModel
import io.github.segno_app.android.ui.offline.WayBack
import io.github.segno_app.core.library.LibraryStore
import io.github.segno_app.core.segno.AlbumList
import io.github.segno_app.core.segno.IndexReader
import io.github.segno_app.core.segno.IndexSort
import io.github.segno_app.core.model.Album
import io.github.segno_app.core.model.AlbumPage
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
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
 * The screens' loading gate after a failed first sync and the Albums tab's pause. The index reads are stand-ins (app
 * unit tests have no SQLite driver); [IndexReader.gate] is the real one.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class IndexScreensTest {
    private val store = LibraryStore(File("build/tmp/index-screens-unused.db"), { error("no SQLite in app unit tests") })
    private val syncFailed = MutableStateFlow(false)
    private val complete = MutableStateFlow(false)
    private val list = MutableStateFlow(AlbumList(emptyList()))
    private var following = 0

    private val index = object : IndexReader(store, syncFailed) {
        override val complete: Flow<Boolean> get() = this@IndexScreensTest.complete
        override fun albumList(sort: IndexSort): Flow<AlbumList> =
            list.onStart { following++ }.onCompletion { following-- }
        override fun album(id: String): Flow<AlbumPage?> = flowOf(null)
    }

    @Before fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun reset() { Dispatchers.resetMain(); store.close() }

    @Test fun aFailedFirstSyncShowsTheFailedStateAndRetryAsksForASync() = runTest {
        var syncs = 0
        val model = CollectionViewModel(index, { syncs++; syncFailed.value = false }, UnconfinedTestDispatcher(testScheduler))
        model.albums(AlbumSort.TITLE)
        assertTrue("loading while the first snapshot runs", model.state.value.loading)
        syncFailed.value = true
        assertTrue("the existing failed state", model.state.value.failed)
        assertFalse("no endless skeleton", model.state.value.loading)
        model.albums(AlbumSort.TITLE, refresh = true) // the failed block's retry
        assertEquals(1, syncs)
        assertTrue(model.state.value.loading)
        assertFalse(model.state.value.failed)
        // Once a snapshot completed, a failed sync keeps the index on screen.
        list.value = AlbumList(listOf(Album("one", "One")))
        complete.value = true
        syncFailed.value = true
        assertFalse(model.state.value.failed)
        assertFalse(model.state.value.loading)
        assertEquals("one", model.state.value.albums.single().id)
    }

    @Test fun theAlbumPageShowsTheFailedStateAfterAFailedFirstSync() = runTest {
        val model = AlbumViewModel("one", index) {}
        assertTrue(model.state.value.loading)
        syncFailed.value = true
        assertTrue(model.state.value.failed)
        assertFalse(model.state.value.loading)
    }

    @Test fun leavingTheAlbumsTabStopsFollowingTheIndexAndTheNextVisitKeepsTheList() = runTest {
        val model = CollectionViewModel(index, {}, UnconfinedTestDispatcher(testScheduler))
        list.value = AlbumList(listOf(Album("one", "One")))
        complete.value = true
        model.albums(AlbumSort.TITLE)
        assertEquals(1, following)
        model.pause()
        assertEquals("no reads while hidden", 0, following)
        list.value = AlbumList(listOf(Album("one", "One"), Album("two", "Two")))
        assertEquals(1, model.state.value.albums.size)
        model.albums(AlbumSort.TITLE)
        assertEquals(1, following)
        assertEquals(listOf("one", "two"), model.state.value.albums.map { it.id })
        assertFalse(model.state.value.loading)
    }

    /**
     * The way back from the phone ends on a reload whose sync is a `304` (nothing written, so the
     * index flow emits nothing new). Before the first snapshot completed a reload is no answer.
     */
    @Test fun aReloadWithNothingNewEndsTheWayBack() = runTest {
        var syncs = 0
        val model = CollectionViewModel(index, { syncs++ }, UnconfinedTestDispatcher(testScheduler))
        model.albums(AlbumSort.TITLE)
        model.albums(AlbumSort.TITLE, refresh = true)
        assertEquals("no answer while the first snapshot runs", 0, model.state.value.answers)
        list.value = AlbumList(listOf(Album("one", "One")))
        complete.value = true
        val way = WayBack(phone = true)
        way.update(phone = false, answers = model.state.value.answers) // the link is back
        model.albums(AlbumSort.TITLE, refresh = true) // the way back's reload; its sync is a 304
        assertEquals(2, syncs)
        way.update(phone = false, answers = model.state.value.answers)
        assertFalse("the live list replaces the phone's", way.fromPhone)
        // The same for the album page (the Playlists tab and a playlist page share the Albums path, `follow`).
        val album = AlbumViewModel("one", index) {}
        val albumBefore = album.state.value.answers
        album.refresh()
        assertEquals(albumBefore + 1, album.state.value.answers)
    }
}
