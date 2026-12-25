package io.github.segno_app.android.artwork

import org.junit.Assert.*
import org.junit.Test

/** Which copy on the phone the artwork provider serves before the network. */
class ProviderLocalCopyTest {
    private val sizes = listOf(192, 472, 1440)
    private fun pick(size: Int, held: Map<Int, String>, first: String? = null) =
        ProviderLocalCopy.pick(size, sizes, { first }) { held[it] }

    /** A cover seen only in a row (192) must not answer a 472 browse tile while online: the fetch asks for the 472. */
    @Test fun aRowCopyNeverAnswersABrowseTile() {
        assertNull(pick(472, mapOf(192 to "row")))
    }

    @Test fun theOrderIsExactThenLargerThenAtLeastHalf() {
        assertEquals("exact" to "e", pick(472, mapOf(192 to "row", 1440 to "big"), first = "e"))
        assertEquals("larger" to "big", pick(472, mapOf(192 to "row", 1440 to "big")))
        assertEquals("smaller" to "mid", pick(800, mapOf(192 to "row", 472 to "mid")))
        assertNull(pick(1440, mapOf(192 to "row", 472 to "mid")))
    }
}
