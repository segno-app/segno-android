package io.github.segno_app.android.playback

import io.github.segno_app.core.connectivity.RecoveryPolicy
import io.github.segno_app.core.playback.FakeAudioEngine
import io.github.segno_app.core.playback.PlaybackController
import io.github.segno_app.core.playback.QueueEntry
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

/** Locks only for the first 10 minutes of the wait, then no timed retries (BAT-6b); the callback still resumes. */
@OptIn(ExperimentalCoroutinesApi::class)
class OfflineLockCapTest {
    private val minute = 60_000L

    @Test fun locksReleaseAtTheCapTimedRetriesStopAndTheCallbackResumes() = runTest {
        var online = false
        val engine = FakeAudioEngine()
        val controller = PlaybackController(engine, networkAvailable = { online }, nowMs = { testScheduler.currentTime },
            recoveryPolicy = RecoveryPolicy(lockCapMs = 10 * minute))
        var locks = SessionLocks(false, false)
        val lockChanges = mutableListOf<Pair<Long, SessionLocks>>()
        // Focus is still held from earlier audible playback: the cap must release the locks anyway.
        SessionLockDriver(backgroundScope, controller.state, { true }, { testScheduler.currentTime }) {
            if (it != locks) lockChanges += testScheduler.currentTime to it
            locks = it
        }
        val pings = mutableListOf<Long>()
        val token = UUID.randomUUID()
        val probe = ConnectionProbe(controller, { ConnectionProbe.Session(token) {
            pings += testScheduler.currentTime
            if (!online) throw java.io.IOException("offline")
        } }, { testScheduler.currentTime })
        backgroundScope.launch { probe.run() }  // the service's own loop

        controller.replaceQueue(listOf(QueueEntry("remote")), startPositionMs = 1234)
        runCurrent()
        assertEquals(SessionLocks(wake = true, wifi = true), locks)

        // Fast backoff for the first 10 minutes: probes at 30 s intervals once saturated; locks held to the last ms.
        advanceTimeBy(10 * minute - 1); runCurrent()
        assertEquals(SessionLocks(wake = true, wifi = true), locks)
        // Audit 17: the loop sleeps to each retry: probes exactly on the backoff steps (1, 2, 4, 8, 16, then 30 s), no extra one.
        assertEquals(listOf(1_000L, 3_000L, 7_000L, 15_000L) + generateSequence(31_000L) { it + 30_000 }.takeWhile { it < 10 * minute }, pings)
        advanceTimeBy(1); runCurrent()
        assertEquals(SessionLocks(wake = false, wifi = false), locks)
        assertEquals(listOf(0L to SessionLocks(true, true), 10 * minute to SessionLocks(false, false)), lockChanges)
        assertNotNull(controller.recovery.waiting)

        // BAT-6b: the last fast probe (scheduled before the cap) fails, and then no timed probe runs.
        advanceTimeBy(30_000); runCurrent()
        val asleep = pings.size
        advanceTimeBy(60 * minute); runCurrent()
        assertEquals(asleep, pings.size)
        assertEquals(SessionLocks(false, false), locks)
        assertEquals(2, lockChanges.size)

        // No timer is due, but the network-available callback probes and resumes at once.
        val before = pings.size
        online = true
        controller.networkChanged()
        advanceTimeBy(250); runCurrent()
        assertEquals(before + 1, pings.size)
        assertNull(controller.state.value.waiting)
        assertEquals(1234L, engine.loadCalls.last().startPositionMs)
        assertTrue(engine.loadCalls.last().playWhenReady)
        // Audible playback holds the locks again.
        assertEquals(SessionLocks(wake = true, wifi = true), locks)
    }

    @Test fun aPausedWaitGetsNoProbeUntilPlay() = runTest {
        val controller = PlaybackController(FakeAudioEngine(), networkAvailable = { false }, nowMs = { testScheduler.currentTime })
        val pings = mutableListOf<Long>()
        val probe = ConnectionProbe(controller, { ConnectionProbe.Session(UUID.randomUUID()) {
            pings += testScheduler.currentTime; throw java.io.IOException("offline")
        } }, { testScheduler.currentTime })
        backgroundScope.launch { probe.run() }
        controller.replaceQueue(listOf(QueueEntry("remote")))
        runCurrent()
        assertTrue(controller.state.value.waiting!!.scheduled)
        // BAT-6: paused before the first retry (due at 1 s): nothing is scheduled, so the loop sleeps with no timer.
        controller.pause(); runCurrent()
        advanceTimeBy(10 * minute); runCurrent()
        assertEquals(emptyList<Long>(), pings)
        // Play wakes the loop and probes at once.
        controller.play(); runCurrent()
        assertEquals(listOf(10 * minute), pings)
    }

    @Test fun pausedWaitHoldsNoLocksAndPlayBeforeTheCapKeepsTheOriginalDeadline() = runTest {
        val controller = PlaybackController(FakeAudioEngine(), networkAvailable = { false }, nowMs = { testScheduler.currentTime })
        var locks = SessionLocks(false, false)
        SessionLockDriver(backgroundScope, controller.state, { false }, { testScheduler.currentTime }) { locks = it }
        controller.replaceQueue(listOf(QueueEntry("remote")))
        runCurrent(); assertTrue(locks.wake)
        controller.pause(); runCurrent(); assertFalse(locks.wake)
        advanceTimeBy(4 * minute)
        controller.play(); runCurrent(); assertTrue(locks.wake)
        advanceTimeBy(6 * minute - 1); runCurrent(); assertTrue(locks.wake)
        advanceTimeBy(1); runCurrent(); assertFalse(locks.wake)
    }
}
