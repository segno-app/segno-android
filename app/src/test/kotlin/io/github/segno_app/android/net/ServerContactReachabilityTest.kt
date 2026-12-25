package io.github.segno_app.android.net

import io.github.segno_app.core.connectivity.Reachability
import io.github.segno_app.core.connectivity.Reachability.Link
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** OF-1b: a 2xx answer through the shared client (covers, streams, Segno calls) counts through the interceptor. */
@OptIn(ExperimentalCoroutinesApi::class)
class ServerContactReachabilityTest {
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody("{}")
        }
        start()
    }

    @After fun tearDown() { ServerContact.onSuccess = null; server.shutdown() }

    private fun TestScope.at(ms: Long) { advanceTimeBy(ms - testScheduler.currentTime); runCurrent() }

    @Test fun coversAndStreamsStillCountThroughTheInterceptor() = runTest {
        var gateResets = 0
        val r = Reachability(backgroundScope, { testScheduler.currentTime }, probe = { null })
        ServerContact.connect(r) { gateResets++ }
        HttpClientFactory.client.newCall(Request.Builder().url(server.url("/covers/album-1")).build()).execute().close()
        assertEquals(1, gateResets)
        assertTrue(r.state.value.known)
    }
}
