package io.github.segno_app.core.segno

import io.github.segno_app.core.playback.StreamFormat
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ADR-015 §1, §2, §9: the media URLs are credential-free and the
 * token goes only in [SegnoClient.mediaHeaders]; Opus is asked only when the server lists it; `Retry-After`; the probe
 * rule. Contract: §2.1, §3.6, §6.1, §6.3, §6.4. Synthetic values only.
 */
class SegnoMediaTest {
    init { Logger.getLogger(MockWebServer::class.java.name).level = Level.OFF }
    private val server = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
    private val http = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
    private val token = "synthetic-device-token_BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"
    private val baseUrl = server.url("/music").toString().trimEnd('/')
    private fun client(token: String? = this.token) = SegnoClient(baseUrl, token, http)

    @After fun stop() { server.shutdown() }

    private fun query(url: String) = url.toHttpUrl().let { u -> u.queryParameterNames.associateWith { u.queryParameter(it) } }
    private fun path(url: String) = url.toHttpUrl().encodedPath

    // ---- §6.1 / §6.4 URLs ----

    @Test fun anOriginalStreamAsksFormatOriginalAndNothingElse() {
        val url = client().streamUrl("so_1", StreamFormat.RAW)
        assertEquals("/music/api/v1/songs/so_1/stream", path(url))
        assertEquals(mapOf("format" to "original"), query(url))
    }

    @Test fun anOpusStreamAsksOpusAt128kWithoutAnOffsetFromTheStart() {
        val url = client().streamUrl("so_1", StreamFormat.OPUS_128)
        assertEquals("/music/api/v1/songs/so_1/stream", path(url))
        assertEquals(mapOf("format" to "opus", "maxBitrate" to "128000"), query(url))
    }

    @Test fun anOpusStreamAtAPositionAsksOffsetMsInMilliseconds() {
        val url = client().streamUrl("so_1", StreamFormat.OPUS_128, offsetMs = 83_456)
        assertEquals(mapOf("format" to "opus", "maxBitrate" to "128000", "offsetMs" to "83456"), query(url))
    }

    @Test fun anOriginalNeverCarriesAnOffset() {
        // §6.1: offsetMs starts a transcode; an original seeks with Range.
        assertEquals(mapOf("format" to "original"), query(client().streamUrl("so_1", StreamFormat.RAW, offsetMs = 83_456)))
    }

    @Test fun downloadsAskTheSameFormatsWithoutAnOffset() {
        val original = client().downloadUrl("so_1", StreamFormat.RAW)
        assertEquals("/music/api/v1/songs/so_1/download", path(original))
        assertEquals(mapOf("format" to "original"), query(original))
        val opus = client().downloadUrl("so_1", StreamFormat.OPUS_128)
        assertEquals("/music/api/v1/songs/so_1/download", path(opus))
        assertEquals(mapOf("format" to "opus", "maxBitrate" to "128000"), query(opus))
    }

    @Test fun theSongIdIsOneEncodedPathSegment() {
        val url = client().streamUrl("so 1/../x?y", StreamFormat.RAW)
        assertEquals(listOf("music", "api", "v1", "songs", "so 1/../x?y", "stream"), url.toHttpUrl().pathSegments)
        assertEquals(mapOf("format" to "original"), query(url))
    }

    @Test fun noUrlCarriesTheTokenOrAnyCredential() {
        val c = client()
        val urls = listOf(c.streamUrl("so_1", StreamFormat.RAW), c.streamUrl("so_1", StreamFormat.OPUS_128),
            c.streamUrl("so_1", StreamFormat.OPUS_128, 5_000), c.downloadUrl("so_1", StreamFormat.RAW),
            c.downloadUrl("so_1", StreamFormat.OPUS_128))
        for (url in urls) {
            assertFalse(url, url.contains(token))
            val parsed = url.toHttpUrl()
            assertEquals("", parsed.username); assertEquals("", parsed.password)
            for (name in listOf("token", "t", "s", "u", "p", "access_token", "ticket")) assertNull(name, parsed.queryParameter(name))
        }
    }

    @Test fun mediaHeadersCarryTheBearer() {
        val headers = client().mediaHeaders()
        assertEquals("Bearer $token", headers["Authorization"])
        assertFalse("no header without a token", client(token = null).mediaHeaders().containsKey("Authorization"))
    }

    @Test fun aMediaRequestNeverPrintsItsUrlOrHeaders() {
        val request = MediaRequest(client().streamUrl("so_1", StreamFormat.RAW), client().mediaHeaders())
        assertFalse(request.toString().contains(token))
        assertFalse(request.toString().contains("127.0.0.1"))
    }

    // ---- §2.6 / §3.6 features (ADR-015 §2 "Feature gate") ----

    /** The contract's §3.6 example lists `transcode` with `formats: ["opus"]`. */
    @Test fun theContractsServerExampleOffersOpus() {
        val info = Json { ignoreUnknownKeys = true }.decodeFromString(ServerInfo.serializer(), """
            { "id": "6f0c2c8e-6c4b-4d0e-9b8a-2d1f3a9c7e11", "name": "Living room", "apiVersions": [1],
              "features": { "playlists": 1, "plays": 1, "covers": 1, "transcode": 1, "downloads": 1 },
              "transcode": { "formats": ["opus"], "opusBitrates": [64000, 96000, 128000, 160000, 192000] } }""")
        val media = MediaFeatures.of(info)
        assertEquals(MediaFeatures(mapOf("playlists" to 1, "plays" to 1, "covers" to 1, "transcode" to 1, "downloads" to 1), listOf("opus")), media)
        assertTrue(media.opus)
    }

    @Test fun opusNeedsTheTranscodeFeatureAndTheOpusFormat() {
        assertTrue(MediaFeatures(mapOf("transcode" to 1), listOf("opus")).opus)
        assertFalse("transcode listed, opus not offered", MediaFeatures(mapOf("transcode" to 1), emptyList()).opus)
        assertFalse("formats without the feature", MediaFeatures(mapOf("downloads" to 1), listOf("opus")).opus)
        assertFalse(MediaFeatures().opus)
        assertFalse(MediaFeatures.of(ServerInfo("id", "name")).opus)
    }

    /** Test plan "Format": metered + `transcode` listed → Opus; `transcode` missing → original. No fallback request. */
    @Test fun theNetworksOpusBecomesTheOriginalWhenTheServerHasNoTranscoder() {
        val withOpus = MediaFeatures(mapOf("transcode" to 1, "downloads" to 1), listOf("opus"))
        val without = MediaFeatures(mapOf("downloads" to 1))
        assertEquals(StreamFormat.OPUS_128, withOpus.streamFormat(StreamFormat.OPUS_128))
        assertEquals(StreamFormat.RAW, without.streamFormat(StreamFormat.OPUS_128))
        assertEquals("unmetered stays original", StreamFormat.RAW, withOpus.streamFormat(StreamFormat.RAW))
    }

    // ---- §6.3 Retry-After ----

    @Test fun retryAfterIsSecondsCappedAtTenSecondsForAStream() {
        assertEquals(1_000L, RetryAfter.delayMs("1"))
        assertEquals(0L, RetryAfter.delayMs("0"))
        assertEquals(RetryAfter.STREAM_CAP_MS, RetryAfter.delayMs("30"))
        assertEquals(10_000L, RetryAfter.STREAM_CAP_MS)
        assertEquals("a download's own cap", 30_000L, RetryAfter.delayMs("30", capMs = 60_000))
        assertNull(RetryAfter.delayMs(null))
        assertNull(RetryAfter.delayMs("soon"))
        assertNull(RetryAfter.delayMs("-1"))
    }

    // ---- §3.6 probes (ADR-015 §9) ----

    @Test fun theProbeIsAnAnonymousHealthRequest() = runBlocking {
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
            .setBody("""{ "status": "ok", "serverTime": "2026-11-08T10:15:30.123Z" }"""))
        assertTrue(client().reachable())
        val request = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/music/api/v1/health", request.path)
        assertEquals("GET", request.method)
        assertNull("/health has no auth", request.getHeader("Authorization"))
        assertFalse(request.requestUrl.toString().contains(token))
    }

    @Test fun aStartingServerIsReachableToo() = runBlocking {
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{ "status": "starting" }"""))
        assertTrue("§3.6: one decoded answer is reachable", client().reachable())
    }

    /** A captive portal or another web server answering `200` is not the server. */
    @Test fun aSuccessThatIsNotTheHealthAnswerIsNoSuccess() = runBlocking {
        server.enqueue(MockResponse().setHeader("Content-Type", "text/html").setBody("<html><body>Sign in to the hotel Wi-Fi</body></html>"))
        assertFalse(client().reachable())
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{ "hello": "world" }"""))
        assertFalse("no status member", client().reachable())
        server.enqueue(MockResponse().setResponseCode(503))
        assertFalse(client().reachable())
    }

    @Test fun noAnswerIsNoSuccess() = runBlocking {
        server.shutdown()
        assertFalse(client().reachable())
    }
}
