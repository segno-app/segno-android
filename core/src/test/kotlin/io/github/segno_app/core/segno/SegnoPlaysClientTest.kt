package io.github.segno_app.core.segno

import io.github.segno_app.core.plays.PendingPlay
import io.github.segno_app.core.plays.PlaysAnswer
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.json
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.problem
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** `POST /plays` on the wire (§9.2, §2.10 timestamps, §2.1 bearer). Contract-shaped bodies, synthetic ids. */
class SegnoPlaysClientTest {
    private val fake = FakeSegnoFeed()
    private val client = fake.client()

    @After fun stop() = fake.close()

    // 2026-11-07T18:02:11.000Z and 2026-11-08T10:15:30.123Z
    private val playedAt = 1_794_074_531_000L
    private val now = 1_794_132_930_123L

    @Test(timeout = 10_000) fun theBodyIsTheContractsShapeWithTheBearer() = runBlocking {
        fake.routes["/api/v1/plays"] = { json("""{"accepted":1,"duplicates":1,"rejected":[{"playId":"p3","code":"unknown_song"}]}""") }
        val answer = client.plays(now, listOf(
            PendingPlay("8c1e0000-0000-4000-8000-000000000001", "acct", "so_1", playedAt, 214_000),
            PendingPlay("8c1e0000-0000-4000-8000-000000000002", "acct", "so_2", playedAt + 1, 1_000, queueId = "q_7Hk2"),
            PendingPlay("p3", "acct", "so_gone", playedAt, 1),
        ))
        assertEquals(PlaysAnswer(1, 1, listOf(PlaysAnswer.Rejected("p3", "unknown_song"))), answer)
        val request = fake.requests.single { it.requestUrl!!.encodedPath == "/api/v1/plays" }
        assertEquals("POST", request.method)
        assertEquals("Bearer synthetic-device-token", request.getHeader("Authorization"))
        assertTrue(request.getHeader("Content-Type").orEmpty().startsWith("application/json"))
        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals("2026-11-08T10:15:30.123Z", body["clientNow"]!!.jsonPrimitive.content)
        val plays = body["plays"]!!.jsonArray.map { it.jsonObject }
        assertEquals(3, plays.size)
        val first = plays[0]
        assertEquals(setOf("playId", "songId", "clientPlayedAt", "playedMs"), first.keys)
        assertEquals("8c1e0000-0000-4000-8000-000000000001", first["playId"]!!.jsonPrimitive.content)
        assertEquals("so_1", first["songId"]!!.jsonPrimitive.content)
        assertEquals("2026-11-07T18:02:11.000Z", first["clientPlayedAt"]!!.jsonPrimitive.content)
        assertEquals(214_000L, first["playedMs"]!!.jsonPrimitive.long)
        assertFalse("the account key never goes out", "accountKey" in first)
        assertEquals("q_7Hk2", plays[1]["queueId"]!!.jsonPrimitive.content)
        assertEquals("2026-11-07T18:02:11.001Z", plays[1]["clientPlayedAt"]!!.jsonPrimitive.content)
    }

    @Test(timeout = 10_000) fun aTooLargeBatchIsAProblem413() = runBlocking {
        fake.routes["/api/v1/plays"] = { problem(413, "payload_too_large") }
        try {
            client.plays(now, listOf(PendingPlay("p1", "acct", "so_1", playedAt, 1)))
            fail("413 must throw")
        } catch (e: SegnoError.Problem) {
            assertEquals(413, e.status)
        }
    }

    @Test(timeout = 10_000) fun anAnswerWithoutTheOptionalMembersDecodes() = runBlocking {
        fake.routes["/api/v1/plays"] = { json("""{"accepted":2}""") }
        assertEquals(PlaysAnswer(accepted = 2), client.plays(now, listOf(PendingPlay("p1", "acct", "so_1", playedAt, 1))))
    }
}
