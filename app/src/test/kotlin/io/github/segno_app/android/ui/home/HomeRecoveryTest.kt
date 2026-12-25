package io.github.segno_app.android.ui.home

import io.github.segno_app.android.ui.library.AlbumSort
import io.github.segno_app.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

/** PF-2 items 2 and 7: no stale Retry on Home once the server answers again. */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeRecoveryTest {
    private fun check(block: suspend TestScope.() -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try { block() } finally { Dispatchers.resetMain() }
    }

    @Test fun networkBackAsksAFailedHomeForASyncAndTheNextReadClearsRetry() = check {
        var syncs = 0
        val recovered = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val shelves = MutableStateFlow(HomeState(loading = false, failed = true))
        val model = HomeViewModel(recovered = recovered, liveShelves = shelves, requestSync = { syncs++ })
        advanceUntilIdle()
        assertTrue(model.state.value.failed)
        recovered.tryEmit(Unit); advanceUntilIdle()
        assertEquals(1, syncs)
        shelves.value = HomeState(albums = listOf(Album("one", "Synthetic")), loading = false); advanceUntilIdle()
        assertFalse(model.state.value.failed)
        assertEquals("one", model.state.value.albums.single().id)
        recovered.tryEmit(Unit); advanceUntilIdle()
        assertEquals("a working Home is left alone", 1, syncs)
    }

    @Test fun shelfHeadingsMapToTheirSortAndPlaylists() {
        assertEquals(AlbumSort.ADDED, HomeList.NEWEST.sort)
        assertEquals("New in Library", HomeList.NEWEST.title)
        assertEquals(AlbumSort.PLAYED, HomeList.RECENTLY_PLAYED.sort)
        assertEquals("Recently Played", HomeList.RECENTLY_PLAYED.title)
        assertEquals("Best New opens Albums sorted by Best New", AlbumSort.BEST_NEW, HomeList.BEST_NEW.sort)
        assertEquals("one name for the shelf and the sort", AlbumSort.BEST_NEW.label, HomeList.BEST_NEW.title)
        assertEquals("Playlists", HomeList.PLAYLISTS.title)
        assertNull(HomeList.PLAYLISTS.sort)
    }
}
