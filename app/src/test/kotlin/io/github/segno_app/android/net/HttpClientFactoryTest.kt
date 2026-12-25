package io.github.segno_app.android.net

import io.github.segno_app.core.net.RedirectGuard
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpClientFactoryTest {
    /** LG-1: API, artwork and stream requests share the upgrade-only redirect guard (core RedirectGuardTest). */
    @Test fun sharedClientHasTheRedirectGuard() {
        assertTrue(HttpClientFactory.client.networkInterceptors.any { it === RedirectGuard })
        assertTrue(HttpClientFactory.client.followRedirects && HttpClientFactory.client.followSslRedirects)
    }
}
