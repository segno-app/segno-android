package io.github.segno_app.core.plays

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** [PlayTracker.tick] in virtual time; the test samples each state change as ConnectPlayback does. */
@OptIn(ExperimentalCoroutinesApi::class)
class PlayTickTest {
    private val plays = mutableListOf<String>()
    private val tracker = PlayTracker { plays += it.songId }
    private val state = MutableStateFlow<Pair<Boolean, Any?>>(false to null)
    private var song = ""; private var durationMs = 0L; private var startedAt = 0L; private var samples = 0

    private fun TestScope.sample() {
        samples++
        val now = testScheduler.currentTime
        tracker.sample(song, song, durationMs, now - startedAt, state.value.first, 0, now, now)
    }
    /** The player's state changes (a start, a gapless song change, a pause): sampled, then published. */
    private fun TestScope.change(playing: Boolean, id: String, ms: Long) {
        if (id != song) { song = id; durationMs = ms; startedAt = testScheduler.currentTime }
        state.value = playing to id; sample(); runCurrent()
    }

    @Test fun aShortGaplessSongAfterACountedOneIsCounted() = runTest {
        backgroundScope.launch { tracker.tick(state) { sample() } }
        // a (50.4 s) counts at 25.5 s; a tick keyed on play state alone would next land at 45.5 s and 65.5 s, after b ends.
        change(true, "a", 50_400)
        advanceTimeBy(50_400); runCurrent()
        assertEquals("a counted mid-song by the threshold tick", listOf("a"), plays)
        // A 15 s song (90 % = 13.5 s) right after: the song change restarts the tick, which lands 300 ms after its threshold.
        change(true, "b", 15_000)
        advanceTimeBy(15_000); runCurrent()
        change(true, "c", 60_000)
        assertEquals(listOf("a", "b"), plays)
    }

    @Test fun noTickWhilePaused() = runTest {
        backgroundScope.launch { tracker.tick(state) { sample() } }
        change(true, "a", 600_000)
        change(false, "a", 600_000)
        val before = samples
        advanceTimeBy(60 * 60_000L); runCurrent()
        assertEquals(before, samples)
    }
}
