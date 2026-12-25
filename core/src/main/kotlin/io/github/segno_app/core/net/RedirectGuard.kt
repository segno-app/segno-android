package io.github.segno_app.core.net

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response

/**
 * A redirect the app will not follow; the message names no URL (logs must not name the server). A
 * ProtocolException, so OkHttp does not retry the call.
 */
class RedirectRefused : java.net.ProtocolException("The server redirected to an address Segno does not follow.")

/**
 * LG-1: upgrade-only redirects for every request of the shared client (API, artwork, streams; the sign-in's body carries
 * the password, which OkHttp's cross-host `Authorization` stripping does not protect), so each hop's redirect target is
 * checked before OkHttp follows it: same host only, no user info, never from https to http, and a request with a
 * body to no other port of the same scheme (another service). A same-host
 * http→https upgrade is followed with normal certificate validation. A refused redirect is closed and fails the call.
 */
object RedirectGuard : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        if (!response.isRedirect) return response
        val hop = response.request.url
        val target = response.header("Location")?.let { hop.resolve(it) }
        val origin = chain.call().request().url
        if (target == null || target.username.isNotEmpty() || target.password.isNotEmpty() ||
            !allowed(origin.host, hop, target, response.request.body != null)
        ) {
            response.close()
            throw RedirectRefused()
        }
        return response
    }

    /**
     * Same host as the original request and no step from https down to http. A request with a body (the sign-in's password)
     * goes to another port only with a step up to https.
     */
    fun allowed(originHost: String, hop: HttpUrl, target: HttpUrl, hasBody: Boolean): Boolean =
        target.host.equals(originHost, ignoreCase = true) && (target.isHttps || !hop.isHttps) &&
            (!hasBody || hop.port == target.port || hop.isHttps != target.isHttps)

    /** [client] with the guard and redirects on (the guard decides which ones). */
    fun install(client: OkHttpClient): OkHttpClient = client.newBuilder().apply {
        if (networkInterceptors().none { it === RedirectGuard }) addNetworkInterceptor(RedirectGuard)
    }.followRedirects(true).followSslRedirects(true).build()
}
