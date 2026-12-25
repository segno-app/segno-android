package io.github.segno_app.core.testing

import io.github.segno_app.core.segno.DeviceInfo
import io.github.segno_app.core.segno.SegnoClient
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ADR-015 §10: the fake Segno's media half answers like Segno (§6.1–6.4), so the JVM and device media tests run against
 * it. These are the fixture's own checks; the client tests are elsewhere.
 */
class FakeSegnoMediaTest {
    private val http = OkHttpClient()
    private val device = DeviceInfo(id = "0d3c6a2e-1b4f-4c2a-9e7d-5f8a1b2c3d4e")
    private val track = SyntheticLibrary.albums.first().tracks.first()

    private fun signIn(server: FakeSegnoServer): String = runBlocking {
        SegnoClient(server.baseUrl, null, http).login("synthetic", "synthetic-password", device).token
    }

    private class Answer(val status: Int, val bytes: ByteArray, val headers: okhttp3.Headers)

    private fun get(server: FakeSegnoServer, path: String, token: String?, vararg headers: Pair<String, String>): Answer =
        http.newCall(Request.Builder().url(server.baseUrl + "api/v1/" + path)
            .apply { if (token != null) header("Authorization", "Bearer $token") }
            .apply { headers.forEach { (k, v) -> header(k, v) } }.build()).execute()
            .use { Answer(it.code, it.body?.bytes() ?: ByteArray(0), it.headers) }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test(timeout = 10_000) fun theServerListsTheMediaFeatures() = runBlocking {
        FakeSegnoServer().use { server ->
            val info = SegnoClient(server.baseUrl, signIn(server), http).server()
            for (feature in listOf("transcode", "downloads", "plays", "covers")) assertTrue(feature, feature in info.features)
            assertEquals(listOf("opus"), info.transcode?.formats)
            server.segnoMedia.features = setOf("plays")
            val without = SegnoClient(server.baseUrl, signIn(server), http).server()
            assertFalse("transcode" in without.features); assertFalse("downloads" in without.features)
            assertNull(without.transcode)
        }
    }

    @Test(timeout = 10_000) fun theOriginalHasRangeAStrongEtagOfItsContentHashAndTheSegnoHeaders() {
        FakeSegnoServer().use { server ->
            val token = signIn(server)
            val whole = get(server, "songs/${track.id}/stream?format=original", token)
            assertEquals(200, whole.status)
            assertArrayEquals(track.bytes("raw"), whole.bytes)
            assertEquals("\"${sha256(track.bytes("raw"))}\"", whole.headers["ETag"])
            assertEquals("\"${server.segnoMedia.contentHash(track)}\"", whole.headers["ETag"])
            assertEquals("original", whole.headers["Segno-Transcode-State"])
            assertEquals("bytes", whole.headers["Accept-Ranges"])
            assertEquals(track.bytes("raw").size.toString(), whole.headers["Segno-Total-Length"])
            assertEquals("flac", whole.headers["Segno-Audio-Codec"])
            val part = get(server, "songs/${track.id}/download?format=original", token, "Range" to "bytes=10-", "If-Range" to whole.headers["ETag"]!!)
            assertEquals(206, part.status)
            assertEquals("bytes 10-${track.bytes("raw").size - 1}/${track.bytes("raw").size}", part.headers["Content-Range"])
            val other = get(server, "songs/${track.id}/download?format=original", token, "Range" to "bytes=10-", "If-Range" to "\"other\"")
            assertEquals("a different validator gets the whole file", 200, other.status)
            val request = server.segnoMedia.requests.last()
            assertEquals(listOf("download", track.id, "original", "bytes=10-", "\"other\""),
                listOf(request.kind, request.songId, request.format, request.range, request.ifRange))
            assertTrue(request.authorization)
        }
    }

    @Test(timeout = 10_000) fun theFeedsContentHashIsTheOriginalsSha256() {
        FakeSegnoServer().use { server ->
            val token = signIn(server)
            val page = Json.parseToJsonElement(String(get(server, "library/changes?limit=500", token).bytes)).jsonObject
            val song = page["changes"]!!.jsonArray.map { it.jsonObject }.first { it["type"]!!.jsonPrimitive.content == "song" && it["id"]!!.jsonPrimitive.content == track.id }
            assertEquals(sha256(track.bytes("raw")), song["data"]!!.jsonObject["file"]!!.jsonObject["contentHash"]!!.jsonPrimitive.content)
        }
    }

    @Test(timeout = 10_000) fun withoutATokenMediaIs401AndTheLogKeepsNoToken() {
        FakeSegnoServer().use { server ->
            assertEquals(401, get(server, "songs/${track.id}/stream?format=original", null).status)
            assertEquals(401, get(server, "songs/${track.id}/stream?format=original", "revoked").status)
            assertEquals(listOf(false, true), server.segnoMedia.requests.map { it.authorization })
        }
    }

    @Test(timeout = 10_000) fun aPartialTranscodeIsChunkedAndARangeOnItIs503WithRetryAfter() {
        FakeSegnoServer().use { server ->
            val token = signIn(server)
            server.segnoMedia.partialOpus += track.id
            val stream = get(server, "songs/${track.id}/stream?format=opus&maxBitrate=128000", token)
            assertEquals(200, stream.status)
            assertEquals("partial", stream.headers["Segno-Transcode-State"])
            assertNull(stream.headers["Content-Length"]); assertNull(stream.headers["Accept-Ranges"])
            assertArrayEquals(track.bytes("opus"), stream.bytes)
            val ranged = get(server, "songs/${track.id}/stream?format=opus&maxBitrate=128000", token, "Range" to "bytes=100-")
            assertEquals(503, ranged.status)
            assertEquals("1", ranged.headers["Retry-After"])
            val later = get(server, "songs/${track.id}/stream?format=opus&maxBitrate=128000", token, "Range" to "bytes=100-")
            assertEquals("complete after the wait", 206, later.status)
            assertEquals("complete", later.headers["Segno-Transcode-State"])
        }
    }

    @Test(timeout = 10_000) fun busyTranscodersAnswer503AndOffsetStreamsAreNoStorePartials() {
        FakeSegnoServer().use { server ->
            val token = signIn(server)
            server.segnoMedia.busyStreams.set(1)
            assertEquals(503, get(server, "songs/${track.id}/stream?format=opus&maxBitrate=128000", token).status)
            val offset = get(server, "songs/${track.id}/stream?format=opus&maxBitrate=128000&offsetMs=83456", token)
            assertEquals(200, offset.status)
            assertEquals("no-store", offset.headers["Cache-Control"])
            assertEquals("83456", server.segnoMedia.requests.last().offsetMs)
        }
    }

    @Test(timeout = 10_000) fun theFirstOpusDownloadIs202ThenComplete() {
        FakeSegnoServer().use { server ->
            val token = signIn(server)
            val first = get(server, "songs/${track.id}/download?format=opus&maxBitrate=128000", token)
            assertEquals(202, first.status)
            assertEquals("1", first.headers["Retry-After"])
            assertTrue(String(first.bytes).contains("preparing"))
            val second = get(server, "songs/${track.id}/download?format=opus&maxBitrate=128000", token)
            assertEquals(200, second.status)
            assertEquals("complete", second.headers["Segno-Transcode-State"])
            assertArrayEquals(track.bytes("opus"), second.bytes)
            assertEquals(track.bytes("opus").size.toString(), second.headers["Content-Length"])
            assertFalse("a transcode key, not the content hash", second.headers["ETag"]!!.contains(server.segnoMedia.contentHash(track)))
        }
    }

    @Test(timeout = 10_000) fun anOpusOriginalPassesThroughWithItsOwnEtagOnlyWithoutAnOffset() {
        FakeSegnoServer().use { server ->
            val token = signIn(server)
            server.segnoMedia.opusOriginals = setOf(track.id)
            val download = get(server, "songs/${track.id}/download?format=opus&maxBitrate=128000", token)
            assertEquals(200, download.status)
            assertEquals("original", download.headers["Segno-Transcode-State"])
            assertEquals("\"${sha256(track.bytes("opus"))}\"", download.headers["ETag"])
            assertArrayEquals(track.bytes("opus"), download.bytes)
            val offset = get(server, "songs/${track.id}/stream?format=opus&maxBitrate=128000&offsetMs=5000", token)
            assertEquals("partial", offset.headers["Segno-Transcode-State"])
        }
    }

    @Test(timeout = 10_000) fun unlistedFeaturesAnswer404() {
        FakeSegnoServer().use { server ->
            val token = signIn(server)
            server.segnoMedia.features = setOf("plays", "covers")
            assertEquals(404, get(server, "songs/${track.id}/download?format=original", token).status)
            assertEquals(404, get(server, "songs/${track.id}/stream?format=opus&maxBitrate=128000", token).status)
            assertEquals(200, get(server, "songs/${track.id}/stream?format=original", token).status)
        }
    }

}
