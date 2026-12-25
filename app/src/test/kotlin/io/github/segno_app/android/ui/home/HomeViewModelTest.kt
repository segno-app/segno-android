package io.github.segno_app.android.ui.home

import io.github.segno_app.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

/**
 * Home's state: the index's shelves with the live queue's playing album, which leaves the big cover and
 * the wall; Best New is one of those shelves (BP-LIST-02). Synthetic ids only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest {
    private fun check(block: suspend TestScope.() -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try { block() } finally { Dispatchers.resetMain() }
    }

    private fun album(id: String) = Album(id, "Synthetic $id", artist = "Synthetic Artist")

    @Test fun thePlayingAlbumComesFromTheLiveQueueAndTheShelvesStay() = check {
        val started = Album("album-1", "Synthetic", progress = AlbumProgress.UNFINISHED, resume = AlbumResume("s2", 1))
        val shelves = MutableStateFlow(HomeState(recentlyPlayed = listOf(started, album("album-2")), played = listOf(album("album-3")), loading = false))
        val playing = MutableStateFlow<String?>(null)
        val model = HomeViewModel(liveShelves = shelves, playingAlbum = playing)
        advanceUntilIdle()
        assertNull(model.state.value.playingAlbumId)
        playing.value = "album-1"; runCurrent()
        assertEquals("album-1", model.state.value.playingAlbumId)
        assertEquals("the list is the index's, untouched", listOf(started, album("album-2")), model.state.value.recentlyPlayed)
        assertEquals(listOf("album-3"), model.state.value.played.map { it.id })
        shelves.value = shelves.value.copy(recentlyPlayed = listOf(album("album-2"), started)); runCurrent()
        assertEquals("a new read keeps the playing album", "album-1", model.state.value.playingAlbumId)
    }

    @Test fun theBigCoverIsTheNewestNotPlayingAlbumAndTheWallTheRestWithoutThePlayingOne() {
        val recent = listOf("a", "b", "c", "d").map(::album)
        assertEquals(HomeTop(album("a"), listOf("b", "c", "d").map(::album)), homeTop(HomeState(recentlyPlayed = recent)))
        assertEquals("the playing newest leaves both", HomeTop(album("b"), listOf("c", "d").map(::album)),
            homeTop(HomeState(recentlyPlayed = recent, playingAlbumId = "a")))
        assertEquals("a playing album further down leaves the wall", HomeTop(album("a"), listOf("b", "d").map(::album)),
            homeTop(HomeState(recentlyPlayed = recent, playingAlbumId = "c")))
        assertEquals("an album not in the list changes nothing", HomeTop(album("a"), listOf("b", "c", "d").map(::album)),
            homeTop(HomeState(recentlyPlayed = recent, playingAlbumId = "z")))
        assertEquals("only the playing album: no top block", HomeTop(null, emptyList()),
            homeTop(HomeState(recentlyPlayed = listOf(album("a")), playingAlbumId = "a")))
    }

    @Test fun homeKeysFollowTheSections() {
        assertEquals("loading: the skeleton sections", listOf("title", "progress", "Recently Played", "New in Library"), homeKeys(HomeState()))
        val full = HomeState(albums = listOf(album("n")), recentlyPlayed = listOf(album("r")), bestNew = listOf(album("b")),
            playlists = listOf(Playlist("p", "Mix")), loading = false)
        assertEquals(listOf("title", "Recently Played", "New in Library", "Best New", "Playlists"), homeKeys(full))
        assertEquals("the playing album alone makes no top block", listOf("title", "New in Library", "Best New", "Playlists"),
            homeKeys(full.copy(playingAlbumId = "r")))
        assertEquals("no Best New, no section", listOf("title", "Recently Played", "New in Library", "Playlists"), homeKeys(full.copy(bestNew = emptyList())))
        assertEquals("Best New only after the first read", listOf("title", "progress", "Recently Played", "New in Library", "Best New"),
            homeKeys(HomeState(bestNew = listOf(album("b")))))
    }

    @Test fun refreshAsksForASyncAndACompletedIndexCountsAnAnswer() = check {
        var syncs = 0
        val shelves = MutableStateFlow(HomeState(loading = true))
        val model = HomeViewModel(liveShelves = shelves, requestSync = { syncs++ })
        advanceUntilIdle()
        assertEquals(0, model.state.value.answers)
        model.refresh()
        assertEquals("no answer while the snapshot runs", 0, model.state.value.answers)
        shelves.value = HomeState(albums = listOf(Album("one", "Synthetic")), loading = false, resumeKnown = true); runCurrent()
        assertEquals(1, model.state.value.answers)
        model.refresh()
        assertEquals("a reload with nothing new is an answer too", 2, model.state.value.answers)
        assertEquals(2, syncs)
        assertTrue(model.state.value.resumeKnown)
    }

    /** BP-LIST-02: Best New is one of the index's shelves, redrawn with every index write; nothing read live. */
    @Test fun bestNewComesFromTheIndexShelvesAndFollowsTheirWrites() = check {
        var syncs = 0
        val shelves = MutableStateFlow(HomeState(bestNew = listOf(album("h1"), album("h2")), loading = false))
        val model = HomeViewModel(liveShelves = shelves, requestSync = { syncs++ })
        advanceUntilIdle()
        assertEquals("the index's order", listOf("h1", "h2"), model.state.value.bestNew.map { it.id })
        shelves.value = shelves.value.copy(bestNew = listOf(album("h3"), album("h1"))); runCurrent()
        assertEquals("a rating written anywhere moves it at once", listOf("h3", "h1"), model.state.value.bestNew.map { it.id })
        model.refresh()
        assertEquals("a refresh asks for a sync and leaves the order", 1, syncs)
        assertEquals(listOf("h3", "h1"), model.state.value.bestNew.map { it.id })
    }
}
