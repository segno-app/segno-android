package io.github.segno_app.android.net

import okhttp3.Interceptor

/**
 * BAT-2: the server answered a request (API, cover, stream) with a 2xx. OF-1b: every such answer feeds the shared
 * reachability state ([onSuccess]); an HTML page is not a server answer (a captive portal sends one).
 * Each answer carries the reachability epoch its request started in ([issueInterceptor]); one from before a
 * session reset (another account or server, signed out) changes nothing.
 */
object ServerContact {
    /** The reachability epoch now ([io.github.segno_app.core.connectivity.Reachability.epochNow]); 0 until [connect]. */
    @Volatile private var epoch: () -> Int = { 0 }
    /** BAT-2c: any server answer ends the shared backoff ([io.github.segno_app.core.connectivity.ServerGate.reset]); OF-1b: and counts as a success. */
    @Volatile var onSuccess: ((issued: Int) -> Unit)? = null

    private class Issued(val epoch: Int)
    /** An application interceptor: stamps each call with the epoch it starts in (redirects and retries keep it). */
    val issueInterceptor = Interceptor { chain ->
        chain.proceed(chain.request().newBuilder().tag(Issued::class.java, Issued(epoch())).build())
    }
    val interceptor = Interceptor { chain ->
        chain.proceed(chain.request()).also {
            if (it.isSuccessful && !isHtml(it.header("Content-Type")))
                onSuccess?.invoke(chain.request().tag(Issued::class.java)?.epoch ?: epoch())
        }
    }
    /** The app's wiring (SegnoApp): [gateReset] ends the BAT-2c backoff. */
    fun connect(reachability: io.github.segno_app.core.connectivity.Reachability, gateReset: () -> Unit) {
        epoch = { reachability.epochNow }
        onSuccess = { issued -> if (reachability.succeeded(issued)) gateReset() }
    }
    fun isHtml(contentType: String?) = contentType?.trim()?.startsWith("text/html", ignoreCase = true) == true
}
