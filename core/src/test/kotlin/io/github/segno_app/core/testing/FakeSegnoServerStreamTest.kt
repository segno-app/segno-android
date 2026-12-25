package io.github.segno_app.core.testing

import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

class FakeSegnoServerStreamTest {
    private val client = OkHttpClient()

    private fun get(url: String, range: String? = null) = client.newCall(
        Request.Builder().url(url).apply { if (range != null) header("Range", range) }.build(),
    ).execute()

    @Test fun baseUrlIsTheServerOriginAndAnswersSegnoHealth() {
        FakeSegnoServer().use { server ->
            assertTrue(server.baseUrl.startsWith("http://127.0.0.1:"))
            get(server.baseUrl + "api/v1/health").use { assertTrue(it.body!!.string().contains("\"status\":\"ok\"")) }
            get(server.baseUrl + "ping").use { assertEquals("only Segno paths and the test stream", 404, it.code) }
        }
    }

    @Test fun rangeReturnsExactBytesIncludingOpenEndedAndSuffix() {
        FakeSegnoServer().use { server ->
            val url = server.streamUrl + "?id=track-1&format=raw"
            val bytes = SyntheticLibrary.albums[0].tracks[0].bytes()
            for ((header, start, end) in listOf(
                Triple("bytes=7-1030", 7, 1030),
                Triple("bytes=${bytes.size - 99}-", bytes.size - 99, bytes.lastIndex),
                Triple("bytes=-17", bytes.size - 17, bytes.lastIndex),
                Triple("bytes=${bytes.lastIndex}-999999", bytes.lastIndex, bytes.lastIndex),
            )) {
                get(url, header).use { response ->
                    assertEquals(206, response.code)
                    assertEquals("bytes $start-$end/${bytes.size}", response.header("Content-Range"))
                    assertArrayEquals(bytes.copyOfRange(start, end + 1), response.body!!.bytes())
                }
            }
            for (header in listOf("bytes=${bytes.size}-", "bytes=4-2", "bytes=-0", "bytes=-", "junk")) {
                get(url, header).use {
                    assertEquals(416, it.code)
                    assertEquals("bytes */${bytes.size}", it.header("Content-Range"))
                }
            }
        }
    }

    @Test fun lengthlessStreamsDeliverExactBodies() {
        for (mode in FakeSegnoServer.StreamMode.entries) {
            FakeSegnoServer(streamMode = mode).use { server ->
                for (format in listOf("raw", "opus")) {
                    get(server.streamUrl + "?id=track-2&format=$format").use { response ->
                        assertEquals(200, response.code)
                        val chunked = format == "opus" || mode == FakeSegnoServer.StreamMode.CHUNKED
                        if (chunked || mode == FakeSegnoServer.StreamMode.CLOSE_DELIMITED) {
                            assertNull(response.header("Content-Length"))
                        }
                        if (chunked) assertEquals("chunked", response.header("Transfer-Encoding"))
                        assertArrayEquals(SyntheticLibrary.albums[0].tracks[1].bytes(format), response.body!!.bytes())
                    }
                }
            }
        }
    }

}
