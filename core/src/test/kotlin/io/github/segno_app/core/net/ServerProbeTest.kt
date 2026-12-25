package io.github.segno_app.core.net

import io.github.segno_app.core.model.LibraryError
import io.github.segno_app.core.testing.FakeSegnoServer
import io.github.segno_app.core.testing.SchemeFrontDoor
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger
import javax.net.ssl.SSLException
import kotlinx.coroutines.runBlocking
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * LG-1 scheme resolution against real sockets. `music.example.org` resolves to loopback, and the default ports are
 * remapped (443 to [httpsPort], 80 to the plain server), so "https refused, http answers" is a real refused connection.
 */
class ServerProbeTest {
    init { Logger.getLogger(MockWebServer::class.java.name).level = Level.OFF }
    private val certificate = HeldCertificate.Builder().commonName("music.example.org").addSubjectAlternativeName("music.example.org").build()
    private val trusted = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
    /** SG-1: Segno's `GET /api/v1/health` answer (§3.6). */
    private val healthAnswer = """{ "status": "ok", "serverTime": "2026-11-08T10:15:30.123Z" }"""
    private val http = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
    private val https = MockWebServer().apply {
        useHttps(HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory(), false)
        start(InetAddress.getByName("127.0.0.1"), 0)
    }
    private val closed = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).run { localPort.also { close() } }
    private val silent = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val held = mutableListOf<Socket>()
    init {
        Thread {
            while (!silent.isClosed) try { synchronized(held) { held += silent.accept() } } catch (_: Exception) { break }
        }.apply { isDaemon = true }.start()
    }

    @After fun tearDown() {
        http.shutdown(); https.shutdown(); silent.close()
        synchronized(held) { held.forEach { runCatching { it.close() } } }
    }

    private fun probe(httpsPort: Int, trustCertificate: Boolean = true): ServerProbe =
        ServerProbe(probeClient(httpsPort, if (trustCertificate) trusted else HandshakeCertificates.Builder().build()))

    private fun loopbackClient() = OkHttpClient.Builder().connectTimeout(1, TimeUnit.SECONDS).readTimeout(1, TimeUnit.SECONDS).build()

    private fun probeClient(httpsPort: Int, certificates: HandshakeCertificates): OkHttpClient {
        val ports = mapOf(443 to httpsPort, 80 to http.port, 4533 to http.port)
        return OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String) = if (hostname.endsWith(".example.org")) listOf(InetAddress.getByName("127.0.0.1"))
                    else throw java.net.UnknownHostException("synthetic")
            })
            .socketFactory(Remap(ports))
            .sslSocketFactory(certificates.sslSocketFactory(), certificates.trustManager)
            .connectTimeout(1, TimeUnit.SECONDS).readTimeout(1, TimeUnit.SECONDS).build()
    }

    private fun resolve(probe: ServerProbe, input: String) = runBlocking { probe.resolve(input) }
    private fun networkError(block: () -> Unit): LibraryError.Network {
        try { block() } catch (error: LibraryError.Network) { return error }
        fail("Expected a network error")
        throw AssertionError()
    }

    @Test fun noSchemeTriesHttpsFirstAndSendsNoCredentials() {
        https.enqueue(MockResponse().setBody(healthAnswer))
        val answer = resolve(probe(https.port), "music.example.org")
        assertEquals(ServerAnswer("https://music.example.org", segno = true), answer)
        val request = https.takeRequest()
        assertEquals("/api/v1/health", request.requestUrl?.encodedPath)
        listOf("u", "t", "s", "p").forEach { assertNull(it, request.requestUrl?.queryParameter(it)) }
        assertEquals(0, http.requestCount)
    }

    @Test fun httpsRefusedFallsBackToHttp() {
        http.enqueue(MockResponse().setBody(healthAnswer))
        assertEquals(ServerAnswer("http://music.example.org", segno = true), resolve(probe(closed), "music.example.org"))
        val request = http.takeRequest()
        listOf("u", "t", "s", "p").forEach { assertNull(it, request.requestUrl?.queryParameter(it)) }
    }

    @Test fun httpFallbackCountsOnlyWhenSegnoAnswers() {
        http.enqueue(MockResponse().setResponseCode(404).setBody("<html>Not found</html>"))
        val error = networkError { resolve(probe(closed), "music.example.org") }
        assertTrue("the https failure stands", error.exception is java.net.ConnectException)
        assertEquals(1, http.requestCount)
    }

    @Test fun httpsTimeoutFallsBackToHttp() {
        http.enqueue(MockResponse().setBody(healthAnswer))
        assertEquals(ServerAnswer("http://music.example.org", segno = true), resolve(probe(silent.localPort), "music.example.org"))
    }

    @Test fun untrustedCertificateIsAnErrorAndNeverTriesHttp() {
        https.enqueue(MockResponse().setBody(healthAnswer))
        val error = networkError { resolve(probe(https.port, trustCertificate = false), "music.example.org") }
        assertTrue(error.exception is SSLException)
        assertTrue(ServerProbe.isCertificateProblem(error.exception))
        assertEquals(0, http.requestCount)
    }

    /** a plain-http port (a server without TLS on its port) answers the ClientHello in plain text: try http there. */
    @Test fun plainHttpPortFallsBackToHttpOnTheSamePort() {
        FakeSegnoServer().use { server ->
            SchemeFrontDoor(server, SchemeFrontDoor.Tls.PLAIN_HTTP).use { door ->
                val answer = resolve(ServerProbe(loopbackClient()), door.address)
                assertEquals(ServerAnswer("http://${door.address}", segno = true), answer)
                assertTrue(door.tlsConnections.get() >= 1)
                assertEquals(1, server.anonymousPings.get())
            }
        }
    }

    /** The same non-TLS answer, but no Segno answers over http: the TLS error stands, no http result. */
    @Test fun nonTlsAnswerWithoutSegnoOnHttpKeepsTheTlsError() {
        val plain = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        Thread {
            while (!plain.isClosed) try {
                plain.accept().use { socket ->
                    socket.getInputStream().read(ByteArray(8192))
                    socket.getOutputStream().write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    socket.shutdownOutput()
                    Thread.sleep(100)
                }
            } catch (_: Exception) { break }
        }.apply { isDaemon = true }.start()
        try {
            val error = networkError { resolve(ServerProbe(loopbackClient()), "127.0.0.1:${plain.localPort}") }
            assertTrue(error.exception.toString(), error.exception is SSLException)
        } finally { plain.close() }
    }

    @Test fun wrongHostNameIsACertificateErrorWithoutFallback() {
        val other = HeldCertificate.Builder().commonName("other.example.net").addSubjectAlternativeName("other.example.net").build()
        val server = MockWebServer().apply {
            useHttps(HandshakeCertificates.Builder().heldCertificate(other).build().sslSocketFactory(), false)
            enqueue(MockResponse().setBody(healthAnswer))
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
        try {
            val client = probeClient(server.port, HandshakeCertificates.Builder().addTrustedCertificate(other.certificate).build())
            val error = networkError { resolve(ServerProbe(client), "music.example.org") }
            assertTrue(ServerProbe.isCertificateProblem(error.exception))
            assertEquals(0, http.requestCount)
        } finally { server.shutdown() }
    }

    @Test fun expiredCertificateIsACertificateErrorWithoutFallback() {
        val day = 24 * 3600 * 1000L
        val now = System.currentTimeMillis()
        // A trust anchor's own dates are not checked, so the expired certificate is a leaf issued by a trusted root.
        val root = HeldCertificate.Builder().certificateAuthority(0).commonName("Synthetic root").build()
        val expired = HeldCertificate.Builder().commonName("music.example.org").addSubjectAlternativeName("music.example.org")
            .signedBy(root).validityInterval(now - 20 * day, now - 10 * day).build()
        val server = MockWebServer().apply {
            useHttps(HandshakeCertificates.Builder().heldCertificate(expired, root.certificate).build().sslSocketFactory(), false)
            enqueue(MockResponse().setBody(healthAnswer))
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
        try {
            val client = probeClient(server.port, HandshakeCertificates.Builder().addTrustedCertificate(root.certificate).build())
            val error = networkError { resolve(ServerProbe(client), "music.example.org") }
            val chain = generateSequence<Throwable>(error.exception) { it.cause }.joinToString(" <- ") { it.javaClass.name }
            assertTrue(chain, error.exception is SSLException)
            assertTrue(chain, ServerProbe.isCertificateProblem(error.exception))
            assertEquals(0, http.requestCount)
        } finally { server.shutdown() }
    }

    /** a probe never reuses a pooled TLS connection whose handshake it did not see. */
    @Test fun timeoutAfterAnEarlierHttpsAnswerOnTheSameClientNeverFallsBack() {
        val probe = probe(https.port)
        https.enqueue(MockResponse().setBody(healthAnswer))
        assertEquals(ServerAnswer("https://music.example.org", segno = true), resolve(probe, "music.example.org"))
        https.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        http.enqueue(MockResponse().setBody(healthAnswer))
        networkError { resolve(probe, "music.example.org") }
        assertEquals(0, http.requestCount)
    }

    @Test fun headersThenAStalledBodyIsAnAnswerAndNeverFallsBack() {
        https.enqueue(MockResponse().setBody(healthAnswer).setBodyDelay(5, TimeUnit.SECONDS))
        http.enqueue(MockResponse().setBody(healthAnswer))
        networkError { resolve(probe(https.port), "music.example.org") }
        assertEquals(0, http.requestCount)
    }

    /** an https redirect to http is not followed; the answer is the https one that was seen. */
    @Test fun httpsRedirectToHttpIsNotFollowed() {
        https.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "http://music.example.org/api/v1/health"))
        http.enqueue(MockResponse().setBody(healthAnswer))
        assertEquals(ServerAnswer("https://music.example.org", segno = false), resolve(probe(https.port), "music.example.org"))
        assertEquals(0, http.requestCount)
    }

    /** The authenticated client refuses the same downgrade, so the credentials never reach http (SG-5d: the Segno client). */
    @Test fun authenticatedClientDoesNotFollowAnHttpsRedirectToHttp() {
        https.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "http://music.example.org/api/v1/server"))
        http.enqueue(MockResponse().setBody(healthAnswer))
        val client = io.github.segno_app.core.segno.SegnoClient("https://music.example.org", "synthetic-token", RedirectGuard.install(probeClient(https.port, trusted)))
        val error = try { runBlocking { client.server() }; fail("Expected a network error"); throw AssertionError() }
            catch (e: io.github.segno_app.core.segno.SegnoError.Network) { e }
        assertTrue(error.exception is RedirectRefused)
        assertEquals(1, https.requestCount)
        assertEquals(0, http.requestCount)
    }

    // Two DNS answers that both refuse.
    private val routeA = InetAddress.getByAddress("music.example.org", byteArrayOf(192.toByte(), 0, 2, 1))
    private val routeB = InetAddress.getByAddress("music.example.org", byteArrayOf(192.toByte(), 0, 2, 2))

    private fun twoRouteProbe(portA: Int, portB: Int): ServerProbe {
        val client = OkHttpClient.Builder()
            .dns(object : Dns { override fun lookup(hostname: String) = listOf(routeA, routeB) })
            .socketFactory(AddressRemap(mapOf("192.0.2.1:443" to portA, "192.0.2.2:443" to portB,
                "192.0.2.1:80" to http.port, "192.0.2.2:80" to http.port)))
            .sslSocketFactory(trusted.sslSocketFactory(), trusted.trustManager)
            .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.CLEARTEXT)) // cleartext too, so a wrong fallback would reach http
            .connectTimeout(1, TimeUnit.SECONDS).readTimeout(1, TimeUnit.SECONDS).build()
        return ServerProbe(client)
    }

    /** Both routes refuse, so the http fallback works across routes. */
    @Test fun refusalOnEveryRouteFallsBack() {
        http.enqueue(MockResponse().setBody(healthAnswer))
        assertEquals(ServerAnswer("http://music.example.org", segno = true), resolve(twoRouteProbe(closed, closed), "music.example.org"))
        assertEquals(1, http.requestCount)
    }

    // The whole check has a deadline; idle timeouts alone never end a trickling server.
    @Test fun httpsBodyTricklingBelowTheIdleTimeoutEndsAtTheDeadline() {
        https.enqueue(MockResponse().setBody("x".repeat(200_000)).throttleBody(16, 200, TimeUnit.MILLISECONDS))
        val base = probeClient(https.port, trusted)
        val started = System.nanoTime()
        val error = networkError { resolve(ServerProbe(base, deadlineMillis = 1_500), "music.example.org") }
        val elapsed = (System.nanoTime() - started) / 1_000_000
        assertTrue(error.exception.toString(), error.exception is java.net.SocketTimeoutException)
        assertTrue("ended at the deadline, not by an idle timeout: $elapsed ms", elapsed in 1_400..4_000)
        assertEquals(0, http.requestCount)
        assertEquals("the shared client gets no call timeout (streaming is unaffected)", 0, base.callTimeoutMillis)
        assertEquals(15_000L, ServerProbe.DEADLINE_MILLIS)
    }

    @Test fun httpsThatAnsweredThenTimedOutDoesNotFallBack() {
        https.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        networkError { resolve(probe(https.port), "music.example.org") }
        assertEquals(1, https.requestCount)
        assertEquals(0, http.requestCount)
    }

    @Test fun anyHttpsAnswerWinsEvenWithoutSegno() {
        https.enqueue(MockResponse().setResponseCode(404).setBody("<html>Not found</html>"))
        assertEquals(ServerAnswer("https://music.example.org", segno = false), resolve(probe(https.port), "music.example.org"))
        assertEquals(0, http.requestCount)
    }

    @Test fun typedSchemeIsUsedAsItIs() {
        http.enqueue(MockResponse().setBody(healthAnswer))
        assertEquals(ServerAnswer("http://music.example.org:4533", segno = true), resolve(probe(https.port), "http://music.example.org:4533"))
        assertEquals(0, https.requestCount)
        // A typed https that is refused is an error; it never tries http.
        networkError { resolve(probe(closed), "https://music.example.org") }
        assertEquals(1, http.requestCount)
    }

    @Test fun unknownHostIsAnErrorWithoutFallback() {
        networkError { resolve(probe(https.port), "nothing.example.net") }
        assertEquals(0, http.requestCount)
        assertEquals(0, https.requestCount)
    }

    @Test fun bothRefusedIsAnError() {
        http.shutdown()
        val error = networkError { resolve(probe(closed), "music.example.org") }
        assertTrue(error.exception is java.net.ConnectException)
    }

    @Test fun invalidAddressIsAConfigurationError() {
        try { resolve(probe(https.port), "  "); fail() } catch (_: LibraryError.InvalidConfiguration) {}
        try { resolve(probe(https.port), "ftp://music.example.org"); fail() } catch (_: LibraryError.InvalidConfiguration) {}
    }

    @Test fun healthRecognition() {
        assertTrue(ServerProbe.isSegnoHealth(healthAnswer))
        assertTrue(ServerProbe.isSegnoHealth("""{"status":"starting"}"""))
        assertFalse(ServerProbe.isSegnoHealth("<html></html>"))
        assertFalse(ServerProbe.isSegnoHealth("""{"subsonic-response":{"status":"ok","version":"1.16.1"}}"""))
        assertFalse(ServerProbe.isSegnoHealth("""{"status":{}}"""))
        assertFalse(ServerProbe.isSegnoHealth(null))
    }

    /** The fake server behind the device fixture: https silent, http answers on the same port. */
    @Test fun frontDoorSilentHttpsFallsBackOnTheSamePort() {
        FakeSegnoServer().use { server ->
            SchemeFrontDoor(server, SchemeFrontDoor.Tls.SILENT).use { door ->
                val answer = resolve(ServerProbe(loopbackClient()), door.address)
                assertEquals(ServerAnswer("http://${door.address}", segno = true), answer)
                assertTrue(door.tlsConnections.get() >= 1)
                assertEquals(1, server.anonymousPings.get())
            }
        }
    }

}
