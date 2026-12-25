package io.github.segno_app.core.plays

import io.github.segno_app.core.segno.SegnoError
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * ADR-015 §8 "Sending": one flush of an account's plays, the Mac's rule
 * (`PlaysTests.swift`): a `200` answers every play in the batch; every failure keeps the batch with the same ids; only a
 * `413` retries at once with half the batch.
 */
class PlaysUploadTest {
    @get:Rule val folder = TemporaryFolder()
    private val now = 1_800_000_000_000L
    private fun outbox() = PlaysOutbox(File(folder.root, "plays.json"))
    private fun play(id: String, minutesAgo: Int = 1, account: String = "acct") =
        PendingPlay(id, account, "so_$id", now - minutesAgo * 60_000L, 214_000)

    /** Answers each upload with [answers] in turn (the last one repeats); records the ids of every batch sent. */
    private class Api(vararg val answers: (List<PendingPlay>) -> PlaysAnswer) : PlaysApi {
        val sent = mutableListOf<List<String>>()
        val clientNows = mutableListOf<Long>()
        override suspend fun upload(clientNowMs: Long, plays: List<PendingPlay>): PlaysAnswer {
            sent += plays.map { it.playId }; clientNows += clientNowMs
            return answers[minOf(sent.size - 1, answers.lastIndex)](plays)
        }
    }
    private val ok: (List<PendingPlay>) -> PlaysAnswer = { PlaysAnswer(accepted = it.size) }
    private fun fails(error: Exception): (List<PendingPlay>) -> PlaysAnswer = { throw error }
    private fun status(code: Int, problem: String? = null) = fails(SegnoError.Problem(code, problem))

    private fun flush(box: PlaysStore, api: PlaysApi, batch: Int = 100, account: String = "acct") =
        runBlocking { PlaysUpload.flush(box, api, account, batch) { now } }

    @Test fun anAnsweredBatchLeavesTheOutboxWhateverItSaysPerPlay() {
        val box = outbox()
        listOf("a", "b", "c", "d").forEachIndexed { i, id -> box.record(play(id, 10 - i), now) }
        val api = Api({ PlaysAnswer(1, 1, listOf(PlaysAnswer.Rejected("c", "unknown_song"), PlaysAnswer.Rejected("d", "too_old"))) })
        assertEquals(PlaysUpload.Result.Done(accepted = 1), flush(box, api))
        assertEquals(listOf(listOf("a", "b", "c", "d")), api.sent)
        assertEquals("clientNow is the clock at sending", listOf(now), api.clientNows)
        assertTrue(outbox().all().isEmpty())
        // Nothing waits: nothing is sent.
        assertEquals(PlaysUpload.Result.Done(accepted = 0), flush(box, api))
        assertEquals(1, api.sent.size)
    }

    @Test fun everyFailureKeepsTheBatchAndTheRetrySendsTheSameIds() {
        val failures = listOf(
            fails(SegnoError.Network(IOException("down"))),
            status(503, "unavailable"), status(502), status(429, "rate_limited"),
            status(400, "invalid_request"), status(404, "not_found"), status(422, "invalid_request"),
        )
        val box = outbox()
        box.record(play("a", 3), now); box.record(play("b", 2), now)
        val api = Api(*failures.toTypedArray(), ok)
        val expected = listOf(PlaysUpload.Result.RetryLater) + listOf(503, 502, 429, 400, 404, 422).map {
            PlaysUpload.Result.Refused(listOf("a", "b"), it)   // an answer is a refusal, not a dead network
        }
        repeat(failures.size) { n ->
            assertEquals("failure $n", expected[n], flush(box, api))
            assertEquals(listOf("a", "b"), outbox().all().map { it.playId })
        }
        assertEquals(PlaysUpload.Result.Done(2), flush(box, api))
        assertEquals(List(failures.size + 1) { listOf("a", "b") }, api.sent)
        assertTrue(outbox().all().isEmpty())
    }

    @Test fun a401KeepsThePlaysAndSaysUnauthorized() {
        val box = outbox()
        box.record(play("a"), now)
        assertEquals(PlaysUpload.Result.Unauthorized, flush(box, Api(status(401, "unauthorized"))))
        assertEquals(listOf("a"), outbox().all().map { it.playId })
    }

    @Test fun a413IsRetriedAtOnceInSmallerBatchesAndASinglePlayIsNeverDropped() {
        val box = outbox()
        for (i in 0 until 5) box.record(play("p$i", 10 - i), now)
        val api = Api({ if (it.size > 2) throw SegnoError.Problem(413, "payload_too_large") else PlaysAnswer(it.size) })
        assertEquals(PlaysUpload.Result.Done(5), flush(box, api, batch = 10))
        assertEquals("5 → 2 (half) → the rest in twos", listOf(
            listOf("p0", "p1", "p2", "p3", "p4"), listOf("p0", "p1"), listOf("p2", "p3"), listOf("p4")), api.sent)
        assertTrue(outbox().all().isEmpty())

        box.record(play("x"), now)
        val always = Api(status(413, "payload_too_large"))
        assertEquals(PlaysUpload.Result.Refused(listOf("x"), 413), flush(box, always, batch = 10))
        assertEquals(listOf(listOf("x")), always.sent)
        assertEquals(listOf("x"), outbox().all().map { it.playId })
    }

    @Test fun batchesRespectTheServersLimitAndGoOldestFirst() {
        val box = outbox()
        for (i in 0 until 5) box.record(play("p$i", 10 - i), now)
        val api = Api(ok)
        assertEquals(PlaysUpload.Result.Done(5), flush(box, api, batch = 2))
        assertEquals(listOf(listOf("p0", "p1"), listOf("p2", "p3"), listOf("p4")), api.sent)
    }

    @Test fun aBatchThatFailsHalfWayKeepsOnlyWhatWasNotAnswered() {
        val box = outbox()
        for (i in 0 until 4) box.record(play("p$i", 10 - i), now)
        val api = Api(ok, status(503, "unavailable"))
        assertEquals(PlaysUpload.Result.Refused(listOf("p2", "p3"), 503), flush(box, api, batch = 2))
        assertEquals(listOf(listOf("p0", "p1"), listOf("p2", "p3")), api.sent)
        assertEquals(listOf("p2", "p3"), outbox().all().map { it.playId }.sorted())
    }

    @Test fun playsGoOnlyToTheAccountTheyWerePlayedOn() {
        val box = outbox()
        box.record(play("mine"), now)
        box.record(play("theirs", account = "other"), now)
        val api = Api(ok)
        assertEquals(PlaysUpload.Result.Done(1), flush(box, api))
        assertEquals(listOf(listOf("mine")), api.sent)
        assertEquals(listOf("theirs"), outbox().all().map { it.playId })
    }

    @Test fun aRemovalThatFailsAfterA200SendsTheSameIdsAgain() {
        val disk = outbox()
        disk.record(play("a"), now)
        val failingRemove = object : PlaysStore by disk {
            var fail = true
            override fun remove(playIds: Set<String>) { if (fail) { fail = false; throw IOException("injected") }; disk.remove(playIds) }
        }
        val api = Api({ PlaysAnswer(accepted = 1) }, { PlaysAnswer(duplicates = 1) })
        runCatching { flush(failingRemove, api) }
        assertEquals("still waiting", listOf("a"), outbox().all().map { it.playId })
        assertEquals(PlaysUpload.Result.Done(0), flush(failingRemove, api))
        assertEquals("the replay is a duplicate on the server, same id", listOf(listOf("a"), listOf("a")), api.sent)
        assertTrue(outbox().all().isEmpty())
    }
}
