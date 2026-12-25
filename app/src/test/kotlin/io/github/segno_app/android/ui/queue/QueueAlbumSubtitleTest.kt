package io.github.segno_app.android.ui.queue

import org.junit.Assert.assertEquals
import org.junit.Test

/** The queue's album headers: the length is [io.github.segno_app.core.library.CollectionLength]'s (CollectionLengthTest has the format). */
class QueueAlbumSubtitleTest {
    private fun min(m: Long, s: Long = 0) = (m * 60 + s) * 1000

    @Test fun subtitleWithAndWithoutYear() {
        assertEquals("Artist · 2019 · 53m", "Artist" + albumSubtitleTail(2019, min(53, 25)))
        assertEquals("Artist · 53m", "Artist" + albumSubtitleTail(null, min(53, 25)))
        assertEquals("Artist · 53m", "Artist" + albumSubtitleTail(0, min(53, 25)))
        assertEquals("Artist · 1h 12m", "Artist" + albumSubtitleTail(null, min(72, 10)))
        assertEquals("a song under a minute still shows its length", "Artist · 1m", "Artist" + albumSubtitleTail(null, min(0, 40)))
        assertEquals("Artist", "Artist" + albumSubtitleTail(null, 0))
    }

    @Test fun spokenFormIncludesYearAndDuration() {
        assertEquals("Artist, 2019, 1 hour 12 minutes", albumSubtitleSpoken("Artist", 2019, min(72)))
        assertEquals("Artist, 2 hours 0 minutes", albumSubtitleSpoken("Artist", null, min(120)))
        assertEquals("Artist, 2019", albumSubtitleSpoken("Artist", 2019, 0))
        assertEquals("Artist, 53 minutes", albumSubtitleSpoken("Artist", null, min(53)))
        assertEquals("Artist, 1 minute", albumSubtitleSpoken("Artist", null, min(0, 20)))
    }
}
