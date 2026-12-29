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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Connect v2 `POST /plays` on the wire (`playInstanceId`, `songId`, `queueId?`, `playedAt`). */
class SegnoPlaysClientTest {
    private val fake = FakeSegnoFeed()
    private val client = fake.client()

    @After fun stop() = fake.close()

    private val playedAt = 1_794_074_531_000L
    private val now = 1_794_132_930_123L

    @Test(timeout = 10_000) fun theBodyIsConnectV2ShapeWithBearer() = runBlocking {
        fake.routes["/api/v1/plays"] = { json("""{"accepted":["8c1e0000-0000-4000-8000-000000000001","8c1e0000-0000-4000-8000-000000000002"],"rejected":[{"playInstanceId":"p3","reason":"unknown_song"}]}""") }
        val answer = client.plays(now, listOf(
            PendingPlay("8c1e0000-0000-4000-8000-000000000001", "acct", "so_1", playedAt, 214_000),
            PendingPlay("8c1e0000-0000-4000-8000-000000000002", "acct", "so_2", playedAt + 1, 1_000, queueId = "q_7Hk2"),
            PendingPlay("p3", "acct", "so_gone", playedAt, 1),
        ))
        assertEquals(
            PlaysAnswer(
                2,
                0,
                listOf(PlaysAnswer.Rejected("p3", "unknown_song")),
                setOf("8c1e0000-0000-4000-8000-000000000001", "8c1e0000-0000-4000-8000-000000000002"),
            ),
            answer,
        )
        val request = fake.requests.single { it.requestUrl!!.encodedPath == "/api/v1/plays" }
        assertEquals("POST", request.method)
        assertEquals("Bearer synthetic-device-token", request.getHeader("Authorization"))
        assertTrue(request.getHeader("Content-Type").orEmpty().startsWith("application/json"))
        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        val plays = body["plays"]!!.jsonArray.map { it.jsonObject }
        assertEquals(3, plays.size)
        val first = plays[0]
        assertEquals(setOf("playInstanceId", "songId", "playedAt"), first.keys)
        assertEquals("8c1e0000-0000-4000-8000-000000000001", first["playInstanceId"]!!.jsonPrimitive.content)
        assertEquals("so_1", first["songId"]!!.jsonPrimitive.content)
        assertEquals("2026-11-07T18:02:11.000Z", first["playedAt"]!!.jsonPrimitive.content)
        assertFalse("the account key never goes out", "accountKey" in first)
        assertEquals("q_7Hk2", plays[1]["queueId"]!!.jsonPrimitive.content)
        assertEquals("2026-11-07T18:02:11.001Z", plays[1]["playedAt"]!!.jsonPrimitive.content)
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
        fake.routes["/api/v1/plays"] = { json("""{"accepted":["p1","p2"]}""") }
        assertEquals(
            PlaysAnswer(accepted = 2, acceptedIds = setOf("p1", "p2")),
            client.plays(now, listOf(PendingPlay("p1", "acct", "so_1", playedAt, 1))),
        )
    }
}
