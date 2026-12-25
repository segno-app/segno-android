package io.github.segno_app.core.segno

import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** SegnoClient against MockWebServer with the contract's examples (§2.1–2.3, §3.1, §3.2, §3.6). Synthetic values only. */
class SegnoClientTest {
    init { Logger.getLogger(MockWebServer::class.java.name).level = Level.OFF }
    private val server = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
    private val http = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
    private val token = "synthetic-device-token_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
    private val baseUrl = server.url("/music").toString().trimEnd('/')
    private fun client(token: String? = this.token) = SegnoClient(baseUrl, token, http)

    @After fun stop() { server.shutdown() }

    private fun json(body: String, status: Int = 200) =
        MockResponse().setResponseCode(status).setHeader("Content-Type", "application/json").setBody(body)
    private fun problem(status: Int, code: String) = MockResponse().setResponseCode(status)
        .setHeader("Content-Type", "application/problem+json")
        .setBody("""{"type":"urn:segno:problem:$code","title":"Synthetic","status":$status,"code":"$code","detail":"Synthetic detail."}""")
    private fun take(): RecordedRequest = server.takeRequest(5, TimeUnit.SECONDS)!!

    private val device = DeviceInfo(id = "0d3c6a2e-1b4f-4c2a-9e7d-5f8a1b2c3d4e")

    private val loginResponse = """
        { "token": "$token", "user": { "id": "u_1", "name": "alice", "isAdmin": true },
          "device": { "id": "0d3c6a2e-1b4f-4c2a-9e7d-5f8a1b2c3d4e", "name": "Pixel 8 (kitchen)", "platform": "android",
                      "createdAt": "2026-11-08T10:15:30.123Z", "lastSeenAt": "2026-11-08T10:15:30.123Z" },
          "server": { "id": "6f0c2c8e-6c4b-4d0e-9b8a-2d1f3a9c7e11", "name": "Living room" } }
    """.trimIndent()

    private val serverJson = """
        {
          "id": "6f0c2c8e-6c4b-4d0e-9b8a-2d1f3a9c7e11",
          "name": "Living room",
          "software": { "name": "segno", "version": "0.1.0" },
          "apiVersions": [1],
          "features": { "playlists": 1, "queues": 1, "leases": 1, "push": 1, "changes": 1, "letters": 1, "batch": 1, "search": 1, "ratings": 1,
                        "playlistEdit": 1, "resume": 1, "plays": 1, "startSuggestion": 1, "autodj": 4, "covers": 1,
                        "waveforms": 1, "accents": 1, "transcode": 1, "downloads": 1 },
          "push": { "websocket": true, "sse": false, "heartbeatMs": 25000 },
          "leases": { "ttlMs": 60000, "renewMs": 30000, "takeoverTimeoutMs": 3000 },
          "transcode": { "formats": ["opus"], "opusBitrates": [64000, 96000, 128000, 160000, 192000] },
          "covers": { "sizes": [64, 288, 472, 1024, 1440], "formats": ["image/jpeg", "image/webp"] },
          "waveforms": { "format": "application/vnd.segno.waveform.v2", "bars": 200 },
          "accents": { "algorithm": "segno-artwork-accent", "version": 1 },
          "scanning": false,
          "limits": { "pageSize": 500, "batchIds": 500, "queueItems": 10000, "playsPerUpload": 1000,
                      "waveformBatch": 200, "bodyBytes": 2097152 },
          "queueRetention": { "finishedDays": 2, "idleDays": 14 }
        }
    """.trimIndent()

    // §3.1 login

    @Test fun loginPostsTheContractBodyWithoutAuthAndDecodesTheAnswer() = runBlocking {
        server.enqueue(json(loginResponse))
        DeviceHeader.base = DeviceHeader.value(device.id, "Pixel 8 (kitchen)", "Pixel 8", "1.1.0")
        val answer = try { client(token = null).login("alice", "synthetic-password", device) } finally { DeviceHeader.base = null }
        val request = take()
        assertEquals("POST", request.method)
        assertEquals("/music/api/v1/auth/login", request.path)
        assertNull("login sends no Authorization", request.getHeader("Authorization"))
        assertTrue(request.getHeader("Content-Type")!!.startsWith("application/json"))
        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals("alice", body["username"]!!.jsonPrimitive.content)
        assertEquals("synthetic-password", body["password"]!!.jsonPrimitive.content)
        // §3.1: the body's device is its id only; name, app and version ride in Segno-Device (§7.9.17).
        assertEquals(setOf("username", "password", "device"), body.keys)
        val sent = body["device"] as JsonObject
        assertEquals(setOf("id"), sent.keys)
        assertEquals(device.id, sent["id"]!!.jsonPrimitive.content)
        assertEquals("installId=${device.id}; name=Pixel%208%20%28kitchen%29; platform=android; model=Pixel%208; app=segno-android; " +
            "appName=Segno%20for%20Android; appVersion=1.1.0; kind=phone; player=1", request.getHeader(DeviceHeader.HEADER))
        assertFalse("no credential in the URL", request.requestUrl.toString().contains("synthetic-password"))

        assertEquals(token, answer.token)
        assertEquals(SegnoUser("u_1", "alice", isAdmin = true), answer.user)
        assertEquals(device.id, answer.device.id)
        assertEquals("android", answer.device.platform)
        assertEquals(ServerRef("6f0c2c8e-6c4b-4d0e-9b8a-2d1f3a9c7e11", "Living room"), answer.server)
    }

    @Test fun loginWithBadCredentialsIsUnauthorized() = runBlocking {
        server.enqueue(problem(401, "unauthorized").setHeader("WWW-Authenticate", "Bearer"))
        val error = expect<SegnoError.Problem> { client(token = null).login("alice", "wrong", device) }
        assertEquals(401, error.status)
        assertTrue(error.unauthorized)
        assertFalse("no password in the error", error.message.orEmpty().contains("wrong"))
    }

    @Test fun loginAnswerToleratesUnknownFields() = runBlocking {
        server.enqueue(json(loginResponse.replaceFirst("{", """{ "futureField": {"x": 1}, """)))
        assertEquals("u_1", client(token = null).login("alice", "synthetic-password", device).user.id)
    }

    // Headers on authenticated calls (§2.1, §2.2)

    @Test fun authenticatedCallsSendBearer() = runBlocking {
        server.enqueue(json(serverJson))
        server.enqueue(json("""{ "id": "u_1", "name": "alice", "isAdmin": true, "libraries": [{"id": "lib_1", "name": "Music"}], "createdAt": "2026-11-08T10:15:30.123Z" }"""))
        server.enqueue(MockResponse().setResponseCode(204))
        client().server(); client().me(); client().logout()
        repeat(3) {
            val request = take()
            assertEquals("Bearer $token", request.getHeader("Authorization"))
            assertFalse("no token in the URL", request.requestUrl.toString().contains(token))
        }
    }

    // §3.6 server and health

    @Test fun serverDecodesTheWholeObjectAndTheFeatureMap() = runBlocking {
        server.enqueue(json(serverJson))
        val info = client().server()
        assertEquals("GET", take().method)
        assertEquals("6f0c2c8e-6c4b-4d0e-9b8a-2d1f3a9c7e11", info.id)
        assertEquals("Living room", info.name)
        assertEquals(19, info.features.size)
        assertEquals(4, info.features["autodj"])
        assertEquals(1, info.features["queues"])
        assertNull(info.features["tickets"])
        assertEquals(listOf("opus"), info.transcode!!.formats)
        assertEquals(listOf(64, 288, 472, 1024, 1440), info.covers!!.sizes)
        assertEquals(ServerInfo.Limits(pageSize = 500, playsPerUpload = 1000, waveformBatch = 200), info.limits)
        assertNull(info.accents!!.fallback)
    }

    @Test fun serverIgnoresUnknownFieldsAndMissingOptionalBlocks() = runBlocking {
        server.enqueue(json("""{ "id": "6f0c2c8e-6c4b-4d0e-9b8a-2d1f3a9c7e11", "name": "Living room", "apiVersions": [1],
            "features": { "queues": 1, "someFutureFeature": 2 }, "someFutureBlock": { "a": [1, 2] }, "covers": { "sizes": [], "formats": ["image/jpeg"] } }"""))
        val info = client().server()
        assertEquals(mapOf("queues" to 1, "someFutureFeature" to 2), info.features)
        assertNull(info.limits)
        assertEquals(emptyList<Int>(), info.covers!!.sizes)
    }

    /** A nested block without one of its fields never fails the decode (sign-in reads only id and features). */
    @Test fun serverToleratesNestedBlocksWithMissingFields() = runBlocking {
        server.enqueue(json("""{ "id": "6f0c2c8e-6c4b-4d0e-9b8a-2d1f3a9c7e11", "name": "Living room", "features": { "changes": 1 },
            "software": { "name": "segno" }, "covers": { "sizes": [64] }, "transcode": {}, "accents": { "version": 1 },
            "limits": { "pageSize": 500 } }"""))
        val info = client().server()
        assertEquals(mapOf("changes" to 1), info.features)
        assertNull(info.covers!!.version)
        assertEquals(emptyList<String>(), info.transcode!!.formats)
        assertNull(info.accents!!.fallback)
        assertEquals(500, info.limits!!.pageSize)
        assertNull(info.limits!!.waveformBatch)
    }

    /** A same-host http → https answer leaves the https origin (with the path prefix), credential-free. */
    @Test fun aSameHostHttpsUpgradeIsNoted() = runBlocking {
        val upgrading = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            chain.proceed(request.newBuilder().url(request.url.newBuilder().scheme("https").port(8443).build()).build())
        }.addInterceptor { chain ->
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{ "status": "ok" }""".toResponseBody(null)).build()
        }.build()
        val plain = SegnoClient("http://music.example.org/segno", null, upgrading)
        plain.health()
        assertEquals("https://music.example.org:8443/segno", plain.upgradedServerUrl)
        val secure = SegnoClient("https://music.example.org", null, upgrading)
        secure.health()
        assertNull(secure.upgradedServerUrl)
    }

    @Test fun healthHasNoAuthHeaderAndDecodes() = runBlocking {
        server.enqueue(json("""{ "status": "ok", "serverTime": "2026-11-08T10:15:30.123Z" }""").setHeader("Cache-Control", "no-store"))
        DeviceHeader.base = DeviceHeader.value(device.id, "Pixel 8 (kitchen)", "Pixel 8", "1.1.0")
        val health = try { client().health() } finally { DeviceHeader.base = null }
        val request = take()
        assertEquals("GET", request.method)
        assertEquals("/music/api/v1/health", request.path)
        assertNull("health is unauthenticated", request.getHeader("Authorization"))
        assertNull("nor does it name this phone", request.getHeader(DeviceHeader.HEADER))
        assertEquals(Health("ok", "2026-11-08T10:15:30.123Z"), health)
    }

    @Test fun healthWithoutATokenWorks() = runBlocking {
        server.enqueue(json("""{ "status": "starting", "serverTime": "2026-11-08T10:15:30.123Z" }"""))
        assertEquals("starting", client(token = null).health().status)
    }

    @Test fun meDecodes() = runBlocking {
        server.enqueue(json("""{ "id": "u_1", "name": "alice", "isAdmin": true, "libraries": [{"id": "lib_1", "name": "Music"}], "createdAt": "2026-11-08T10:15:30.123Z" }"""))
        val me = client().me()
        assertEquals("/music/api/v1/me", take().path)
        assertEquals("u_1", me.id)
        assertEquals(listOf(Me.LibraryRef("lib_1", "Music")), me.libraries)
    }

    // §3.1 logout

    @Test fun logoutPostsToAuthLogout() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        client().logout()
        val request = take()
        assertEquals("POST", request.method)
        assertEquals("/music/api/v1/auth/logout", request.path)
    }

    // §2.3 problem+json

    @Test fun problemJsonMapsToTheCode() = runBlocking {
        listOf(403 to "forbidden", 404 to "not_found", 409 to "version_conflict", 503 to "unavailable").forEach { (status, code) ->
            server.enqueue(problem(status, code))
            val error = expect<SegnoError.Problem> { client().server() }
            assertEquals(status, error.status)
            assertEquals(code, error.code)
            assertFalse(error.unauthorized)
            assertFalse("title/detail are not in the message", error.message.orEmpty().contains("Synthetic"))
        }
    }

    @Test fun a401IsUnauthorizedAlsoWithoutAProblemBody() = runBlocking {
        server.enqueue(problem(401, "unauthorized").setHeader("WWW-Authenticate", "Bearer"))
        assertTrue(expect<SegnoError.Problem> { client().server() }.unauthorized)
        server.enqueue(MockResponse().setResponseCode(401).setBody("no"))
        val bare = expect<SegnoError.Problem> { client().me() }
        assertEquals(401, bare.status)
        assertEquals(SegnoError.UNAUTHORIZED, bare.code)
    }

    @Test fun aNonProblemErrorHasNoCode() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(502).setHeader("Content-Type", "text/html").setBody("<html>proxy</html>"))
        val error = expect<SegnoError.Problem> { client().server() }
        assertEquals(502, error.status)
        assertNull(error.code)
        assertFalse(error.unauthorized)
    }

    @Test fun errorsNeverCarryTheToken() = runBlocking {
        server.enqueue(problem(401, "unauthorized"))
        val error = expect<SegnoError> { client().server() }
        assertFalse(error.message.orEmpty().contains(token))
        assertFalse(error.toString().contains(token))
    }

    @Test fun anUndecodableAnswerIsDecoding() = runBlocking {
        server.enqueue(json("""{ "name": "no id" }"""))
        expect<SegnoError.Decoding> { client().server() }
        Unit
    }

    @Test fun noAnswerIsNetwork() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        expect<SegnoError.Network> { client().health() }
        Unit
    }

    private suspend inline fun <reified T : Throwable> expect(block: suspend () -> Unit): T {
        try { block() } catch (error: Throwable) {
            if (error is T) return error
            throw AssertionError("expected ${T::class.simpleName}, got $error", error)
        }
        fail("expected ${T::class.simpleName}")
        throw IllegalStateException()
    }
}
