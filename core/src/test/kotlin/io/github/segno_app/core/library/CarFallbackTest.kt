package io.github.segno_app.core.library

import io.github.segno_app.core.connectivity.Reachability
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** The car browses the index while the server answers, else the phone's music; the reload pacing. */
class CarFallbackTest {
    private fun state(link: Reachability.Link) = Reachability.State(link, known = true)
    private val online = state(Reachability.Link.ONLINE)

    /** The car browses the phone's music whenever the server can't be reached, the index otherwise. */
    @Test fun browsingReadsThePhoneWhileTheServerCannotBeReached() {
        assertEquals(false, CarFallback.browsePhone(online))
        for (link in listOf(Reachability.Link.UNREACHABLE, Reachability.Link.OFFLINE, Reachability.Link.OFFLINE_CHOSEN))
            assertEquals(link.name, true, CarFallback.browsePhone(state(link)))
    }

    @Test fun aFlappingSourceReloadsAtMostOncePerGapPlusTheTrailingOne() = runTest {
        val switches = kotlinx.coroutines.flow.MutableSharedFlow<Int>(extraBufferCapacity = 64)
        val reloads = mutableListOf<Pair<Long, Int>>()
        val job = launch { with(CarReloads) { switches.atMostEvery(CarReloads.SWITCH_GAP_MS) }.collect { reloads += currentTime to it } }
        switches.subscriptionCount.first { it > 0 }
        // A flaky link: a switch every 300 ms for 12 s.
        for (i in 0..39) { switches.emit(i); delay(300) }
        delay(30_000)
        job.cancel()
        // At once, then one per 10 s window; the last switch (39, at 11.7 s) still arrives at the end of the second window.
        assertEquals(listOf(0L to 0, 10_000L to 33, 20_000L to 39), reloads)
    }
    /** The Queues tab reloads on a new queue list or a change of the current queue, not on other player ticks. */
    @Test fun theQueuesTabReloadsOnANewListOrAnotherCurrentQueue() = runTest {
        val snapshots = kotlinx.coroutines.flow.MutableStateFlow<Any?>("list-1")
        val ticks = kotlinx.coroutines.flow.MutableStateFlow<Any?>(0)
        var current: Pair<String?, Boolean> = "q1" to false
        var reloads = 0
        val job = launch { CarReloads.queuesChanged(snapshots, ticks, { current }).collect { reloads++ } }
        testScheduler.runCurrent()
        assertEquals("the subscribe's own load", 0, reloads)
        ticks.value = 1; testScheduler.runCurrent()
        assertEquals("a player tick with the same queue", 0, reloads)
        current = "q2" to true; ticks.value = 2; testScheduler.runCurrent()
        assertEquals("a row played from the tab: another current queue", 1, reloads)
        current = "q2" to false; ticks.value = 3; testScheduler.runCurrent()
        assertEquals("paused here", 2, reloads)
        snapshots.value = "list-2"; testScheduler.runCurrent()
        assertEquals("a new queue list", 3, reloads)
        job.cancel()
    }
}
