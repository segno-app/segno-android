package io.github.segno_app.core.testing

import io.github.segno_app.core.segno.DeviceInfo
import io.github.segno_app.core.segno.SegnoClient
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The fake's §10.1 `next`, checked as raw HTTP so the client tests fail on the client, not on the fake.
 */
class FakeSegnoStationTest {
    private val http = OkHttpClient()
    private val device = DeviceInfo(id = "0d3c6a2e-1b4f-4c2a-9e7d-5f8a1b2c3d4e")
    private fun signIn(server: FakeSegnoServer): String = runBlocking {
        SegnoClient(server.baseUrl, null, http).login("synthetic", "synthetic-password", device).token
    }
    private data class Answer(val status: Int, val body: String)
    private fun next(server: FakeSegnoServer, token: String, station: String, body: String): Answer =
        http.newCall(Request.Builder().url(server.baseUrl + "api/v1/autodj/$station/next").header("Authorization", "Bearer $token")
            .post(body.toRequestBody("application/json".toMediaType())).build()).execute().use { Answer(it.code, it.body?.string().orEmpty()) }
    private fun code(answer: Answer) = Json.parseToJsonElement(answer.body).jsonObject.getValue("code").jsonPrimitive.content

    @Test(timeout = 10_000) fun handsOutTheScriptedAlbumsThenNothingToPlay() {
        FakeSegnoServer().use { server ->
            val token = signIn(server)
            val features = runBlocking { SegnoClient(server.baseUrl, token, http).server().features }
            assertTrue("autodj listed by default", "autodj" in features)
            val first = next(server, token, "liked", """{"exclude":[]}""")
            assertEquals(first.body, 200, first.status)
            val answer = Json.parseToJsonElement(first.body).jsonObject
            assertEquals("album-1", answer.getValue("album").jsonObject.getValue("id").jsonPrimitive.content)
            assertEquals(listOf("track-1", "track-2"), answer.getValue("songs").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content })
            val second = next(server, token, "liked", """{"exclude":["album-1"]}""")
            assertEquals("album-2", Json.parseToJsonElement(second.body).jsonObject.getValue("album").jsonObject.getValue("id").jsonPrimitive.content)
            val third = next(server, token, "liked", """{"exclude":["album-1","album-2"]}""")
            assertEquals(404, third.status); assertEquals("nothing_to_play", code(third))
            assertEquals(listOf(listOf(), listOf("album-1"), listOf("album-1", "album-2")), server.segnoMedia.stationRequests.map { it.exclude })
            assertTrue(server.segnoMedia.stationRequests.all { it.station == "liked" })
            assertTrue(server.segnoMedia.apiRequests.count { it == "POST autodj/liked/next" } == 3)
        }
    }

    @Test(timeout = 10_000) fun anExcludedAlbumIsNeverHandedOut() {
        FakeSegnoServer().use { server ->
            val token = signIn(server)
            val answer = next(server, token, "liked", """{"exclude":["album-1"]}""")
            assertEquals("album-2", Json.parseToJsonElement(answer.body).jsonObject.getValue("album").jsonObject.getValue("id").jsonPrimitive.content)
        }
    }

    @Test(timeout = 10_000) fun withoutAutodjOrForAnUnknownStationNotFound() {
        FakeSegnoServer().use { server ->
            val token = signIn(server)
            val unknown = next(server, token, "work", "{}")
            assertEquals(404, unknown.status); assertEquals("not_found", code(unknown))
            server.segnoMedia.features -= "autodj"
            val features = runBlocking { SegnoClient(server.baseUrl, token, http).server().features }
            assertFalse("autodj" in features)
            val off = next(server, token, "liked", "{}")
            assertEquals(404, off.status); assertEquals("not_found", code(off))
        }
    }
}
