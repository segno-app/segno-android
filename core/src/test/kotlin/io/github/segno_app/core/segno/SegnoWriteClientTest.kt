package io.github.segno_app.core.segno

import io.github.segno_app.core.connect.LiveCommands
import io.github.segno_app.core.connect.connectTransport
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.conflict
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.json
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.playlistObject
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.problem
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The write calls of SegnoClient on the wire (§5.3 playlists, §5.5 ratings, §2.8 `If-Match` / `Idempotency-Key`,
 * §2.3 `409 version_conflict` with `current`). Contract-shaped bodies, synthetic ids.
 */
class SegnoWriteClientTest {
    private val fake = FakeSegnoFeed()
    private val client = fake.client()

    @After fun stop() = fake.close()

    private fun body(request: RecordedRequest): JsonObject = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
    private fun only(method: String, path: String): RecordedRequest =
        fake.requests.single { it.method == method && it.requestUrl!!.encodedPath == path }
    private fun created(body: String) = json(body).setResponseCode(201)

    @Test(timeout = 10_000) fun anAlbumRatingIsAPutOfTheValueAndAnswersTheServersRating() = runBlocking {
        fake.routes["/api/v1/albums/al_1/rating"] = { json("""{"rating":4}""") }
        assertEquals(4, client.rateAlbum("al_1", 5))
        val request = only("PUT", "/api/v1/albums/al_1/rating")
        assertEquals(5, body(request)["rating"]!!.jsonPrimitive.content.toInt())
        assertTrue(request.getHeader("Content-Type").orEmpty().startsWith("application/json"))
        assertEquals("Bearer synthetic-device-token", request.getHeader("Authorization"))
    }

    @Test(timeout = 10_000) fun aCreateCarriesItsIdempotencyKeyAndTheList() = runBlocking {
        fake.routes["/api/v1/playlists"] = { created(playlistObject("pl_new", name = "Evening", songCount = 2)) }
        val answer = client.createPlaylist("Evening", listOf("so_1", "so_2"), idempotencyKey = "6a1f0c3e-0000-4000-8000-000000000001")
        assertEquals("pl_new", answer["id"]!!.jsonPrimitive.content)
        assertEquals("1", answer["version"]!!.jsonPrimitive.content)
        val request = only("POST", "/api/v1/playlists")
        assertEquals("6a1f0c3e-0000-4000-8000-000000000001", request.getHeader("Idempotency-Key"))
        assertNull(request.getHeader("If-Match"))
        val sent = body(request)
        assertEquals("Evening", sent["name"]!!.jsonPrimitive.content)
        assertEquals(listOf("so_1", "so_2"), sent["songIds"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    /**
     * A `POST` that adds or skips again when repeated goes out once, also when a pooled connection breaks before the answer;
     * a `play` or `load` is resent, since its lost answer would start the offline fallback.
     */
    @Test(timeout = 10_000) fun whatAddsOrSkipsIsNotSentAgainWithoutAnAnswer() = runBlocking {
        val sent = java.util.concurrent.atomic.AtomicInteger()
        val lost = { _: RecordedRequest -> sent.incrementAndGet()
            json("{}").setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST) }
        fake.routes["/api/v1/playlists/pl_1/songs"] = lost
        listOf("command", "edit", "save-as-playlist").forEach { fake.routes["/api/v1/live/$it"] = lost }
        suspend fun sentBy(call: suspend () -> Unit): Int {
            client.library() // leaves an open connection, as in the app
            sent.set(0)
            val error = runCatching { call() }.exceptionOrNull()
            assertTrue("no answer reads as a network failure: $error", error == null || error is SegnoError.Network)
            return sent.get()
        }
        assertEquals(1, sentBy { client.appendToPlaylist("pl_1", listOf("so_1"), "key-1") })
        val live = LiveCommands(client.connectTransport())
        assertEquals(1, sentBy { live.next() })
        assertEquals(1, sentBy { live.append(listOf("so_1")) })
        assertEquals(1, sentBy { live.saveAsPlaylist("Mix") })
        assertEquals(2, sentBy { live.play() })
        assertEquals(2, sentBy { live.loadAlbum("al_1") })
    }

    @Test(timeout = 10_000) fun anAppendSendsNoIfMatch() = runBlocking {
        fake.routes["/api/v1/playlists/pl_1/songs"] = { json(playlistObject("pl_1", version = 4, songCount = 5)) }
        val answer = client.appendToPlaylist("pl_1", listOf("so_2"), "key-1")
        assertEquals("4", answer["version"]!!.jsonPrimitive.content)
        val request = only("POST", "/api/v1/playlists/pl_1/songs")
        assertNull("append commutes (§5.3)", request.getHeader("If-Match"))
        assertEquals(listOf("so_2"), body(request)["songIds"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test(timeout = 10_000) fun aRenameIsAPatchWithTheQuotedVersion() = runBlocking {
        fake.routes["/api/v1/playlists/pl_1"] = { json(playlistObject("pl_1", name = "Night", version = 4, songCount = 4)) }
        val answer = client.renamePlaylist("pl_1", "Night", version = 3)
        assertEquals("Night", answer["name"]!!.jsonPrimitive.content)
        val request = only("PATCH", "/api/v1/playlists/pl_1")
        assertEquals("\"3\"", request.getHeader("If-Match"))
        val sent = body(request)
        assertEquals("Night", sent["name"]!!.jsonPrimitive.content)
        assertNull("a rename sends no list", sent["songIds"])
    }

    @Test(timeout = 10_000) fun aReplaceIsAPutOfTheWholeListWithTheQuotedVersion() = runBlocking {
        fake.routes["/api/v1/playlists/pl_1"] = { json(playlistObject("pl_1", name = "Mix", version = 4, songCount = 3)) }
        client.replacePlaylist("pl_1", PlaylistBody("Mix", comment = "synthetic", public = false, songIds = listOf("so_3", "so_2", "so_1")), version = 3)
        val request = only("PUT", "/api/v1/playlists/pl_1")
        assertEquals("\"3\"", request.getHeader("If-Match"))
        val sent = body(request)
        assertEquals("Mix", sent["name"]!!.jsonPrimitive.content)
        assertEquals("synthetic", sent["comment"]!!.jsonPrimitive.content)
        assertEquals("false", sent["public"]!!.jsonPrimitive.content)
        assertEquals(listOf("so_3", "so_2", "so_1"), sent["songIds"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test(timeout = 10_000) fun aDeleteCarriesTheQuotedVersionAndTakesA204() = runBlocking {
        fake.routes["/api/v1/playlists/pl_1"] = { MockResponse().setResponseCode(204) }
        client.deletePlaylist("pl_1", version = 3)
        assertEquals("\"3\"", only("DELETE", "/api/v1/playlists/pl_1").getHeader("If-Match"))
    }

    @Test(timeout = 10_000) fun aVersionConflictCarriesCurrent() = runBlocking {
        fake.routes["/api/v1/playlists/pl_1"] = { conflict(playlistObject("pl_1", version = 5, songIds = listOf("so_1"), updatedBy = "dev-other")) }
        try {
            client.renamePlaylist("pl_1", "Night", version = 3)
            fail("409 throws")
        } catch (e: SegnoError.Problem) {
            assertEquals(409, e.status)
            assertEquals(SegnoError.VERSION_CONFLICT, e.code)
            val current = assertNotNullAndGet(e.current)
            assertEquals("5", current["version"]!!.jsonPrimitive.content)
            assertEquals("dev-other", current["updatedBy"]!!.jsonObject["deviceId"]!!.jsonPrimitive.content)
        }
    }

    @Test(timeout = 10_000) fun a412IsReadLikeA409() = runBlocking {
        fake.routes["/api/v1/playlists/pl_1"] = { conflict(playlistObject("pl_1", version = 5), status = 412) }
        try {
            client.deletePlaylist("pl_1", version = 3)
            fail("412 throws")
        } catch (e: SegnoError.Problem) {
            assertEquals(412, e.status)
            assertEquals("5", assertNotNullAndGet(e.current)["version"]!!.jsonPrimitive.content)
        }
    }

    @Test(timeout = 10_000) fun anOtherProblemHasNoCurrent() = runBlocking {
        fake.routes["/api/v1/playlists/pl_1/songs"] = { problem(422, "unknown_items") }
        try {
            client.appendToPlaylist("pl_1", listOf("so_gone"), "key-1")
            fail("422 throws")
        } catch (e: SegnoError.Problem) {
            assertEquals("unknown_items", e.code)
            assertNull(e.current)
        }
    }

    private fun assertNotNullAndGet(value: JsonObject?): JsonObject { assertNotNull("409/412 keeps `current`", value); return value!! }
}
