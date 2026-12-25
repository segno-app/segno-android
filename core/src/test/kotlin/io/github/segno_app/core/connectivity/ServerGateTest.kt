package io.github.segno_app.core.connectivity

import io.github.segno_app.core.playback.*
import io.github.segno_app.core.plays.*
import io.github.segno_app.core.segno.SegnoError
import io.github.segno_app.core.sync.LocalQueueCopy
import io.github.segno_app.core.sync.QueueSync
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** No background request without a network; one shared backoff while the server does not answer. */
@OptIn(ExperimentalCoroutinesApi::class)
class ServerGateTest {
    @get:Rule val folder = TemporaryFolder()

    private class Net(value: Boolean) { val online = MutableStateFlow(value) }
    private data class Call(val songIds: List<String>, val atMs: Long)

    /** `POST /plays`; [sent] is every delivered play in order. */
    private class Api(private val now: () -> Long) : PlaysApi {
        val attempts = mutableListOf<Call>()
        val sent = mutableListOf<PendingPlay>()
        var down = false
        override suspend fun upload(clientNowMs: Long, plays: List<PendingPlay>): PlaysAnswer {
            attempts += Call(plays.map { it.songId }, now())
            if (down) throw SegnoError.Network(IOException("down"))
            sent += plays
            return PlaysAnswer(accepted = plays.size)
        }
    }

    private var clockMs = 1_000_000L
    private fun store() = PlaysOutbox(File(folder.root, "plays.json"))
    private fun TestScope.gate(net: Net, skipped: MutableList<ServerGate.Kind> = mutableListOf()) =
        ServerGate(net.online, { testScheduler.currentTime }) { skipped += it }
    private fun TestScope.plays(gate: ServerGate, scope: CoroutineScope = backgroundScope, store: PlaysStore = store()) =
        PlaysCoordinator(scope, store, { clockMs }, StandardTestDispatcher(testScheduler, "IO"), listOf(1_000, 2_000), gate = gate)
    private fun PlaysCoordinator.played(id: String) = onPlay(id, 1, clockMs - 1, clockMs, null)

    @Test fun backoffDoublesFromThirtySecondsToTenMinutesOneStepPerRoundAndResets() = runTest {
        val net = Net(true); val gate = gate(net)
        assertTrue(gate.isOpen()); assertTrue(gate.retriesAllowed)
        val steps = mutableListOf<Long>()
        repeat(8) {
            gate.failed(); steps += gate.backoffMs
            gate.failed()                                       // a second caller in the same round: no extra step
            assertEquals(steps.last(), gate.backoffMs)
            assertFalse(gate.isOpen()); assertFalse(gate.retriesAllowed)
            advanceTimeBy(gate.backoffMs); runCurrent()
            assertTrue(gate.isOpen())
        }
        assertEquals(listOf(30_000L, 60_000, 120_000, 240_000, 480_000, 600_000, 600_000, 600_000), steps)
        gate.reset()                                            // a network change or a server answer
        assertTrue(gate.isOpen()); assertTrue(gate.retriesAllowed)
        gate.failed(); assertEquals("starts again at 30 s", 30_000L, gate.backoffMs)
    }

    @Test fun awaitOpenWakesAtTheBackoffEndOnANetworkAndOnAReset() = runTest {
        val net = Net(false); val gate = gate(net)
        var opened: Long? = null
        fun TestScope.await() = backgroundScope.launch { gate.awaitOpen(); opened = testScheduler.currentTime }.also { opened = null }
        await(); advanceTimeBy(60_000); runCurrent()
        assertNull("offline: closed", opened)
        net.online.value = true; runCurrent()
        assertEquals("a network opens it", 60_000L, opened)
        gate.failed(); await(); advanceTimeBy(29_000); runCurrent()
        assertNull(opened)
        advanceTimeBy(1_100); runCurrent()
        assertEquals("the backoff ended", 90_000L, opened)
        gate.failed(); await(); advanceTimeBy(5_000); runCurrent()
        assertNull(opened)
        gate.reset(); runCurrent()
        assertEquals("a reset opens it at once", 95_100L, opened)
    }

    /**
     * Offline for an hour with track changes, a pause and the screen going on and off: no request of any kind. Back online:
     * one save (the latest snapshot) and every completed play in order with its original time, exactly once.
     */
    /** A reset (or a lost network) between awaitOpen's read of the backoff end and its subscription wakes it. */
    @Test fun awaitOpenDoesNotMissAResetOrALostNetworkRightAfterItReadTheBackoff() = runTest {
        val net = Net(true)
        var inject: (() -> Unit)? = null
        lateinit var gate: ServerGate
        // awaitOpen reads `until`, then the clock: a hook on that clock read lands exactly in the window.
        gate = ServerGate(net.online, { inject?.also { inject = null }?.invoke(); testScheduler.currentTime })
        gate.failed()
        inject = { gate.reset() }
        val start = testScheduler.currentTime
        var woke = -1L
        backgroundScope.launch { gate.awaitOpen(); woke = testScheduler.currentTime - start }
        runCurrent()
        assertEquals("woke on the reset, not after the 30 s step", 0L, woke)

        gate.failed()
        inject = { net.online.value = false }
        woke = -1L
        backgroundScope.launch { gate.awaitOpen(); woke = testScheduler.currentTime - start }
        runCurrent()
        assertEquals("waits for the network", -1L, woke)
        gate.reset(); net.online.value = true; runCurrent()
        assertEquals("woke when the network came back, not at the old step's end", 0L, woke)
    }

    @Test fun offlineHourMakesNoRequestThenAllPlaysInOneUpload() = runTest {
        val net = Net(true); val skipped = mutableListOf<ServerGate.Kind>(); val gate = gate(net, skipped)
        val engine = FakeAudioEngine(); val player = PlaybackController(engine)
        val local = mutableListOf<LocalQueueCopy>()
        var screenOn = true
        val api = Api { testScheduler.currentTime }
        val plays = plays(gate); plays.setSession(PlaysSession("k", api))
        val handoff = QueueSync(player, backgroundScope,
            saveLocal = { local += it }, screenOn = { screenOn }, onSaved = { plays.flushBatch() })
        runCurrent()
        player.replaceQueue((1..20).map { QueueEntry("s$it") }, 0, 0, startsPlaying = true)
        runCurrent(); advanceTimeBy(251); runCurrent()
        assertEquals(1, local.size)
        val localBefore = local.size
        net.online.value = false
        val played = mutableListOf<Pair<String, Long>>()
        for (i in 0 until 12) {                                 // 12 tracks of 5 minutes
            screenOn = i % 3 != 0
            advanceTimeBy(5 * 60_000L); runCurrent()
            clockMs += 300_000; plays.played("s${i + 1}"); played += "s${i + 1}" to clockMs
            engine.position = 0; engine.advance(); runCurrent(); advanceTimeBy(501); runCurrent()
            if (i == 5) { engine.position = 42_000; player.pause(); runCurrent(); advanceTimeBy(60_000); player.play(); runCurrent(); advanceTimeBy(501); runCurrent() }
        }
        assertTrue("no plays upload offline", api.attempts.isEmpty())
        assertTrue("the local copy follows every boundary", local.size >= localBefore + 12)
        assertTrue(ServerGate.Kind.PLAYS in skipped)
        screenOn = false
        net.online.value = true; gate.reset(); runCurrent(); advanceTimeBy(1_000); runCurrent()
        assertEquals(played, api.sent.map { it.songId to it.clientPlayedAt })
        assertEquals("every play in one POST /plays", 1, api.attempts.size)
        advanceTimeBy(60 * 60_000L); runCurrent()
        assertEquals(played.size, api.sent.size)
        assertTrue(store().all().isEmpty())
        handoff.close()
    }

    /** Network back but the server down: the outbox backs off (30 s doubling to 10 min). */
    @Test fun serverDownAfterReconnectBacksOffAndResetsOnNetworkChangeAndServerContact() = runTest {
        val net = Net(true); val gate = gate(net)
        val api = Api { testScheduler.currentTime }.apply { down = true }
        val disk = store()
        disk.record(PendingPlay("p1", "k", "s1", 500, 1), 500)
        val plays = plays(gate, store = disk); plays.setSession(PlaysSession("k", api))
        runCurrent()
        advanceTimeBy(40 * 60_000L); runCurrent()
        val times = api.attempts.map { it.atMs }
        // First round with the per-call retries (0, 1, 3 s), then one attempt per backoff step.
        assertEquals(listOf(0L, 1_000, 3_000), times.take(3))
        val gaps = times.zipWithNext { a, b -> b - a }.drop(2)
        assertEquals(listOf(30_000L, 60_000, 120_000, 240_000, 480_000, 600_000), gaps.take(6))
        assertTrue("capped at 10 min", gaps.drop(5).all { it == 600_000L })
        assertTrue("one request per round while backing off", times.size < 12)
        // A network change resets the backoff: the next attempt is immediate.
        val before = api.attempts.size
        gate.reset(); runCurrent()
        assertEquals(before + 1, api.attempts.size)
        // A server answer (any request) resets it too and the outbox goes out.
        api.down = false
        advanceTimeBy(1_000); runCurrent()                      // per-call retry after a reset
        assertEquals(listOf("s1"), api.sent.map { it.songId })
        assertEquals(0L, gate.backoffMs)
    }

    @Test fun playsCompletedOfflineSurviveProcessDeathAndAreSentAfterRestart() = runTest {
        val net = Net(false); val gate = gate(net)
        val api = Api { testScheduler.currentTime }
        val process = CoroutineScope(backgroundScope.coroutineContext + Job())
        val first = plays(gate, process)
        first.setSession(PlaysSession("k", api))
        for (id in listOf("s1", "s2", "s3")) { clockMs += 200_000; first.played(id); runCurrent() }
        assertTrue(api.attempts.isEmpty())
        process.cancel()                                        // process death while offline
        assertEquals(3, store().all().size)
        val restarted = ServerGate(Net(true).online, { testScheduler.currentTime })
        val second = PlaysCoordinator(backgroundScope, store(), { clockMs }, StandardTestDispatcher(testScheduler, "IO"),
            listOf(1_000, 2_000), gate = restarted)
        second.setSession(PlaysSession("k", api)); runCurrent()
        assertEquals(listOf("s1" to 1_200_000L, "s2" to 1_400_000L, "s3" to 1_600_000L), api.sent.map { it.songId to it.clientPlayedAt })
        assertTrue(store().all().isEmpty())
    }
}
