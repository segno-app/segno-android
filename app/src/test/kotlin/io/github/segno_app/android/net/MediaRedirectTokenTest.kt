package io.github.segno_app.android.net

import io.github.segno_app.core.playback.StreamFormat
import io.github.segno_app.core.segno.MediaRequest
import io.github.segno_app.core.segno.SegnoClient
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ADR-015 §1 "The token goes only in a header": a cross-host redirect is refused and the
 * token never reaches the second host. A media request as the data source and the downloads send it (the URL from
 * [SegnoClient.streamUrl], the headers from [SegnoClient.mediaHeaders]) on the shared client with `RedirectGuard`.
 * `media.example.org` and `other.example.org` resolve to loopback. Synthetic values only.
 */
class MediaRedirectTokenTest {
    init { Logger.getLogger(MockWebServer::class.java.name).level = Level.OFF }
    private val token = "synthetic-device-token_CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC"
    private val origin = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
    private val other = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
    private val loopback = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            if (hostname == "media.example.org" || hostname == "other.example.org") listOf(InetAddress.getByName("127.0.0.1")) else Dns.SYSTEM.lookup(hostname)
    }

    @After fun stop() { origin.shutdown(); other.shutdown() }

    private fun request(client: SegnoClient): MediaRequest =
        MediaRequest(client.streamUrl("so_1", StreamFormat.RAW), client.mediaHeaders())

    private fun send(http: OkHttpClient, media: MediaRequest): Int? = try {
        http.newCall(Request.Builder().url(media.url).apply { media.headers.forEach { (k, v) -> header(k, v) } }.build())
            .execute().use { it.code }
    } catch (_: IOException) { null }

    @Test fun theBearerGoesInTheHeaderOfTheMediaRequest() {
        origin.enqueue(MockResponse().setHeader("Content-Type", "audio/flac").setBody("fLaC"))
        val client = SegnoClient("http://media.example.org:${origin.port}", token, HttpClientFactory.client)
        val media = request(client)
        assertEquals(200, send(HttpClientFactory.client.newBuilder().dns(loopback).build(), media))
        val seen = origin.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("Bearer $token", seen.getHeader("Authorization"))
        assertFalse("never in the URL", seen.requestUrl.toString().contains(token))
    }

    @Test fun aCrossHostRedirectIsRefusedAndTheTokenNeverReachesTheSecondHost() {
        origin.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "http://other.example.org:${other.port}/stolen"))
        other.enqueue(MockResponse().setBody("x"))
        val client = SegnoClient("http://media.example.org:${origin.port}", token, HttpClientFactory.client)
        val code = send(HttpClientFactory.client.newBuilder().dns(loopback).build(), request(client))
        assertTrue("refused, not followed: $code", code == null || code in 300..399)
        assertEquals("nothing reached the other host", 0, other.requestCount)
    }

    /** OkHttp's own rule under the guard (control): an unguarded client follows, but without the `Authorization` header. */
    @Test fun withoutTheGuardOkHttpStillDropsTheBearerOnAnotherHost() {
        origin.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "http://other.example.org:${other.port}/stolen"))
        other.enqueue(MockResponse().setBody("x"))
        val client = SegnoClient("http://media.example.org:${origin.port}", token, OkHttpClient())
        assertEquals(200, send(OkHttpClient.Builder().dns(loopback).build(), request(client)))
        assertNull(other.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("Authorization"))
    }
}
