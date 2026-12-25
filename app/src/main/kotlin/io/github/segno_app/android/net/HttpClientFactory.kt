package io.github.segno_app.android.net

import okhttp3.OkHttpClient

/** One pool for API, artwork and playback. No request/response logging interceptors. */
object HttpClientFactory {
    // LG-1: upgrade-only redirects for API, artwork and streams (see RedirectGuard).
    val client: OkHttpClient by lazy { io.github.segno_app.core.net.RedirectGuard.install(OkHttpClient.Builder()
        .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS).readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
        // BAT-1a: request/connection/byte counters in debug and preview builds (null, nothing installed, in release).
        // The epoch each call starts in, for the interceptor below (a reply from before a session reset counts not).
        .addInterceptor(ServerContact.issueInterceptor)
        .addNetworkInterceptor(ServerContact.interceptor)
        // BAT-3: request starts and body ends drive the screen-off idle-connection close (IdleConnectionCloser).
        .addNetworkInterceptor(ConnectionActivity.interceptor)
        .apply {
            io.github.segno_app.android.diag.BatteryLog.httpEvents()?.let { eventListenerFactory(it) }
            io.github.segno_app.android.diag.BatteryLog.httpInterceptor()?.let { addNetworkInterceptor(it) }
        }.build()) }
}
