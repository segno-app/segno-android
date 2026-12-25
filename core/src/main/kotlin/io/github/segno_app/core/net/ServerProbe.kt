package io.github.segno_app.core.net

import io.github.segno_app.core.model.LibraryError
import java.io.IOException
import java.net.SocketTimeoutException
import java.security.GeneralSecurityException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Connection
import okhttp3.ConnectionPool
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** What answered at a server address: the resolved origin and whether a Segno server answered (§3.6 `GET /health`). */
data class ServerAnswer(val url: String, val segno: Boolean)

/**
 * The scheme of a sign-in address (spec §12.1), decided once when Sign in is pressed. An unauthenticated Segno
 * `GET /api/v1/health` (§3.6), so no credentials are sent.
 *
 * A typed `scheme://` is used as it is. Without one the address is tried as `https://` first; `http://` (same host and
 * port) is tried only when https could not connect at all: no TLS session and no HTTP answer, and no certificate
 * problem (a certificate this phone does not trust is reported, never bypassed). The http result counts only when a
 * Segno server answers there; otherwise the https failure stands.
 *
 * Every probe uses its own connection pool and follows no redirects, so the reported URL is exactly the one that
 * answered. The whole check ends after [deadlineMillis].
 */
class ServerProbe(client: OkHttpClient, private val deadlineMillis: Long = DEADLINE_MILLIS) {
    private val client = client.newBuilder().cache(null).followRedirects(false).followSslRedirects(false)
        .apply { networkInterceptors().removeAll { it === RedirectGuard } } // the check follows no redirects at all
        .build()

    /**
     * Throws [LibraryError.InvalidConfiguration] for an unusable address and [LibraryError.Network] when nothing usable
     * answered, or when the whole check took longer than [deadlineMillis] (a [SocketTimeoutException]).
     */
    suspend fun resolve(input: String): ServerAnswer {
        val first = ServerUrl.normalizeServerURL(input)
        return withTimeoutOrNull(deadlineMillis) { resolveWithin(input, first) }
            ?: throw LibraryError.Network(SocketTimeoutException("The server check took too long."))
    }

    private suspend fun resolveWithin(input: String, first: String): ServerAnswer {
        val attempt = probe(first)
        attempt.answer?.let { return it }
        val failure = requireNotNull(attempt.failure)
        if (hasScheme(input) || attempt.connected || failure is java.net.UnknownHostException || isCertificateProblem(failure)) throw LibraryError.Network(failure)
        val http = probe(ServerUrl.normalizeServerURL("http://" + input.trim()))
        return http.answer?.takeIf { it.segno } ?: throw LibraryError.Network(failure)
    }

    /** [connected]: a TLS session or an HTTP answer existed (then https is the server's scheme, whatever failed later). */
    private class Attempt(val answer: ServerAnswer?, val failure: IOException?, val connected: Boolean)

    private suspend fun probe(origin: String): Attempt {
        val base = origin.toHttpUrlOrNull() ?: throw LibraryError.InvalidConfiguration("Enter a valid HTTP or HTTPS server URL.")
        val url = base.newBuilder().addPathSegment("api").addPathSegment("v1").addPathSegment("health").build()
        val connected = AtomicBoolean(false)
        val call = client.newBuilder()
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .eventListener(object : EventListener() {
                override fun secureConnectEnd(call: Call, handshake: Handshake?) { connected.set(true) }
                override fun connectionAcquired(call: Call, connection: Connection) { if (connection.handshake() != null) connected.set(true) }
                override fun responseHeadersStart(call: Call) { connected.set(true) }
            }).build().newCall(Request.Builder().url(url).build())
        return try {
            val body = withContext(Dispatchers.IO) { call.await() }
            Attempt(ServerAnswer(origin, withContext(Dispatchers.Default) { isSegnoHealth(body) }), null, true)
        } catch (error: IOException) {
            Attempt(null, error, connected.get())
        }
    }

    companion object {
        fun hasScheme(input: String): Boolean = "://" in input.trim()

        /** The whole check (https, then http) ends after this. */
        const val DEADLINE_MILLIS = 15_000L

        /** Untrusted, expired or not-yet-valid certificates and wrong host names. */
        fun isCertificateProblem(error: Throwable): Boolean =
            generateSequence(error) { it.cause }.take(16).any { it is SSLPeerUnverifiedException || it is GeneralSecurityException }

        private val json = Json { ignoreUnknownKeys = true }

        /** §3.6: `{"status": "ok" | "starting" | "shuttingDown", "serverTime": …}` (any status string counts). */
        internal fun isSegnoHealth(body: String?): Boolean = body != null && try {
            (json.parseToJsonElement(body).jsonObject["status"] as? JsonPrimitive)?.isString == true
        } catch (_: Exception) { false }
    }
}

/** Any HTTP status counts as an answer; the body is read only to recognise a Segno health answer. */
private suspend fun Call.await(): String? = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) { continuation.resumeWithException(e) }
        override fun onResponse(call: Call, response: Response) {
            try {
                val body = response.use { it.body?.source()?.let { source -> source.request(MAX_BODY); source.buffer.clone().readUtf8() } }
                continuation.resumeWith(Result.success(body))
            } catch (error: IOException) {
                continuation.resumeWithException(error)
            }
        }
    })
}

private const val MAX_BODY = 64L * 1024
