package io.github.segno_app.core.waveform

import org.junit.Assert.*
import org.junit.Test

class SeekPlaceholderTest {
    @Test fun tideUnfoldsFromPlayheadAndFinishesEveryBar() {
        assertEquals(7f, SeekPlaceholder.height(0), 0f)
        assertTrue(SeekPlaceholder.unfold(15, 15f/43, .25f) > SeekPlaceholder.unfold(43, 15f/43, .25f))
        for (i in 0..43) {
            assertEquals(0f, SeekPlaceholder.unfold(i, .34f, 0f), 0f)
            assertEquals(1f, SeekPlaceholder.unfold(i, .34f, 1f), 0f)
            assertTrue(SeekPlaceholder.height(i) in 3.6f..10.4f)
        }
    }
}
