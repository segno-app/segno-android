package io.github.segno_app.core.testing

import io.github.segno_app.core.segno.DeviceInfo
import io.github.segno_app.core.segno.SegnoClient
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The fake's §7 queues, leases and the scripted second device, checked over raw
 * HTTP so the client and link tests fail on the client, not on the fake. Contract: `api-v1.md` §7.1 to §7.7,
 * §10.1 DJ queues, §2.7, §2.8. Synthetic data only.
 */
class FakeSegnoQueuesTest {
    private val http = OkHttpClient()
    private val device = DeviceInfo(id = "0d3c6a2e-1b4f-4c2a-9e7d-5f8a1b2c3d4e")
    private var clock = 1_800_000_000_000L

    private fun server() = FakeSegnoServer().apply { segnoQueues.level = 3; segnoQueues.nowMs = { clock } }
    private fun signIn(server: FakeSegnoServer): String = runBlocking {
        SegnoClient(server.baseUrl, null, http).login("synthetic", "synthetic-password", device).token
    }
    private data class Answer(val status: Int, val body: String, val etag: String?, val serverTime: String?) {
        val json: JsonObject get() = Json.parseToJsonElement(body).jsonObject
        fun text(key: String) = json.getValue(key).jsonPrimitive.content
        val code get() = text("code")
    }
    private fun send(server: FakeSegnoServer, token: String, method: String, path: String, body: String? = null,
        headers: Map<String, String> = emptyMap()): Answer {
        val request = Request.Builder().url(server.baseUrl + "api/v1/" + path).header("Authorization", "Bearer $token")
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .method(method, body?.toRequestBody("application/json".toMediaType())).build()
        return http.newCall(request).execute().use { Answer(it.code, it.body?.string().orEmpty(), it.header("ETag"), it.header("Segno-Server-Time")) }
    }
    private fun create(server: FakeSegnoServer, token: String, items: String = """["track-1","track-2","track-3"]""",
        station: String? = null, key: String? = null): Answer = send(server, token, "POST", "queues",
        """{"name":"Continuous Signal","items":$items,"currentIndex":0,"positionMs":0${station?.let { ""","station":"$it"""" } ?: ""}}""",
        key?.let { mapOf("Idempotency-Key" to it) } ?: emptyMap())

    @Test(timeout = 10_000) fun serverListsQueues3AndLeasesOnlyWhenSwitchedOn() {
        server().use { server ->
            val token = signIn(server)
            val info = runBlocking { SegnoClient(server.baseUrl, token, http).server() }
            assertEquals(3, info.features["queues"]); assertEquals(1, info.features["leases"])
            val leases = Json.parseToJsonElement(send(server, token, "GET", "server").body).jsonObject.getValue("leases").jsonObject
            assertEquals("70000", leases.getValue("ttlMs").jsonPrimitive.content)
            assertEquals("3000", leases.getValue("takeoverTimeoutMs").jsonPrimitive.content)
            server.segnoQueues.level = null
            val off = runBlocking { SegnoClient(server.baseUrl, token, http).server() }
            assertFalse("queues" in off.features); assertFalse("leases" in off.features)
            assertEquals(404, send(server, token, "GET", "queues").status)
        }
    }

    @Test(timeout = 10_000) fun createPutAndIfMatchFollowTheVersionRules() {
        server().use { server ->
            val token = signIn(server)
            val created = create(server, token, key = "k-1")
            assertEquals(201, created.status); assertEquals("\"1\"", created.etag)
            assertEquals("paused", created.text("state")); assertEquals("null", created.json.getValue("lease").toString())
            assertEquals("never played", "null", created.json.getValue("playedAt").toString())
            val id = created.text("id")
            assertEquals("a replayed key answers the same queue", id, create(server, token, key = "k-1").text("id"))
            assertEquals("the same key with another body", 400, create(server, token, items = """["track-1"]""", key = "k-1").status)
            val put = """{"items":["track-1","track-3"],"currentIndex":1,"positionMs":0}"""
            assertEquals(428, send(server, token, "PUT", "queues/$id", put).status)
            val ok = send(server, token, "PUT", "queues/$id", put, mapOf("If-Match" to "\"1\""))
            assertEquals(200, ok.status); assertEquals("\"2\"", ok.etag)
            val stale = send(server, token, "PUT", "queues/$id", put, mapOf("If-Match" to "\"1\""))
            assertEquals(409, stale.status); assertEquals("version_conflict", stale.code)
            assertEquals("2", stale.json.getValue("current").jsonObject.getValue("version").jsonPrimitive.content)
            assertTrue("Segno-Server-Time on every answer", stale.serverTime != null)
        }
    }

    @Test(timeout = 10_000) fun aLeaseCarriesItsTtlWishAndPlaybackWritesStepTheVersion() {
        server().use { server ->
            val token = signIn(server)
            val id = create(server, token).text("id")
            val grant = send(server, token, "POST", "queues/$id/lease",
                """{"takeover":false,"playback":{"currentIndex":0,"songId":"track-1","positionMs":0,"state":"playing"},"ttlMs":5000000}""")
            assertEquals(200, grant.status); assertEquals("free", grant.text("handover"))
            val lease = grant.json.getValue("lease").jsonObject
            val leaseId = lease.getValue("leaseId").jsonPrimitive.content
            assertEquals("clamped to maxTtlMs", clock + 1_200_000, server.segnoQueues.queue(id)!!.leaseExpiresAt)
            assertEquals("playedAt set by the playing acquire", clock, server.segnoQueues.queue(id)!!.playedAt)
            val v = server.segnoQueues.queue(id)!!.version
            clock += 1_000
            val track = send(server, token, "PATCH", "queues/$id/playback",
                """{"kind":"track","cause":"jump","currentIndex":1,"songId":"track-2","positionMs":0,"state":"playing","ttlMs":10}""", mapOf("Segno-Lease" to leaseId))
            assertEquals(200, track.status); assertEquals(v + 1, server.segnoQueues.queue(id)!!.version)
            assertEquals("a short wish gets leases.ttlMs", clock + 70_000, server.segnoQueues.queue(id)!!.leaseExpiresAt)
            val wrongSong = send(server, token, "PATCH", "queues/$id/playback",
                """{"kind":"track","cause":"jump","currentIndex":2,"songId":"track-1"}""", mapOf("Segno-Lease" to leaseId))
            assertEquals(409, wrongSong.status); assertEquals("index_mismatch", wrongSong.code)
            val pause = send(server, token, "PATCH", "queues/$id/playback", """{"kind":"state","state":"paused"}""",
                mapOf("Segno-Lease" to leaseId))
            assertEquals(200, pause.status)
            assertNull("a pause ends the lease (BP-LEASE-03)", server.segnoQueues.queue(id)!!.leaseId)
            assertEquals("the answer has lease: null", "null", pause.json.getValue("lease").toString())
            assertEquals("paused", server.segnoQueues.queue(id)!!.state)
            val lost = send(server, token, "PATCH", "queues/$id/playback", """{"kind":"seek","positionMs":5}""", mapOf("Segno-Lease" to leaseId))
            assertEquals(409, lost.status); assertEquals("lease_lost", lost.code)
        }
    }

    @Test(timeout = 10_000) fun anExpiredLeaseFreezesThePlaceAndKeepsUpdatedBy() {
        server().use { server ->
            val token = signIn(server)
            val id = create(server, token).text("id")
            send(server, token, "POST", "queues/$id/lease",
                """{"takeover":false,"playback":{"currentIndex":0,"songId":"track-1","positionMs":0,"state":"playing"}}""")
            val before = server.segnoQueues.queue(id)!!
            clock += 71_000
            val after = server.segnoQueues.queue(id)!!
            assertNull(after.leaseId); assertEquals("paused", after.state); assertEquals(before.version + 1, after.version)
            assertEquals("updatedBy unchanged by expiry", before.updatedBy, after.updatedBy)
            assertEquals("frozen at the extrapolated place, capped at the song", 2_083L, after.positionMs)
        }
    }

    @Test(timeout = 10_000) fun theSecondDeviceTakesOverAndThePhoneLearnsItAtItsNextWrite() {
        server().use { server ->
            val token = signIn(server)
            val id = create(server, token).text("id")
            val leaseId = send(server, token, "POST", "queues/$id/lease",
                """{"takeover":false,"playback":{"currentIndex":0,"songId":"track-1","positionMs":0,"state":"playing"}}""")
                .json.getValue("lease").jsonObject.getValue("leaseId").jsonPrimitive.content
            val mac = server.segnoQueues.device("mac-1", "Mac")
            assertEquals(409, mac.play(id).status)
            val taken = mac.takeOver(id)
            assertEquals(200, taken.status)
            assertEquals("the phone has no push connection", "timeout", Json.parseToJsonElement(taken.body).jsonObject.getValue("handover").jsonPrimitive.content)
            assertEquals("mac-1", server.segnoQueues.queue(id)!!.leaseDevice)
            val write = send(server, token, "PATCH", "queues/$id/playback", """{"kind":"track","cause":"jump","currentIndex":1,"songId":"track-2"}""",
                mapOf("Segno-Lease" to leaseId))
            assertEquals(409, write.status); assertEquals("lease_lost", write.code)
            val held = write.json.getValue("lease").jsonObject
            assertEquals("Mac", held.getValue("deviceName").jsonPrimitive.content)
            assertEquals("leaseId only to its holder", "null", held.getValue("leaseId").toString())
            // The phone takes it back: the Mac answers take-over requests (clean, at its place).
            clock += 1_500
            val back = send(server, token, "POST", "queues/$id/lease", """{"takeover":true}""")
            assertEquals("clean", back.text("handover"))
            assertEquals(1_500L, back.json.getValue("queue").jsonObject.getValue("positionMs").jsonPrimitive.content.toLong())
            assertTrue(server.segnoQueues.requestsOf("mac-1").isNotEmpty())
        }
    }

    @Test(timeout = 10_000) fun theQueueListIsLastPlayedFirstWithEtagsAndDjQueuesApart() {
        server().use { server ->
            val token = signIn(server)
            val mac = server.segnoQueues.device("mac-1", "Mac")
            val a = create(server, token).text("id")
            clock += 1_000
            val b = mac.create("B", listOf("track-3"))
            clock += 1_000
            mac.play(a); clock += 1_000; mac.pause(a)
            val list = send(server, token, "GET", "queues?fields=runs")
            assertEquals(listOf(a, b), list.json.getValue("items").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content })
            val runs = list.json.getValue("items").jsonArray[0].jsonObject.getValue("runs").jsonArray
            assertEquals(listOf("album-1", "album-2"), runs.map { it.jsonObject.getValue("albumId").jsonPrimitive.content })
            assertTrue(list.json.getValue("items").jsonArray[0].jsonObject["items"] == null)
            assertEquals(304, send(server, token, "GET", "queues?fields=runs", headers = mapOf("If-None-Match" to list.etag!!)).status)
            val station = create(server, token, items = """["track-1"]""", station = "liked")
            assertEquals(201, station.status)
            val reused = mac.create("Liked", listOf("track-3"), station = "liked")
            assertEquals("one DJ queue per station", station.text("id"), reused)
            assertNotEquals("another station: its own DJ queue", reused, mac.create("Calm", listOf("track-3"), station = "calm"))
            val again = send(server, token, "GET", "queues?fields=runs", headers = mapOf("If-None-Match" to list.etag))
            assertEquals("DJ queues are left out of the list", 304, again.status)
            val all = send(server, token, "GET", "queues?station=all").json.getValue("items").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }
            assertTrue("station=all lists every DJ queue too", all.containsAll(listOf(a, b, reused)) && all.size == 4)
            assertEquals(400, send(server, token, "GET", "queues?station=liked").status)
            assertNotEquals(0, server.segnoQueues.requests.size)
            assertTrue(server.segnoMedia.apiRequests.any { it == "GET queues" })
        }
    }

    @Test(timeout = 10_000) fun includeSongsLeavesMissingSongsOutButKeepsTheirItems() {
        server().use { server ->
            val token = signIn(server)
            val id = create(server, token).text("id")
            server.segnoQueues.missing += "track-2"
            val read = send(server, token, "GET", "queues/$id?include=songs")
            assertEquals(listOf("track-1", "track-2", "track-3"), read.json.getValue("items").jsonArray.map { it.jsonPrimitive.content })
            assertEquals(setOf("track-1", "track-3"), read.json.getValue("songs").jsonObject.keys)
        }
    }
}
