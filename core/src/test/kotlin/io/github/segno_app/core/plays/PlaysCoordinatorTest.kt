package io.github.segno_app.core.plays

import io.github.segno_app.core.connectivity.ServerGate
import io.github.segno_app.core.segno.SegnoError
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * ADR-015 §8: PlaysCoordinator. A play
 * Segno could not see ([PlaysCoordinator.onPlay], from PlayTracker) is one outbox entry with its own id; the plays go in
 * batches with the queue keeper's timing; there is no now-playing. Virtual time; the outbox is the real file.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaysCoordinatorTest {
    @get:Rule val folder = TemporaryFolder()
    private var clockMs = 1_800_000_000_000L
    private var elapsed = 0L
    private var quiet = false

    private class Api : PlaysApi {
        val sent = mutableListOf<List<PendingPlay>>()
        var failure: Exception? = null
        var latencyMs = 0L
        var hang = false
        var answer: (List<PendingPlay>) -> PlaysAnswer = { PlaysAnswer(accepted = it.size) }
        var inFlight = 0
        var maxInFlight = 0
        override suspend fun upload(clientNowMs: Long, plays: List<PendingPlay>): PlaysAnswer {
            sent += plays
            inFlight++; maxInFlight = maxOf(maxInFlight, inFlight)
            try {
                if (hang) awaitCancellation()
                if (latencyMs > 0) delay(latencyMs)
                failure?.let { throw it }
                return answer(plays)
            } finally { inFlight-- }
        }
        fun ids() = sent.map { batch -> batch.map { it.playId } }
    }

    private fun outbox() = PlaysOutbox(File(folder.root, "plays.json"))
    private fun TestScope.coordinator(store: PlaysStore = outbox(), scope: CoroutineScope = backgroundScope, gate: ServerGate? = null) =
        PlaysCoordinator(scope, store, { clockMs }, StandardTestDispatcher(testScheduler, "IO"), retryDelays = emptyList(),
            defersSubmissions = { quiet }, batchMaxMs = BATCH_MS, batchPiggybackMs = 5_000, elapsedMs = { elapsed + testScheduler.currentTime },
            gate = gate)
    private fun PlaysCoordinator.played(song: String, playedMs: Long = 214_000, queueId: String? = null) =
        onPlay(song, playedMs, clockMs - playedMs, clockMs, queueId)
    private fun session(api: PlaysApi, answered: () -> Boolean = { true }, batch: () -> Int? = { null },
        onUnauthorized: () -> Unit = {}, onAccepted: () -> Unit = {}) =
        PlaysSession("acct", api, answered, batch, onUnauthorized, onAccepted)
    private fun TestScope.settle() { advanceTimeBy(1_000); runCurrent() }

    @Test fun onePlayIsOneEntryWithItsTimesAndLength() = runTest {
        val api = Api(); val c = coordinator(); c.setSession(session(api)); settle()
        clockMs = 1_800_000_009_000L
        c.played("so_1", playedMs = 214_000); settle()
        val play = api.sent.single().single()
        assertEquals(PendingPlay(play.playId, "acct", "so_1", 1_800_000_009_000L, 214_000, null, 1_800_000_009_000L - 214_000), play)
        assertTrue("answered: the outbox is empty", outbox().all().isEmpty())
    }

    /** §9.2: a play carries the Segno queue it played in; without one it is unchanged (Mac "a play carries the queue it played in"). */
    @Test fun aPlayCarriesTheQueueItPlayedIn() = runTest {
        val api = Api(); val c = coordinator(); c.setSession(session(api)); settle()
        c.played("so_1", queueId = "q_7Hk2"); settle()
        c.played("so_2"); settle()
        assertEquals(listOf("q_7Hk2", null), api.sent.flatten().map { it.queueId })
    }

    @Test fun aRepeatedSongIsTwoPlays() = runTest {
        val api = Api(); val c = coordinator(); c.setSession(session(api)); settle()
        c.played("so_1"); c.played("so_1"); settle()
        assertEquals(2, api.sent.flatten().map { it.playId }.distinct().size)
    }

    @Test fun anUnansweredServerRecordsAndThePlaysWaitUntilItAnswers() = runTest {
        var answered = false
        val api = Api(); val c = coordinator(); c.setSession(session(api, answered = { answered })); settle()
        c.played("so_1"); settle()
        assertTrue("not sent before the server answered", api.sent.isEmpty())
        assertEquals(1, outbox().all().size)
        answered = true
        c.onNetworkAvailable(); settle()
        assertEquals(1, api.sent.size)
        assertTrue(outbox().all().isEmpty())
    }

    @Test fun noSessionRecordsNothing() = runTest {
        val api = Api(); val c = coordinator()
        c.played("so_1"); settle()
        c.setSession(session(api)); settle()
        assertTrue(api.sent.isEmpty())
        assertTrue(outbox().all().isEmpty())
    }

    @Test fun quietPlaysArePersistedAndGoWithTheNextBoundary() = runTest {
        quiet = true
        val api = Api(); val c = coordinator(); c.setSession(session(api)); settle()
        c.played("so_1"); settle()
        assertTrue("screen off and playing: no request of its own", api.sent.isEmpty())
        assertEquals("but persisted at once", 1, outbox().all().size)
        c.flushBatch(); settle()   // onSaved: the local queue write at the track change
        assertEquals(1, api.sent.size)
    }

    /** Repeat-one never changes the index, so no boundary write runs; its plays wait for the batch timer. */
    @Test fun repeatOnePlaysWhileQuietLeaveWithTheBatchTimer() = runTest {
        quiet = true
        val api = Api(); val c = coordinator(); c.setSession(session(api)); settle()
        val start = testScheduler.currentTime
        c.played("so_1"); runCurrent()
        advanceTimeBy(BATCH_MS / 2); c.played("so_1"); runCurrent()
        advanceTimeBy(start + BATCH_MS - 1 - testScheduler.currentTime); runCurrent()
        assertTrue("no 60 s flush, nothing before the timer", api.sent.isEmpty())
        advanceTimeBy(2); runCurrent(); settle()
        assertEquals("both plays in one request", listOf(2), api.sent.map { it.size })
    }

    @Test fun aFlushAskedDuringAFlushRunsOnceMoreAndNeverTwoAtOnce() = runTest {
        val api = Api().apply { latencyMs = 300 }
        val c = coordinator(); c.setSession(session(api)); settle()
        c.played("so_1"); runCurrent()
        advanceTimeBy(100); runCurrent()
        assertEquals("the first upload is in flight", 1, api.sent.size)
        c.played("so_2"); runCurrent()
        c.onNetworkAvailable(); runCurrent()
        advanceTimeBy(2_000); runCurrent()
        assertEquals(listOf(listOf("so_1"), listOf("so_2")), api.sent.map { batch -> batch.map { it.songId } })
        assertEquals(1, api.maxInFlight)
        assertTrue(outbox().all().isEmpty())
    }

    @Test fun aProcessDeathBetweenSendAndAnswerResendsTheSameIds() = runTest {
        val dying = Api().apply { hang = true }
        val process = CoroutineScope(backgroundScope.coroutineContext + Job())
        quiet = true   // both plays persisted first, then one batch
        val first = coordinator(scope = process); first.setSession(session(dying)); settle()
        first.played("so_1"); first.played("so_2"); settle()
        first.flushBatch(); settle()
        assertEquals("sent, never answered", listOf(2), dying.sent.map { it.size })
        process.cancel()   // the process dies with the request open

        quiet = false
        val api = Api()
        val second = coordinator(); second.setSession(session(api))
        advanceTimeBy(10_000); runCurrent()
        assertEquals(dying.ids(), api.ids())
        assertTrue(outbox().all().isEmpty())
    }

    @Test fun a401SignsOutAndKeepsThePlays() = runTest {
        var unauthorized = 0
        val api = Api().apply { failure = SegnoError.Problem(401, SegnoError.UNAUTHORIZED) }
        val c = coordinator(); c.setSession(session(api, onUnauthorized = { unauthorized++ })); settle()
        c.played("so_1"); settle()
        assertEquals(1, unauthorized)
        assertEquals(1, outbox().all().size)
    }

    @Test fun acceptedPlaysAskForALibrarySyncDuplicatesDoNot() = runTest {
        var syncs = 0
        val api = Api()
        val c = coordinator(); c.setSession(session(api, onAccepted = { syncs++ })); settle()
        c.played("so_1"); settle()
        assertEquals(1, syncs)
        api.answer = { PlaysAnswer(duplicates = it.size) }
        c.played("so_2"); settle()
        assertEquals("a replay changes nothing on the server", 1, syncs)
    }

    @Test fun theBatchFollowsPlaysPerUpload() = runTest {
        quiet = true
        val api = Api(); val c = coordinator(); c.setSession(session(api, batch = { 2 })); settle()
        repeat(5) { c.played("so_$it") }; runCurrent()
        c.flushBatch(); settle()
        assertEquals(listOf(2, 2, 1), api.sent.map { it.size })
    }

    @Test fun signOutFlushSendsOnceAndKeepsThePlaysOnFailure() = runTest {
        val store = outbox()
        store.record(PendingPlay("a", "acct", "so_a", clockMs - 2_000, 1), clockMs)
        store.record(PendingPlay("b", "acct", "so_b", clockMs - 1_000, 1), clockMs)
        val api = Api().apply { failure = SegnoError.Network(IOException("down")) }
        quiet = true   // nothing of its own before the sign-out
        val c = coordinator(store); c.setSession(session(api)); settle()
        api.sent.clear()
        c.flushNow()
        assertEquals("one try, no back-off", 1, api.sent.size)
        assertEquals(2, outbox().all().size)
        api.failure = null
        c.flushNow()
        assertTrue(outbox().all().isEmpty())
        assertEquals(listOf("a", "b"), api.sent.last().map { it.playId })
    }

    /**
     * A `422` for one play while the server answers everything else (each answer resets the
     * gate). One POST per batch window, no in-round retries, no gate backoff; after three refusals the batch is dropped
     * and the newer play behind it goes at once.
     */
    @Test fun anAnsweredRefusalWaitsForTheBatchWindowAndIsDroppedAfterThreeTries() = runTest {
        val gate = ServerGate(kotlinx.coroutines.flow.MutableStateFlow(true), { testScheduler.currentTime })
        val logs = mutableListOf<String>()
        val c = PlaysCoordinator(backgroundScope, outbox(), { clockMs }, StandardTestDispatcher(testScheduler, "IO"),
            retryDelays = listOf(1_000, 2_000, 4_000), batchMaxMs = BATCH_MS, elapsedMs = { testScheduler.currentTime },
            gate = gate, log = { logs += it })
        val api = Api().apply {
            answer = { batch -> if (batch.any { it.songId == "so_bad" }) throw SegnoError.Problem(422, "invalid_request") else PlaysAnswer(batch.size) }
        }
        c.setSession(session(api, batch = { 1 })); settle()
        c.played("so_bad"); settle()
        clockMs += 1_000
        c.played("so_good"); settle()
        assertEquals("one POST, no retries in the round", 1, api.sent.size)
        assertEquals("an answer is no failed round", 0L, gate.backoffMs)
        // Nine minutes of other server answers and wake signals: nothing is sent.
        repeat(9) { gate.reset(); c.flushBatch(); c.onNetworkAvailable(); advanceTimeBy(60_000); runCurrent() }
        assertEquals(1, api.sent.size)
        advanceTimeBy(BATCH_MS); runCurrent()
        assertEquals("the second try after the window", 2, api.sent.size)
        assertTrue(logs.isEmpty())
        advanceTimeBy(BATCH_MS); runCurrent()
        assertEquals(listOf("so_bad", "so_bad", "so_bad", "so_good"), api.sent.flatten().map { it.songId })
        assertTrue("dropped, and the newer play delivered", outbox().all().isEmpty())
        assertEquals(1, logs.size)
        assertEquals(0L, gate.backoffMs)
    }

    /** A `5xx` keeps the window but never drops the plays: the server is broken, not the batch. */
    @Test fun aServerErrorWaitsForTheBatchWindowAndNeverDropsThePlays() = runTest {
        val c = coordinator()
        val api = Api().apply { failure = SegnoError.Problem(503, null) }
        c.setSession(session(api)); settle()
        c.played("so_1"); settle()
        repeat(5) { advanceTimeBy(BATCH_MS); runCurrent() }
        assertEquals(6, api.sent.size)
        assertEquals(1, outbox().all().size)
        api.failure = null
        advanceTimeBy(BATCH_MS); runCurrent()
        assertTrue(outbox().all().isEmpty())
    }

    /** §9.4: no now-playing; the gate kind and its battery counter go with it (ADR-015 §8 "Deleted"). */
    @Test fun thereIsNoNowPlaying() {
        assertFalse(ServerGate.Kind.entries.any { it.name == "NOW_PLAYING" })
    }

    private companion object {
        const val BATCH_MS = 10 * 60_000L
    }
}
