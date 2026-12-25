package io.github.segno_app.android.ui.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The artist page's discography rows show the album's runtime (Segno `durationMs`, §4.5) in the one short form (CollectionLength, the nearest minute). */
class TimelineMetaTest {
    @Test fun runtimeReplacesTheTrackCount() {
        val meta = timelineMeta(null, "Album", null, 52 * 60 + 30, "12 songs")
        assertEquals("Album · 53m", meta.text)
        assertEquals("Album, 53 minutes", meta.spoken)
    }

    @Test fun overAnHourAndAppearances() {
        val meta = timelineMeta("Other Artist", "Live", null, 72 * 60 + 5, "20 songs")
        assertEquals("Other Artist · Live · 1h 12m", meta.text)
        assertEquals("Other Artist, Live, 1 hour 12 minutes", meta.spoken)
        assertEquals("Album · 1h 0m", timelineMeta(null, "Album", null, 3600, null).text)
        assertEquals("Single, 1 minute", timelineMeta(null, "Single", null, 61, null).spoken)
    }

    @Test fun noRuntimeKeepsTheTrackCount() {
        val zero = timelineMeta(null, "Album", null, 0, "12 songs")
        assertEquals("Album · 12 songs", zero.text)
        assertNull(zero.spoken)
        assertEquals("Album · 12 songs", timelineMeta(null, "Album", null, null, "12 songs").text)
        assertEquals("Album", timelineMeta(null, "Album", null, null, null).text)
    }

    @Test fun offlinePartialAlbumKeepsWhatIsOnThePhone() {
        val meta = timelineMeta(null, "Album", "7 of 12", 52 * 60, "12 songs")
        assertEquals("Album · 7 of 12", meta.text)
        assertNull(meta.spoken)
    }
}
