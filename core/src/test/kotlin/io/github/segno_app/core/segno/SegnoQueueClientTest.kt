package io.github.segno_app.core.segno

import io.github.segno_app.core.queues.SegnoQueue
import io.github.segno_app.core.testing.FakeSegnoServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every queue read's path and headers; Queue, summary, runs, lease decoded from the §7.1 examples.
 * Against the fake over HTTP (FakeSegnoQueuesTest checks the fake) and, for the literal contract examples, a
 * MockWebServer. Synthetic data only.
 */
class SegnoQueueClientTest {
    private val http = OkHttpClient()
    private val device = DeviceInfo(id = "0d3c6a2e-1b4f-4c2a-9e7d-5f8a1b2c3d4e")
    private fun server() = FakeSegnoServer().apply { segnoQueues.level = 3 }
    private fun client(server: FakeSegnoServer): SegnoClient = runBlocking {
        val anonymous = SegnoClient(server.baseUrl, null, http)
        SegnoClient(server.baseUrl, anonymous.login("synthetic", "synthetic-password", device).token, http)
    }
    private val FakeSegnoServer.last get() = segnoQueues.requests.last()
    /** Another device seeds the queues the phone reads. */
    private val FakeSegnoServer.mac get() = segnoQueues.device("mac-1", "Mac")

    @Test(timeout = 10_000) fun theListReadAsksForRunsWithTheServerTime() {
        server().use { server ->
            val c = client(server)
            server.mac.create("A", listOf("track-1", "track-2", "track-3"))
            val list = runBlocking { c.queues() }
            assertEquals("GET", server.last.method); assertEquals("queues", server.last.path); assertEquals("fields=runs", server.last.query)
            assertNull("a summary has no items", list.value.single().items)
            assertEquals(3, list.value.single().itemCount)
            assertEquals(listOf("album-1" to 2, "album-2" to 1), list.value.single().runs!!.map { it.albumId to it.count })
            assertTrue(list.serverTimeMs != null)
        }
    }

    @Test(timeout = 10_000) fun oneQueueWithSongsMapsThePresentSongsOnly() {
        server().use { server ->
            val c = client(server)
            val id = server.mac.create("A", listOf("track-1", "track-2", "track-3"))
            server.segnoQueues.missing += "track-2"
            val read = runBlocking { c.queue(id) }
            assertEquals("queues/$id", server.last.path); assertEquals("include=songs", server.last.query)
            assertEquals(listOf("track-1", "track-2", "track-3"), read.queue.items)
            assertEquals(setOf("track-1", "track-3"), read.songs.keys)
            assertEquals("Signal One", read.songs.getValue("track-1").title)
        }
    }

    @Test(timeout = 10_000) fun otherFailuresThrowSegnoError() {
        server().use { server ->
            val c = client(server)
            val missing = runCatching { runBlocking { c.queue("q_nope") } }.exceptionOrNull()
            assertTrue("$missing", missing is SegnoError.Problem && missing.status == 404 && missing.code == "not_found")
            server.segnoQueues.level = null
            val off = runCatching { runBlocking { c.queues() } }.exceptionOrNull()
            assertTrue("below the feature: 404 not_found, no fallback: $off", off is SegnoError.Problem && off.status == 404)
        }
    }

    @Test(timeout = 10_000) fun theContractsQueueLeaseAndRunsExamplesDecode() {
        // §7.1 examples (playedAt/playedBy, runs, Lease), verbatim apart from the elisions.
        val queue = """{"id":"q_7Hk2","name":"Wasteland","items":["so_1","so_2","so_3","so_4","so_5"],"itemCount":5,"currentIndex":3,
            "currentSongId":"so_4","positionMs":81000,"positionAt":"2026-11-08T10:15:30.123Z","state":"playing","finished":false,
            "version":41,"updatedAt":"2026-11-08T10:15:30.123Z","updatedBy":{"deviceId":"0d3c0000-1","deviceName":"Pixel"},
            "playedAt":"2026-11-21T18:42:07.311Z","playedBy":{"deviceId":"0d3c0000-1","deviceName":"Pixel"},
            "lease":{"leaseId":null,"deviceId":"0d3c0000-1","deviceName":"Pixel","grantedAt":"2026-11-08T10:00:00.000Z","expiresAt":"2026-11-08T10:16:30.123Z"},
            "createdAt":"2026-11-08T09:00:00.000Z","createdBy":{"deviceId":"0d3c0000-1","deviceName":"Pixel"},"futureMember":1,
            "runs":[{"albumId":"al_qZwXvbbSe6pc","albumName":"First","artistName":"Alpha","cover":{"id":"cv_4098","etag":"\"x\"","sizes":[64,128],"original":{"width":1400,"height":1400}},"start":0,"count":2},
              {"albumId":"al_PSC2LN7SeyCo","albumName":"Double","artistName":"Beta","cover":null,"start":2,"count":1,"title":"A"},
              {"albumId":null,"start":3,"count":2}]}"""
        MockWebServer().use { web ->
            web.enqueue(MockResponse().setHeader("ETag", "\"41\"").setBody(queue))
            web.enqueue(MockResponse().setHeader("Segno-Server-Time", "1700000000000").setBody("""{"items":[${queue.replace("\"items\":[\"so_1\",\"so_2\",\"so_3\",\"so_4\",\"so_5\"],", "")}]}"""))
            web.start()
            val c = SegnoClient(web.url("/").toString(), "synthetic-token", http)
            val q: SegnoQueue = runBlocking { c.queue("q_7Hk2") }.queue
            assertEquals(41L, q.version); assertEquals("playing", q.state); assertEquals(81_000L, q.positionMs)
            assertEquals("2026-11-21T18:42:07.311Z", q.playedAt); assertEquals("Pixel", q.playedBy!!.deviceName)
            assertEquals("Pixel", q.lease!!.deviceName); assertNull(q.lease!!.leaseId)
            assertEquals(listOf(0 to 2, 2 to 1, 3 to 2), q.runs!!.map { it.start to it.count })
            assertEquals("A", q.runs!![1].title); assertNull(q.runs!![2].albumId); assertEquals("cv_4098", q.runs!![0].cover!!.id)
            val list = runBlocking { c.queues() }
            assertEquals(1_700_000_000_000L, list.serverTimeMs)
            assertNull(list.value.single().items); assertEquals(5, list.value.single().itemCount)
        }
    }

    /** §7.1 `queues: 4`: a queue loaded from a playlist carries its `playlistId`; any other has none. */
    @Test fun aPlaylistsQueueDecodesItsPlaylistId() {
        val json = Json { ignoreUnknownKeys = true }
        val playlist = json.decodeFromString(SegnoQueue.serializer(), """{"id":"q","version":1,"name":"Setlist","playlistId":"pl_1"}""")
        assertEquals("pl_1", playlist.playlistId)
        assertNull(json.decodeFromString(SegnoQueue.serializer(), """{"id":"q","version":1,"name":"Queue"}""").playlistId)
    }

    @Test(timeout = 10_000) fun anUnknownStateReadsAsPaused() {
        val q = Json { ignoreUnknownKeys = true }.decodeFromString(SegnoQueue.serializer(), """{"id":"q","version":1,"state":"rewinding"}""")
        assertFalse("§2.6: an unknown state is paused", q.state == "playing")
    }
}
