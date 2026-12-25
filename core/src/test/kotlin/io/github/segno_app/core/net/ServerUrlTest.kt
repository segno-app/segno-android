package io.github.segno_app.core.net

import io.github.segno_app.core.model.LibraryError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** The address rules (the Mac's, case for case). */
class ServerUrlTest {
    private val normalized = listOf(
        " music.example.test/segno/// " to "https://music.example.test/segno",
        "HTTP://music.example.test:4534/path/" to "http://music.example.test:4534/path",
        "https://music.example.test/" to "https://music.example.test/",
        "https://music.example.test" to "https://music.example.test",
        "https://müsic.example.test/segno" to "https://xn--msic-0ra.example.test/segno",
        "https://music.example.test/segno%2F" to "https://music.example.test/segno",
        "https://music.example.test/segno%2Fchild%2F%2F" to "https://music.example.test/segno/child",
        "https://music.example.test/a%20b%2F" to "https://music.example.test/a%20b",
        "http://[::1]:4534/segno///" to "http://[::1]:4534/segno",
        "https://" to "https://",
    )
    private val refused = listOf("", "ftp://music.example.test", "https://music.example.test?x=1", "https://music.example.test#x",
        "https://music.example.test?", "https://music.example.test#")

    @Test fun addressesAreNormalized() {
        normalized.forEach { (input, expected) -> assertEquals(input, expected, ServerUrl.normalizeServerURL(input)) }
    }

    @Test fun invalidAddressesAreRefused() {
        refused.forEach { input -> assertThrows(input, LibraryError.InvalidConfiguration::class.java) { ServerUrl.normalizeServerURL(input) } }
    }
}
