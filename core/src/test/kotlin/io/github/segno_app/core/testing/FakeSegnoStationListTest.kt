package io.github.segno_app.core.testing

import io.github.segno_app.core.segno.DeviceInfo
import io.github.segno_app.core.segno.SegnoClient
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The fake's §10.1 endpoints (`GET /autodj/stations`; a pool per station; `skipped` recorded; `PUT`/`DELETE` dislikes
 * recorded, a disliked album never served on that station; a switchable `autodj` level) as raw HTTP, so the client and
 * coordinator tests fail on the app, not on the fake. Synthetic data only.
 */
class FakeSegnoStationListTest {
    private val http = OkHttpClient()
    private val device = DeviceInfo(id = "0d3c6a2e-1b4f-4c2a-9e7d-5f8a1b2c3d4e")
    private fun signIn(server: FakeSegnoServer): String = runBlocking {
        SegnoClient(server.baseUrl, null, http).login("synthetic", "synthetic-password", device).token
    }
    private data class Answer(val status: Int, val body: String) {
        val json: JsonObject get() = Json.parseToJsonElement(body).jsonObject
        val code: String get() = json.getValue("code").jsonPrimitive.content
        val album: String get() = json.getValue("album").jsonObject.getValue("id").jsonPrimitive.content
    }
    private fun call(server: FakeSegnoServer, token: String, method: String, path: String, body: String? = null): Answer {
        val request = Request.Builder().url(server.baseUrl + "api/v1/$path").header("Authorization", "Bearer $token")
            .method(method, body?.toRequestBody("application/json".toMediaType()) ?: ByteArray(0).toRequestBody().takeIf { method == "PUT" }).build()
        return http.newCall(request).execute().use { Answer(it.code, it.body?.string().orEmpty()) }
    }
    private fun next(server: FakeSegnoServer, token: String, station: String, body: String = """{"exclude":[]}""") =
        call(server, token, "POST", "autodj/$station/next", body)

    @Test(timeout = 10_000) fun listsTheFourStationsInOrderWithCountsAndIcons() {
        FakeSegnoServer().use { server ->
            val token = signIn(server)
            server.segnoMedia.stationPools = mapOf("unlistened" to emptyList(), "calm" to listOf("album-2"))
            val answer = call(server, token, "GET", "autodj/stations")
            assertEquals(answer.body, 200, answer.status)
            val rows = answer.json.getValue("stations").jsonArray.map { it.jsonObject }
            assertEquals(listOf("unlistened", "liked", "calm", "energy"), rows.map { it.getValue("id").jsonPrimitive.content })
            assertEquals(listOf("Unrated", "Liked", "Calm", "Energy"), rows.map { it.getValue("name").jsonPrimitive.content })
            assertEquals(listOf("sparkle", "heart", "leaf", "bolt"), rows.map { it.getValue("icon").jsonPrimitive.content })
            assertEquals("the pool sizes", listOf(0, 2, 1, 2), rows.map { it.getValue("albumCount").jsonPrimitive.int })
            // A station without an icon leaves the member out (the client reads it as `radio`).
            server.segnoMedia.stations = listOf(FakeSegnoMedia.Station("liked", "Liked", "Synthetic", null))
            val bare = call(server, token, "GET", "autodj/stations").json.getValue("stations").jsonArray.single().jsonObject
            assertNull(bare["icon"])
        }
    }

    @Test(timeout = 10_000) fun eachStationDrawsFromItsOwnPoolAndRecordsSkipped() {
        FakeSegnoServer().use { server ->
            val token = signIn(server)
            server.segnoMedia.stationPools = mapOf("unlistened" to emptyList(), "calm" to listOf("album-2", "album-1"))
            val empty = next(server, token, "unlistened")
            assertEquals(404, empty.status); assertEquals("nothing_to_play", empty.code)
            assertEquals("calm's own order", "album-2", next(server, token, "calm").album)
            assertEquals("liked is served apart from calm", "album-1", next(server, token, "liked").album)
            assertEquals("album-1", next(server, token, "calm", """{"exclude":["album-2"],"skipped":"album-2"}""").album)
            assertEquals(listOf(null, null, null, "album-2"), server.segnoMedia.stationRequests.map { it.skipped })
            assertEquals(listOf("unlistened", "calm", "liked", "calm"), server.segnoMedia.stationRequests.map { it.station })
        }
    }

    @Test(timeout = 10_000) fun aDislikedAlbumIsNeverServedOnThatStationUntilUndone() {
        FakeSegnoServer().use { server ->
            val token = signIn(server)
            assertEquals(204, call(server, token, "PUT", "autodj/calm/dislikes/album-1").status)
            assertEquals("idempotent", 204, call(server, token, "PUT", "autodj/calm/dislikes/album-1").status)
            assertEquals("album-2", next(server, token, "calm").album)
            val used = next(server, token, "calm")
            assertEquals(404, used.status); assertEquals("nothing_to_play", used.code)
            assertEquals("another station still plays it", "album-1", next(server, token, "liked").album)
            val counts = call(server, token, "GET", "autodj/stations").json.getValue("stations").jsonArray
                .associate { it.jsonObject.getValue("id").jsonPrimitive.content to it.jsonObject.getValue("albumCount").jsonPrimitive.int }
            assertEquals(1, counts["calm"]); assertEquals(2, counts["liked"])
            assertEquals(204, call(server, token, "DELETE", "autodj/calm/dislikes/album-1").status)
            assertEquals("a DELETE of nothing is 204 too", 204, call(server, token, "DELETE", "autodj/calm/dislikes/album-1").status)
            assertEquals("undone: calm may serve it again", "album-1", next(server, token, "calm").album)
            assertEquals(listOf("PUT", "PUT", "DELETE", "DELETE"), server.segnoMedia.dislikeRequests.map { it.method })
            assertEquals(setOf("calm" to "album-1"), server.segnoMedia.dislikeRequests.map { it.station to it.album }.toSet())
        }
    }

    @Test(timeout = 10_000) fun dislikesNeedAutodj3AndAKnownStationAndAlbum() {
        FakeSegnoServer().use { server ->
            val token = signIn(server)
            val unknownAlbum = call(server, token, "PUT", "autodj/calm/dislikes/album-404")
            assertEquals(404, unknownAlbum.status); assertEquals("not_found", unknownAlbum.code)
            assertEquals("DELETE needs no album", 204, call(server, token, "DELETE", "autodj/calm/dislikes/album-404").status)
            val unknownStation = call(server, token, "PUT", "autodj/work/dislikes/album-1")
            assertEquals(404, unknownStation.status); assertEquals("not_found", unknownStation.code)
            server.segnoMedia.autodjLevel = 2
            val features = runBlocking { SegnoClient(server.baseUrl, token, http).server().features }
            assertEquals(2, features["autodj"])
            val old = call(server, token, "PUT", "autodj/calm/dislikes/album-1")
            assertEquals(404, old.status); assertEquals("not_found", old.code)
            assertFalse(server.segnoMedia.dislikes["calm"].orEmpty().contains("album-1"))
            server.segnoMedia.features -= "autodj"
            assertEquals(404, call(server, token, "GET", "autodj/stations").status)
        }
    }
}
